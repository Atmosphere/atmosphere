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

/**
 * Wire protocol message types sent by the server-side
 * {@code DefaultStreamingSession}.
 */
export type StreamingMessageType =
  | 'streaming-text' | 'complete' | 'error' | 'cancelled' | 'progress' | 'metadata' | 'prompt';

/**
 * Why the server cut a run short, carried as the `data` of its terminal
 * `cancelled` frame:
 *
 * - `disconnect` — the client that started the run went away and did not
 *   reattach within the server's reattach grace (or closed on purpose);
 * - `operator` — an operator cancelled the model call through the admin plane;
 * - `sweep` — the idle-session sweep reaped the session;
 * - `caller` — the server-side code that dispatched the run cancelled it;
 * - `timeout` — the run's reply was still open when its lifetime after the
 *   `@Prompt` method returned ran out.
 *
 * A server newer than this client may send another code, hence the open string.
 */
export type CancelReason = 'disconnect' | 'operator' | 'sweep' | 'caller' | 'timeout' | (string & {});

/**
 * Aggregated statistics for a streaming session, computed client-side
 * from coalesced cache events.
 */
export interface SessionStats {
  totalStreamingTexts: number;
  elapsedMs: number;
  status: 'streaming' | 'complete' | 'error' | 'cancelled';
  streamingTextsPerSecond: number;
}

/**
 * Routing information extracted from {@code routing.*} metadata keys
 * sent by the server's cost/latency routing layer.
 */
export interface RoutingInfo {
  model?: string;
  cost?: number;
  latency?: number;
}

/**
 * Optional hints sent alongside a prompt to influence server-side
 * cost/latency routing decisions.
 */
export interface SendOptions {
  maxCost?: number;
  maxLatencyMs?: number;
}

/**
 * A single streaming wire-protocol message as sent by the Java
 * {@code DefaultStreamingSession}.
 *
 * Example (legacy):
 * ```json
 * {"type":"streaming-text","data":"Hello","sessionId":"abc-123","seq":1}
 * ```
 *
 * Example (AiEvent):
 * ```json
 * {"event":"tool-start","data":{"toolName":"weather","arguments":{"city":"Montreal"}},"sessionId":"abc-123","seq":1}
 * ```
 */
export interface StreamingMessage {
  type: StreamingMessageType;
  /** For legacy messages: string data. For AiEvent messages: structured data object. */
  data?: string;
  key?: string;
  value?: unknown;
  /** The prompt of a `prompt` frame (a room member's prompt echoed to the room). */
  text?: string;
  /**
   * The room member id of the member who sent the prompt of a `prompt` frame:
   * `roomMemberId` of its tracking id (server: `RoomMemberIds`), never the tracking id itself.
   */
  from?: string;
  sessionId: string;
  seq: number;
  /** AiEvent type name (e.g., "text-delta", "tool-start"). Present only in AiEvent format. */
  event?: string;
  /** The code of an `error` frame refusing a human-input answer (`REFUSED`, `MALFORMED`, `TOO_LARGE`, `BUSY`, `ALREADY_ANSWERED`). */
  code?: string;
  /** The question an `error` frame refusing a human-input answer is about (`hin_…`). */
  requestId?: string;
  /** Whether an `error` frame leaves what it is about open (a refused answer: the question still waits). */
  recoverable?: boolean;
}

/**
 * A structured AI event from the AiEvent wire protocol.
 * Emitted by {@code StreamingSession.emit(AiEvent)} on the server.
 */
export interface AiEventMessage {
  /** Event type (e.g., "text-delta", "tool-start", "agent-step"). */
  event: string;
  /** Structured event payload. */
  data: Record<string, unknown>;
  sessionId: string;
  seq: number;
}

/**
 * Parsed governance denial. Emitted to {@link StreamingHandlers.onPolicyDenied}
 * when the server's governance plane denies the turn (scope breach, MS-schema
 * rule hit, kill switch armed, etc.). Distinguished from generic transport
 * errors so UIs can render governance denials with appropriate framing
 * (friendly redirect vs. connection-failed banner).
 */
