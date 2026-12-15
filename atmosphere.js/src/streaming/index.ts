/*
 * Copyright 2011-2026 Async-IO.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import type { AtmosphereRequest, Subscription } from '../types';
import type { StreamingHandlers, StreamingHandle, StreamingMessage, SessionStats, RoutingInfo, SendOptions, PolicyDenial, RunParked } from './types';
import {
  humanInputAnswer, humanInputDecline, parseHumanInputError, parseHumanInputQuestion, parseRunParked, RUN_PARKED_KEY,
} from './human-input';
import { parseStreamingMessage } from './decoder';
import { parsePolicyDenial } from './policy-denial';
import { parseToolPart } from './tool-part';
import { Atmosphere } from '../core/atmosphere';
import { ConnectionStatus } from '../resilience';
import { isSendError } from '../utils/send-error';
import { roomMemberId } from '../utils/room-member-id';
import { loadRunId } from '../utils/run-id-store';

/**
 * Creates a streaming subscription to an Atmosphere endpoint that speaks the
 * AI streaming wire protocol.
 *
 * This is the framework-agnostic core. The React/Vue/Svelte hooks wrap this.
 *
 * ```ts
 * import { atmosphere } from 'atmosphere.js';
 * import { subscribeStreaming } from 'atmosphere.js/streaming';
 *
 * const handle = await subscribeStreaming(atmosphere, {
 *   url: '/ai/chat',
 *   transport: 'websocket',
 * }, {
 *   onStreamingText: (text) => process.stdout.write(text),
 *   onComplete: () => console.log('\nDone!'),
 *   onError: (err) => console.error(err),
 * });
 *
 * handle.send('What is Atmosphere?');
 * ```
 */
