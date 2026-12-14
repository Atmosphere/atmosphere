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

import { describe, it, expect, vi, beforeEach } from 'vitest';
import { subscribeStreaming } from '../../src/streaming';
import { humanInputAnswer, humanInputDecline, parseHumanInputQuestion } from '../../src/streaming/human-input';
import { Atmosphere } from '../../src/core/atmosphere';
import type { StreamingHandlers } from '../../src/streaming/types';
import type { SubscriptionHandlers, Subscription } from '../../src/types';

const QUESTION = {
  event: 'human-input-required',
  data: {
    requestId: 'hin_c1af25de4a2b7b1c74e8b6b9',
    questionKey: 'plan',
    prompt: 'Where should we publish?',
    jsonSchema: '{"type":"object","properties":{"channel":{"type":"string"}}}',
    context: { order: 'A-1042' },
    expiresIn: 28,
  },
  sessionId: 's1',
  seq: 2,
};

describe('human input on a streaming handle', () => {
  let mockAtmosphere: Atmosphere;
  let capturedHandlers: SubscriptionHandlers<string>;
  let mockSubscription: Subscription;

  beforeEach(() => {
    mockSubscription = {
      id: 'sub-1',
      state: 'connected' as const,
      push: vi.fn(),
      pushPrompt: vi.fn().mockReturnValue('run-1'),
      close: vi.fn().mockResolvedValue(undefined),
      suspend: vi.fn(),
      resume: vi.fn().mockResolvedValue(undefined),
      on: vi.fn(),
      off: vi.fn(),
    } as unknown as Subscription;
    mockAtmosphere = {
      subscribe: vi.fn().mockImplementation((_req, handlers) => {
        capturedHandlers = handlers;
        return Promise.resolve(mockSubscription);
      }),
    } as unknown as Atmosphere;
  });

  function deliver(frame: object) {
    capturedHandlers.message!({
      responseBody: JSON.stringify(frame),
      status: 200,
      reasonPhrase: 'OK',
      messages: [],
      headers: {},
      state: 'messageReceived',
      transport: 'websocket',
      error: null,
    });
  }

  async function open(handlers: StreamingHandlers, clientRunId = false) {
    return subscribeStreaming(mockAtmosphere,
      { url: '/ai/human-input', transport: 'websocket', ...(clientRunId ? { clientRunId: true } : {}) },
      handlers);
  }

  it('reports the question typed through onHumanInput and still through onAiEvent', async () => {
    const onHumanInput = vi.fn();
    const onAiEvent = vi.fn();
    await open({ onHumanInput, onAiEvent });

    deliver(QUESTION);

    expect(onHumanInput).toHaveBeenCalledWith({
      requestId: 'hin_c1af25de4a2b7b1c74e8b6b9',
      questionKey: 'plan',
      prompt: 'Where should we publish?',
      jsonSchema: { type: 'object', properties: { channel: { type: 'string' } } },
      context: { order: 'A-1042' },
      expiresIn: 28,
    });
    expect(onAiEvent).toHaveBeenCalledWith('human-input-required', QUESTION.data);
  });

  it('answers with JSON on a control frame that keeps following the turn that asked', async () => {
    const onStreamingText = vi.fn();
    const onComplete = vi.fn();
    const handle = await open({ onStreamingText, onComplete }, true);
    deliver({ type: 'streaming-text', data: 'Let me ask. ', sessionId: 's1', seq: 1 });
    deliver(QUESTION);

    handle.answer('hin_c1af25de4a2b7b1c74e8b6b9', { channel: 'launch', publish: true });

    expect(mockSubscription.push).toHaveBeenCalledWith(
      '/__approval/hin_c1af25de4a2b7b1c74e8b6b9/respond {"channel":"launch","publish":true}');
    expect(mockSubscription.pushPrompt).not.toHaveBeenCalled();
    expect(handle.sessionId).toBe('s1');
    // The rest of the reply arrives on the same session and is not dropped.
    deliver({ type: 'streaming-text', data: 'publishing to launch', sessionId: 's1', seq: 3 });
    deliver({ type: 'complete', sessionId: 's1', seq: 4 });
    expect(onStreamingText).toHaveBeenLastCalledWith('publishing to launch', 3);
    expect(onComplete).toHaveBeenCalled();
  });

  it('sends a string answer as a JSON string', async () => {
    const handle = await open({});
    handle.answer('hin_abc123', '#launch');
    expect(mockSubscription.push).toHaveBeenCalledWith('/__approval/hin_abc123/respond "#launch"');
  });

  it('declines with and without a reason', async () => {
    const handle = await open({});
    handle.decline('hin_abc123', 'not before Monday');
    handle.decline('hin_abc123');
    expect(mockSubscription.push).toHaveBeenNthCalledWith(1, '/__approval/hin_abc123/deny not before Monday');
    expect(mockSubscription.push).toHaveBeenNthCalledWith(2, '/__approval/hin_abc123/deny');
  });

  it('refuses a request id that is not a question id, sending nothing', async () => {
    const handle = await open({});
    expect(() => handle.answer('apr_123', true)).toThrow(/human-input request id/);
    expect(() => handle.answer('hin_../../x', true)).toThrow(/human-input request id/);
    expect(() => handle.decline('hin_ 1 /respond', 'x')).toThrow(/human-input request id/);
    expect(() => handle.answer('hin_abc', undefined)).toThrow(/needs a value/);
    expect(mockSubscription.push).not.toHaveBeenCalled();
  });

  it('tells a refused answer through onHumanInputError without ending the turn that asked', async () => {
    const onHumanInputError = vi.fn();
    const onError = vi.fn();
    const onSessionComplete = vi.fn();
    const onStreamingText = vi.fn();
    const handle = await open({ onHumanInputError, onError, onSessionComplete, onStreamingText });
    deliver({ type: 'streaming-text', data: 'Let me ask. ', sessionId: 's1', seq: 1 });
    deliver(QUESTION);

    deliver({
      type: 'error', data: 'Human input answer refused: it does not read as the expected answer',
      code: 'MALFORMED', requestId: 'hin_c1af25de4a2b7b1c74e8b6b9', recoverable: true,
      sessionId: 'refusal-1', seq: 1,
    });

    expect(onHumanInputError).toHaveBeenCalledWith({
      requestId: 'hin_c1af25de4a2b7b1c74e8b6b9',
      code: 'MALFORMED',
      message: 'Human input answer refused: it does not read as the expected answer',
    });
    expect(onError).not.toHaveBeenCalled();
    expect(onSessionComplete).not.toHaveBeenCalled();
    expect(handle.sessionId).toBe('s1');
    deliver({ type: 'streaming-text', data: 'publishing', sessionId: 's1', seq: 3 });
    expect(onStreamingText).toHaveBeenLastCalledWith('publishing', 3);
  });

  it('reports a question the run replays after a reconnect, once', async () => {
    const onHumanInput = vi.fn();
    const onStreamingText = vi.fn();
    await open({ onHumanInput, onStreamingText });
    deliver({ type: 'metadata', key: 'X-Atmosphere-Run-Id', value: 'run-1', sessionId: 's1', seq: 1 });
    deliver({ type: 'streaming-text', data: 'Let me ask. ', sessionId: 's1', seq: 2 });

    // The connection dropped while the turn asked; the replay writes the run
    // again under its run id, the question included.
    deliver({ type: 'streaming-text', data: 'Let me ask. ', sessionId: 'run-1', seq: 2 });
    deliver({ ...QUESTION, sessionId: 'run-1', seq: 3 });
    // A second replay (another reconnect) writes it again: not reported twice.
    deliver({ ...QUESTION, sessionId: 'run-1', seq: 3 });

    expect(onHumanInput).toHaveBeenCalledTimes(1);
    expect(onHumanInput.mock.calls[0][0].requestId).toBe('hin_c1af25de4a2b7b1c74e8b6b9');
    expect(onStreamingText).toHaveBeenCalledTimes(1);
  });

  it('reports a question asked again under the same id once the first ask was answered', async () => {
    const onHumanInput = vi.fn();
    const handle = await open({ onHumanInput });
    deliver({ type: 'metadata', key: 'X-Atmosphere-Run-Id', value: 'run-1', sessionId: 's1', seq: 1 });
    deliver(QUESTION);
    handle.answer('hin_c1af25de4a2b7b1c74e8b6b9', { channel: 'launch' });

    // The node stopped before the answer was recorded; the resumed run asks
    // again under the same request id, on the session and through the replay.
    deliver({ ...QUESTION, sessionId: 'run-1', seq: 3 });
    deliver({ ...QUESTION, seq: 5 });

    expect(onHumanInput).toHaveBeenCalledTimes(3);
  });

  it('refuses an answer JSON cannot carry, sending nothing', async () => {
    const handle = await open({});
    expect(() => handle.answer('hin_abc', () => 1)).toThrow(/needs a value/);
    expect(() => handle.answer('hin_abc', Symbol('x'))).toThrow(/needs a value/);
    expect(() => handle.answer('hin_abc', BigInt(1))).toThrow(/JSON-serializable/);
    expect(mockSubscription.push).not.toHaveBeenCalled();
  });

  it('keeps an ordinary error an error', async () => {
    const onHumanInputError = vi.fn();
    const onError = vi.fn();
    await open({ onHumanInputError, onError });
    deliver({ type: 'error', data: 'provider down', sessionId: 's1', seq: 1 });
    expect(onError).toHaveBeenCalledWith('provider down');
    expect(onHumanInputError).not.toHaveBeenCalled();
  });
});

describe('human input frames', () => {
  it('builds the wire frames', () => {
    expect(humanInputAnswer('hin_A1', 42)).toBe('/__approval/hin_A1/respond 42');
    expect(humanInputDecline('hin_A1', '  ')).toBe('/__approval/hin_A1/deny');
    expect(humanInputDecline('hin_A1', ' not\n before\tMonday ')).toBe('/__approval/hin_A1/deny not before Monday');
  });

  it('reads a question with an unparseable schema as having none, and ignores one with no id', () => {
    expect(parseHumanInputQuestion({ requestId: 'hin_A1', jsonSchema: 'not json' })?.jsonSchema).toBeNull();
    expect(parseHumanInputQuestion({ requestId: 'apr_1' })).toBeNull();
  });
});