export interface PolicyDenial {
  /** Kind of denial — {@code policy} for {@code GovernancePolicy}, {@code guardrail} for {@code AiGuardrail}. */
  kind: 'policy' | 'guardrail';
  /** Policy or guardrail identity, when known. */
  policyName?: string;
  /** Human-readable denial reason. Safe to render in UI. */
  reason: string;
  /** The raw server error string, kept for debug overlays. */
  raw: string;
}

/**
 * A typed generative-UI tool part — the lifecycle of a single tool call as the
 * agent runs it. Parsed from the server's {@code tool-start} / {@code tool-result}
 * / {@code tool-error} AiEvents (see {@code parseToolPart}) so UI code can render
 * a tool widget without hand-parsing the untyped {@link StreamingHandlers.onAiEvent}
 * payload.
 */
export type ToolPart =
  | { type: 'tool-call'; toolName: string; arguments: Record<string, unknown>; state: 'started' }
  | { type: 'tool-result'; toolName: string; result: unknown; state: 'completed' }
  | { type: 'tool-error'; toolName: string; error: string; state: 'error' };

/**
 * A question the server asks a person and waits for (the `human-input-required`
 * AiEvent): a `@Prompt` body asked it through `HumanDesk`, or the model asked it
 * with the built-in `ask_human` tool. Answer it with
 * {@link StreamingHandle.answer} or decline it with {@link StreamingHandle.decline}.
 */
export interface HumanInputQuestion {
  /** The question's id (`hin_…`), the same on every drive of a durable run. */
  requestId: string;
  /** The key the question was asked under. */
  questionKey: string;
  /** What the person is asked. */
  prompt: string;
  /**
   * The JSON schema of the answer (`{"type":"string"}`, an object schema, ...),
   * or `null` when the server could not render one.
   */
  jsonSchema: Record<string, unknown> | null;
  /** What the server shows beside the prompt. */
  context: Record<string, unknown>;
  /** Seconds until the question expires, when it was sent. */
  expiresIn: number;
}

/**
 * Why the server did not record an answer sent with {@link StreamingHandle.answer}
 * or {@link StreamingHandle.decline}. For every code but `ALREADY_ANSWERED` the
 * question still waits, so the person can answer again.
 */
export interface HumanInputError {
  /** The question the answer was for. */
  requestId: string;
  /**
   * `REFUSED` (not authorized to answer it), `MALFORMED` (not the expected
   * answer), `TOO_LARGE`, `BUSY` (a run parked on the question could not record
   * it now: nothing was recorded, send the same answer again),
   * `ALREADY_ANSWERED` (the question ended elsewhere: another answer, its
   * expiry or a cancel was recorded first; drop it), or a newer code.
   */
  code: 'REFUSED' | 'MALFORMED' | 'TOO_LARGE' | 'BUSY' | 'ALREADY_ANSWERED' | (string & {});
  /** The server's message, safe to show. */
  message: string;
  /** Whether the same answer can be sent again as it is (`BUSY`). */
  retry: boolean;
  /** Whether the question no longer waits (`ALREADY_ANSWERED`): it can no longer be answered. */
  ended: boolean;
}

/**
 * A durable run parked on a question that outlives its turn (the server's
 * `ai.run.parked` metadata frame, right after the question's
 * `human-input-required` frame): no thread waits on it and its turn's stream
 * stops without a terminal frame. The run is not over: it wakes once the
 * question is answered, declined or expires, and streams on under its run id.
 */
export interface RunParked {
  /** The question the run parked on (`hin_…`). */
  requestId: string;
  /** When the question expires (ISO-8601), or `null` when the server sent none. */
  expiresAt: string | null;
}

/**
 * Event handlers for a streaming session.
 */