export async function subscribeStreaming(
  atmosphere: Atmosphere,
  request: AtmosphereRequest,
  handlers: StreamingHandlers,
): Promise<StreamingHandle> {
  // The session this handle follows: the first one seen after a send (or
  // since the handle opened), then, once it ended, the next one.
  let sessionId: string | null = null;
  let lastSeq = -1;
  // Whether the followed session's terminal frame was received.
  let sessionDone = false;
  // Set by a send: the next frame is its reply, whatever its session.
  let awaitingReply = false;
  // Bounded: the sessions whose terminal frame was received, the run each
  // session streams (from its X-Atmosphere-Run-Id metadata frame) and back,
  // and the turns whose prompt was reported.
  const finishedSessions = new Map<string, true>();
  const runOfSession = new Map<string, string>();
  const sessionOfRun = new Map<string, string>();
  const promptedTurns = new Map<string, true>();
  // Questions of the followed session reported and not yet answered, by
  // request id: the run's replay after a reconnect writes a question again,
  // and it is not reported twice. A question the session asks again on its
  // own (a resumed run re-asking under the same id) is always reported.
  const shownQuestions = new Map<string, true>();
  // The question the run of the followed session is parked on, and that
  // session: once its run parked, the run's later frames (its wake, under the
  // run id and numbered by the run, from lastRunSeq) are the turn's.
  let parked: RunParked | null = null;
  let parkedTurn: string | null = null;
  let lastRunSeq = -1;
  // Turns a send() left while their run was parked, and their run ids: their
  // later frames are not taken for the new turn's reply.
  const leftParked = new Map<string, true>();
  // The run this handle reattaches to (a reload): the replay of a run does
  // not name it, so the first session followed is taken as its session.
  let reattachRun: string | null = request.runId ?? loadRunId(request.url);

  // Session stats tracking (reset between sends)
  let streamingTextCount = 0;
  let startTime: number | null = null;
  let routing: RoutingInfo = {};

  const connectionStatus = new ConnectionStatus({ initialTransport: request.transport });
  // Read by the message handler, which may run before subscribe() resolves.
  let subscription: Subscription | null = null;

  const sub: Subscription = await atmosphere.subscribe<string>(request, connectionStatus.wrap({
    open: () => {
      handlers.onOpen?.();
    },
    close: () => {
      handlers.onClose?.();
    },
    reconnect: () => {
      handlers.onReconnect?.();
    },
    reopen: () => {
      handlers.onReopen?.();
    },
    clientTimeout: () => {
      handlers.onClientTimeout?.();
    },
    transportFailure: (reason) => {
      handlers.onTransportFailure?.(reason);
    },
    failureToReconnect: () => {
      handlers.onFailureToReconnect?.();
    },
    message: (response) => {
      const raw = response.responseBody;
      if (typeof raw !== 'string') return;

      // Fire the raw passthrough first — auxiliary frames (presence,
      // room state) ride on the same broadcaster as the streaming
      // protocol and need to reach consumer code even when they don't
      // parse as streaming messages.
      handlers.onRawMessage?.(raw);

      const msg = parseStreamingMessage(raw);
      if (!msg) return;

      if (msg.type === 'metadata' && msg.key === RUN_ID_KEY && typeof msg.value === 'string') {
        if (msg.sessionId === msg.value) {
          // The server naming the run this connection reattaches to, under the
          // run id (a reconnect, a prompt sent again, an answer that follows
          // the woken run): no session of the run, nor a turn of its own. The
          // run's session is the one this handle follows, or, before it
          // follows any, the next one it follows (the run's replay).
          if (sessionId === null && !sessionOfRun.has(msg.value)) reattachRun = msg.value;
          return;
        }
        // The run a session streams: its replay, after a reconnect, writes
        // frames under the run id instead.
        remember(runOfSession, msg.sessionId, msg.value);
        remember(sessionOfRun, msg.value, msg.sessionId);
      }

      // A refused answer to a question (its own session, numbered 1): told to
      // the person who answered, never taken as the end of the turn that asked.
      const humanInputError = parseHumanInputError(msg);
      if (humanInputError) {
        if (humanInputError.ended) {
          // The question ended elsewhere: a replay showing it again reports it.
          shownQuestions.delete(humanInputError.requestId);
          if (parked?.requestId === humanInputError.requestId) parked = null;
        }
        handlers.onHumanInputError?.(humanInputError);
        return;
      }

      if (msg.type === 'prompt') {
        // A room member's prompt, whatever turn it opens: reported once per
        // turn, without changing which session this handle follows. The run's
        // replay writes a turn's prompt again to a member that reconnects in
        // the middle of it, under the run id its metadata frame named.
        const turn = runOfSession.get(msg.sessionId) ?? msg.sessionId;
        if (promptedTurns.has(turn)) return;
        remember(promptedTurns, turn, true);
        const from = msg.from ?? '';
        handlers.onPrompt?.(msg.text ?? '', from, !!from && from === roomMemberId(subscription?.uuid));
        return;
      }

      // A frame of the run of the session this handle follows, written by the
      // run's replay under the run id: its numbering is not the session's, so
      // it cannot be placed among the frames already received. Its terminal
      // frame ends the turn, when the session's own did not reach this handle.
      const replayOf = sessionOfRun.get(msg.sessionId);
      if (replayOf !== undefined && replayOf === sessionId) {
        if (!sessionDone && parkedTurn === replayOf) {
          // The run parked and woke (or is being replayed to a reattached
          // connection past its park): its frames come under the run id, in
          // the run's own numbering, and continue the turn.
          if (msg.seq <= lastRunSeq) return;
          lastRunSeq = msg.seq;
          if (isTerminal(msg)) {
            sessionDone = true;
            remember(finishedSessions, replayOf, true);
          }
          dispatchFrame(msg);
          return;
        }
        if (!sessionDone && isTerminal(msg)) {
          sessionDone = true;
          remember(finishedSessions, replayOf, true);
          dispatchFrame(msg);
        } else if (!sessionDone && isUnshownQuestion(msg)) {
          // A question the turn asked while the connection was down: it
          // still waits for an answer, so it is reported (once).
          dispatchFrame(msg);
        }
        return;
      }

      // Follow the first session seen, then, once it ended, the next one: a
      // turn this handle sent, or, in a broadcastReply room, any member's.
      // Unless a send reset the tracking (its reply is the next frame,
      // whatever its session), a session that already ended is not taken
      // again (a cache replaying frames already received), nor the replay of
      // its run; while the followed session goes on, other sessions are ignored.
      if (sessionId === null || (sessionDone && msg.sessionId !== sessionId)) {
        // A turn left while its run was parked is not the reply to a send.
        if (leftParked.has(msg.sessionId) || (replayOf !== undefined && leftParked.has(replayOf))) return;
        if (!(sessionId === null && awaitingReply)) {
          if (finishedSessions.has(msg.sessionId)) return;
          if (replayOf !== undefined && finishedSessions.has(replayOf)) return;
        }
        startSession(msg.sessionId);
      }
      if (msg.sessionId !== sessionId) return;

      // Dedup via sequence number
      if (msg.seq <= lastSeq) return;
      lastSeq = msg.seq;
      if (isTerminal(msg)) {
        sessionDone = true;
        remember(finishedSessions, msg.sessionId, true);
      }
      dispatchFrame(msg);
    },
    error: (err) => {
      // Only an undelivered message adds the flag; other errors keep the one-argument call.
      if (isSendError(err)) {
        handlers.onError?.(err.message, true);
      } else {
        handlers.onError?.(err.message);
      }
    },
  }));
  subscription = sub;

  function startSession(id: string) {
    sessionId = id;
    lastSeq = -1;
    sessionDone = false;
    awaitingReply = false;
    shownQuestions.clear();
    parked = null;
    parkedTurn = null;
    lastRunSeq = -1;
    if (reattachRun !== null && id !== reattachRun && !sessionOfRun.has(reattachRun)) {
      // A reattach's replay writes the run's frames under its session, and
      // what the session numbered none of (a parked run's wake) under the run
      // id, without naming the run: the first session followed is its.
      remember(runOfSession, id, reattachRun);
      remember(sessionOfRun, reattachRun, id);
    }
    reattachRun = null;
    streamingTextCount = 0;
    startTime = null;
    routing = {};
  }

  function isUnshownQuestion(msg: StreamingMessage): boolean {
    const question = questionId(msg);
    return question !== null && !shownQuestions.has(question);
  }

  function dispatchFrame(msg: StreamingMessage) {
    const question = questionId(msg);
    if (question !== null) {
      remember(shownQuestions, question, true);
    }
    if (msg.type === 'metadata' && msg.key === RUN_PARKED_KEY) {
      const run = parseRunParked(msg.value);
      if (run !== null) {
        parked = run;
        parkedTurn = sessionId;
      }
    } else if (parked !== null && question === null && msg.type !== 'metadata') {
      // The run streams on: it woke.
      parked = null;
    }
    if (isTerminal(msg)) {
      parked = null;
    }
    // Durable crash-resume run-id capture happens universally in the transport
    // layer (BaseTransport.captureRunId), so it covers direct subscribe()
    // callers — the Atmosphere Console — as well as this helper.
    dispatch(msg, handlers, { streamingTextCount, startTime, routing }, (tc, st, rt) => {
      streamingTextCount = tc;
      startTime = st;
      routing = rt;
    });
  }

  const resetSession = () => {
    if (parkedTurn !== null && !sessionDone) {
      // A new turn while the run is parked: the parked run's frames are not its.
      remember(leftParked, parkedTurn, true);
      const run = runOfSession.get(parkedTurn);
      if (run !== undefined) remember(leftParked, run, true);
    }
    parked = null;
    parkedTurn = null;
    lastRunSeq = -1;
    reattachRun = null;
    sessionId = null;
    lastSeq = -1;
    sessionDone = false;
    awaitingReply = true;
    streamingTextCount = 0;
    startTime = null;
    routing = {};
  };

  return {
    get sessionId() {
      return sessionId;
    },
    get resumePoint() {
      return sub.resumePoint;
    },
    get parked() {
      return parked;
    },
    connectionStatus,
    send(message: string | object, options?: SendOptions) {
      // Reset tracking state for new session
      resetSession();
      const payload = buildStreamingPayload(message, options);
      // Under a run id of the client's own when the request asked for it.
      if (request.clientRunId) {
        return sub.pushPrompt(payload);
      }
      sub.push(payload);
      return null;
    },
    resetSession,
    answer(requestId: string, value: unknown) {
      // A control frame: no new turn, so the followed session is kept.
      sub.push(humanInputAnswer(requestId, value));
      shownQuestions.delete(requestId);
    },
    decline(requestId: string, reason?: string) {
      sub.push(humanInputDecline(requestId, reason));
      shownQuestions.delete(requestId);
    },
    suspend() {
      sub.suspend();
    },
    async resume() {
      await sub.resume();
    },
    async close() {
      await sub.close();
    },
  };
}

/**
 * Build the wire payload for a prompt: the bare message, or the
 * {@code { prompt, hints }} envelope the server's cost/latency router
 * expects when {@link SendOptions} carry routing hints.
 *
 * Exported so code paths that must produce the exact same bytes without
 * going through {@link StreamingHandle#send} — chiefly an
 * {@code request.offlineQueue} enqueue while the transport is unusable —
 * cannot drift from the shape the handle would have pushed.
 */
export function buildStreamingPayload(
  message: string | object,
  options?: SendOptions,
): string | object {
  if (options && (options.maxCost !== undefined || options.maxLatencyMs !== undefined)) {
    return { prompt: message, hints: { maxCost: options.maxCost, maxLatencyMs: options.maxLatencyMs } };
  }
  return message;
}

/** The metadata key of the frame naming the run a session streams. */
const RUN_ID_KEY = 'X-Atmosphere-Run-Id';

/** How many sessions, runs and turns a handle remembers (oldest forgotten first). */
const MAX_TRACKED = 64;

/** Remember `key` in `map`, forgetting the oldest entry past {@link MAX_TRACKED}. */
function remember<V>(map: Map<string, V>, key: string, value: V): void {
  map.delete(key);
  map.set(key, value);
  if (map.size > MAX_TRACKED) {
    map.delete(map.keys().next().value as string);
  }
}