export interface StreamingHandlers {
  /** Called for each streaming text fragment received from the LLM. */
  onStreamingText?: (text: string, seq: number) => void;
  /**
   * Called when a member of an `@AiEndpoint(broadcastReply = true)` room sent
   * a prompt the room's admission let through: the server echoes it to every
   * member before the model is called, ahead of the model's reply (a frame the
   * `@Prompt` method sends itself before `stream()` can precede it). It is not
   * echoed for a turn answered without `session.stream(prompt)`. `from` is the opaque
   * room member id of the member who sent it (`roomMemberId` of its tracking
   * id, never the tracking id); `own` is `true` when that is this connection's
   * (its UI usually shows its own prompt already).
   */
  onPrompt?: (text: string, from: string, own: boolean) => void;
  /** Called when the server signals progress (e.g. "Thinking…"). */
  onProgress?: (message: string, seq: number) => void;
  /** Called when the stream completes, with an optional summary. */
  onComplete?: (summary?: string) => void;
  /**
   * Called when the server cut the run short and ended it with its terminal
   * `cancelled` frame, with the reason. The run is over: no `complete` or
   * `error` follows. It is not a failure, so {@link #onError} does not fire.
   * Without this handler a cancelled run ends through {@link #onComplete}
   * (with no summary), so code written before the frame existed stops its
   * "streaming" state instead of waiting forever.
   */
  onCancelled?: (reason: CancelReason) => void;
  /**
   * Called on error. `undelivered` is `true` when a sent message was not
   * delivered while the connection stayed up (see `isSendError`).
   */
  onError?: (error: string, undelivered?: boolean) => void;
  /**
   * Called when the server denied the turn via governance (scope breach,
   * MS-schema rule hit, kill switch armed) or a guardrail (PII, cost ceiling).
   * When this fires, {@link #onError} also fires with the same raw string so
   * code that cares only about error display keeps working; new code should
   * check for {@link PolicyDenial} first and fall back to {@link #onError}
   * only for transport-level failures.
   */
  onPolicyDenied?: (denial: PolicyDenial) => void;
  /** Called on metadata events (model name, streaming text count, etc.). */
  onMetadata?: (key: string, value: unknown) => void;
  /** Called for structured AiEvent messages (tool calls, agent steps, entities, etc.). */
  onAiEvent?: (event: string, data: Record<string, unknown>) => void;
  /**
   * Called for each typed tool-part lifecycle event (tool-call started, result,
   * error). The typed counterpart to {@link #onAiEvent} for tool events; both
   * fire so existing untyped consumers keep working.
   */
  onToolPart?: (part: ToolPart) => void;
  /**
   * Called when the server asks a person a question and waits for the answer
   * (`human-input-required`). The typed counterpart to {@link #onAiEvent},
   * which fires too. Answer with {@link StreamingHandle.answer}, decline with
   * {@link StreamingHandle.decline}.
   */
  onHumanInput?: (question: HumanInputQuestion) => void;
  /**
   * Called when the server refused an answer to a question (its own `error`
   * frame, which never ends the turn that asked): the question still waits.
   */
  onHumanInputError?: (error: HumanInputError) => void;
  /**
   * Called when the run of the turn this handle follows parked on a question
   * (the `ai.run.parked` metadata frame, which {@link #onMetadata} still
   * receives). The turn is not streaming any more although no terminal frame
   * came: a UI stops its "generating" state, keeps the question answerable and
   * lets the person type. Once the question is answered the run wakes and its
   * frames reach the same handlers, then its terminal frame ends the turn.
   */
  onRunParked?: (parked: RunParked) => void;
  /** Called when the session completes, errors or is cancelled, with aggregated stats and routing info. */
  onSessionComplete?: (stats: SessionStats, routing: RoutingInfo) => void;
  /**
   * Called when the underlying transport opens (initial connect or reconnect
   * succeeds). Pairs with the server-side @AiEndpoint disconnect /
   * stream-resume work — UI can clear any "reconnecting" indicator here.
   */
  onOpen?: () => void;
  /**
   * Called when the underlying transport closes. Server-side cancellation
   * (AiStreamingSession.cancelInflight) fires this on the client, letting
   * the UI surface "session interrupted" without waiting for a heartbeat
   * timeout.
   */
  onClose?: () => void;
  /**
   * Called every time the client begins a reconnection attempt. With
   * @AiEndpoint(streamCache = UUIDBroadcasterCache.class), the server
   * replays cached frames on reconnect — UI should keep the existing
   * conversation visible and show a transient "reconnecting" indicator
   * rather than clearing state.
   */
  onReconnect?: () => void;
  /**
   * Called when the client-side heartbeat watchdog expires before the next
   * server heartbeat lands. Pairs with @AiEndpoint(heartbeatSeconds=N).
   * UI typically surfaces "connection lost — retrying" and lets the
   * reconnect loop run.
   */
  onClientTimeout?: () => void;
  /**
   * Called when a connection is re-established after a disconnect (not on
   * first open). Use this to dismiss a "reconnecting" toast or show a
   * brief "back online" confirmation.
   */
  onReopen?: () => void;
  /**
   * Called when the primary transport fails and a fallback is attempted.
   * The reason string is the underlying error message.
   */
  onTransportFailure?: (reason: string) => void;
  /**
   * Called when reconnect attempts have been exhausted. UI should
   * surface a terminal "connection lost" state and offer a manual
   * retry button.
   */
  onFailureToReconnect?: () => void;
  /**
   * Called for *every* raw message received on the subscription, including
   * frames that are not part of the streaming protocol (presence events,
   * room broadcasts, etc.). Use this when an {@code @AiEndpoint} also
   * publishes auxiliary protocol frames over the same broadcaster — the
   * classroom sample broadcasts presence join/leave alongside AI
   * streaming and the same hook consumes both. Streaming frames are still
   * dispatched through the typed callbacks above; this hook is purely
   * additive.
   */
  onRawMessage?: (raw: string) => void;
}