/** Whether `msg` ends its session: complete, error or cancelled, in either wire format. */
/** The request id of a `human-input-required` frame, or `null` for any other frame. */
function questionId(msg: StreamingMessage): string | null {
  if (msg.event !== 'human-input-required') return null;
  const data = msg.data as unknown;
  return typeof data === 'object' && data !== null
    && typeof (data as Record<string, unknown>).requestId === 'string'
    ? (data as Record<string, unknown>).requestId as string : null;
}

function isTerminal(msg: StreamingMessage): boolean {
  if (msg.event) {
    return msg.event === 'complete' || msg.event === 'error';
  }
  return msg.type === 'complete' || msg.type === 'error' || msg.type === 'cancelled';
}

interface TrackingState {
  streamingTextCount: number;
  startTime: number | null;
  routing: RoutingInfo;
}

/**
 * Route an error message. Governance denials fire {@code onPolicyDenied}
 * (when a handler is registered) and {@code onError}; transport errors
 * only fire {@code onError}. Firing both keeps existing {@code onError}-only
 * consumers working while giving new code a typed path.
 */
function dispatchError(
  message: string,
  data: Record<string, unknown> | undefined,
  handlers: StreamingHandlers,
): void {
  let denial: PolicyDenial | null = null;

  // Prefer a structured server payload when the AiEvent carries one —
  // data.policyName + data.reason are the canonical keys emitted by the
  // Java governance layer when it prefers structured over string.
  if (data && (typeof data.policyName === 'string' || typeof data.policy === 'string')) {
    denial = {
      kind: (data.kind === 'guardrail') ? 'guardrail' : 'policy',
      policyName: (data.policyName ?? data.policy) as string,
      reason: (data.reason as string) ?? message,
      raw: message,
    };
  } else {
    denial = parsePolicyDenial(message);
  }

  if (denial) {
    handlers.onPolicyDenied?.(denial);
  }
  handlers.onError?.(message);
}

function extractRouting(key: string, value: unknown, routing: RoutingInfo): boolean {
  if (!key.startsWith('routing.')) return false;
  const field = key.substring('routing.'.length);
  switch (field) {
    case 'model':
      routing.model = value as string;
      return true;
    case 'cost':
      routing.cost = value as number;
      return true;
    case 'latency':
      routing.latency = value as number;
      return true;
    default:
      return false;
  }
}

function dispatch(
  msg: StreamingMessage,
  handlers: StreamingHandlers,
  state: TrackingState,
  updateState: (streamingTextCount: number, startTime: number | null, routing: RoutingInfo) => void,
): void {
  // Handle AiEvent format (event: "text-delta", "tool-start", etc.)
  if (msg.event) {
    const data = (typeof msg.data === 'object' && msg.data !== null ? msg.data : {}) as Record<string, unknown>;
    switch (msg.event) {
      case 'text-delta':
        if (data.text) {
          handlers.onStreamingText?.(data.text as string, msg.seq);
          state.streamingTextCount++;
          if (!state.startTime) state.startTime = Date.now();
          updateState(state.streamingTextCount, state.startTime, state.routing);
        }
        break;
      case 'progress':
        handlers.onProgress?.(data.message as string ?? '', msg.seq);
        break;
      case 'complete': {
        handlers.onComplete?.(data.summary as string | undefined);
        const elapsed = state.startTime ? Date.now() - state.startTime : 0;
        const stats: SessionStats = {
          totalStreamingTexts: state.streamingTextCount,
          elapsedMs: elapsed,
          status: 'complete',
          streamingTextsPerSecond: elapsed > 0 ? (state.streamingTextCount / elapsed) * 1000 : 0,
        };
        handlers.onSessionComplete?.(stats, { ...state.routing });
        break;
      }
      case 'error': {
        const errorMsg = data.message as string ?? 'Unknown error';
        dispatchError(errorMsg, data as Record<string, unknown>, handlers);
        const elapsed = state.startTime ? Date.now() - state.startTime : 0;
        const stats: SessionStats = {
          totalStreamingTexts: state.streamingTextCount,
          elapsedMs: elapsed,
          status: 'error',
          streamingTextsPerSecond: elapsed > 0 ? (state.streamingTextCount / elapsed) * 1000 : 0,
        };
        handlers.onSessionComplete?.(stats, { ...state.routing });
        break;
      }
      case 'human-input-required': {
        const question = parseHumanInputQuestion(data);
        if (question) {
          handlers.onHumanInput?.(question);
        }
        handlers.onAiEvent?.(msg.event, data);
        break;
      }
      default: {
        // Typed tool-part lifecycle for tool-start/tool-result/tool-error;
        // null for any other event type (agent-step, entities, ...).
        const toolPart = parseToolPart(msg.event, data);
        if (toolPart) {
          handlers.onToolPart?.(toolPart);
        }
        // Always fire onAiEvent too, so existing untyped consumers keep working.
        handlers.onAiEvent?.(msg.event, data);
        break;
      }
    }
    return;
  }

  // Legacy format (type: "streaming-text", etc.)
  switch (msg.type) {
    case 'streaming-text':
      if (msg.data !== undefined) {
        handlers.onStreamingText?.(msg.data, msg.seq);
        state.streamingTextCount++;
        if (!state.startTime) state.startTime = Date.now();
        updateState(state.streamingTextCount, state.startTime, state.routing);
      }
      break;
    case 'progress':
      if (msg.data !== undefined) handlers.onProgress?.(msg.data, msg.seq);
      break;
    case 'complete': {
      handlers.onComplete?.(msg.data);
      const elapsed = state.startTime ? Date.now() - state.startTime : 0;
      const stats: SessionStats = {
        totalStreamingTexts: state.streamingTextCount,
        elapsedMs: elapsed,
        status: 'complete',
        streamingTextsPerSecond: elapsed > 0 ? (state.streamingTextCount / elapsed) * 1000 : 0,
      };
      handlers.onSessionComplete?.(stats, { ...state.routing });
      break;
    }
    case 'error': {
      dispatchError(msg.data ?? 'Unknown error', undefined, handlers);
      const elapsed = state.startTime ? Date.now() - state.startTime : 0;
      const stats: SessionStats = {
        totalStreamingTexts: state.streamingTextCount,
        elapsedMs: elapsed,
        status: 'error',
        streamingTextsPerSecond: elapsed > 0 ? (state.streamingTextCount / elapsed) * 1000 : 0,
      };
      handlers.onSessionComplete?.(stats, { ...state.routing });
      break;
    }
    case 'cancelled': {
      // The run's one terminal frame: a run cut short is over, not failed.
      if (handlers.onCancelled) {
        handlers.onCancelled(msg.data ?? 'unknown');
      } else {
        handlers.onComplete?.();
      }
      const elapsed = state.startTime ? Date.now() - state.startTime : 0;
      const stats: SessionStats = {
        totalStreamingTexts: state.streamingTextCount,
        elapsedMs: elapsed,
        status: 'cancelled',
        streamingTextsPerSecond: elapsed > 0 ? (state.streamingTextCount / elapsed) * 1000 : 0,
      };
      handlers.onSessionComplete?.(stats, { ...state.routing });
      break;
    }
    case 'metadata':
      if (msg.key !== undefined) {
        extractRouting(msg.key, msg.value, state.routing);
        updateState(state.streamingTextCount, state.startTime, state.routing);
        if (msg.key === RUN_PARKED_KEY) {
          const parked = parseRunParked(msg.value);
          if (parked) handlers.onRunParked?.(parked);
        }
        handlers.onMetadata?.(msg.key, msg.value);
      }
      break;
  }
}