/**
 * A handle to an active streaming session.
 */
export interface StreamingHandle {
  /** The session ID assigned by the server. */
  readonly sessionId: string | null;
  /**
   * What this handle's subscription received of each AI session
   * (`Subscription.resumePoint`): pass it as `AtmosphereRequest.resume` to
   * the handle that replaces this one, so the server writes the new one what
   * this one missed, once.
   */
  readonly resumePoint: string | null;
  /**
   * Resilience tracker for this session. Subscribe to its `onChange` to
   * receive reactive connection-status updates, or read its `snapshot`
   * for the current phase.
   */
  readonly connectionStatus: import('../resilience').ConnectionStatus;
  /**
   * The question the run of the followed turn is parked on
   * ({@link StreamingHandlers.onRunParked}), or `null`: cleared when the run
   * streams on or ends, when the question ended elsewhere (`ALREADY_ANSWERED`)
   * and on {@link #send}. A `send` while a run is parked follows the new turn:
   * the parked run's later frames are then not reported on this handle (a
   * subscription that reattaches with its run id receives them).
   */
  readonly parked: RunParked | null;
  /** Send a prompt/message to the server to start or continue streaming. */
  /** Send a prompt; returns the run id it went under when the request mints one (`clientRunId`), else `null`. */
  send(message: string | object, options?: SendOptions): string | null;
  /**
   * Forget the current session id and sequence watermark so the next batch
   * of server frames is adopted as a fresh turn.
   *
   * {@link #send} already does this for every message it pushes. Call it
   * explicitly when a prompt reaches the server by some path that bypasses
   * {@link #send} — notably an {@code request.offlineQueue} entry drained by
   * the transport on reconnect. Without the reset the drained turn arrives
   * carrying a new server session id, fails the `msg.sessionId !== sessionId`
   * guard, and every frame of the answer is discarded.
   */
  resetSession(): void;
  /**
   * Answer the question `requestId` (from {@link StreamingHandlers.onHumanInput})
   * with `value`, sent as JSON: a string for a `{"type":"string"}` schema, an
   * object, number or boolean otherwise. Sent as a control frame: it does not
   * start a new turn, and the handle keeps following the turn that asked.
   *
   * @throws Error when `requestId` is not a question id (`hin_…`) or `value` is `undefined`
   */
  answer(requestId: string, value: unknown): void;
  /**
   * Decline the question `requestId`, with an optional reason the server
   * passes on. Sent as a control frame, as {@link #answer} is.
   *
   * @throws Error when `requestId` is not a question id (`hin_…`)
   */
  decline(requestId: string, reason?: string): void;
  /**
   * Suspend the underlying subscription: the connection stays open but
   * frames that arrive while suspended are dropped, not buffered.
   */
  suspend(): void;
  /** Resume a subscription previously suspended with {@link #suspend}. */
  resume(): Promise<void>;
  /** Close the streaming session. */
  close(): Promise<void>;
}
