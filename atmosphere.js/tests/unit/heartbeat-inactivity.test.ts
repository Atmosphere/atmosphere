/*
 * Copyright 2008-2026 Async-IO.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { WebSocketTransport } from '../../src/transports/websocket';
import { SSETransport } from '../../src/transports/sse';
import type { AtmosphereRequest, SubscriptionHandlers } from '../../src/types';

/*
 * A heartbeat padding frame is never handed to the application, but it proves
 * the connection is alive: it must start the inactivity timeout over, so
 * `timeout` fires only when the server has gone quiet.
 */
describe('inactivity timeout and server heartbeats', () => {
  let handlers: SubscriptionHandlers;

  beforeEach(() => {
    vi.useFakeTimers();
    handlers = {
      open: vi.fn(),
      message: vi.fn(),
      close: vi.fn(),
      error: vi.fn(),
      clientTimeout: vi.fn(),
    };
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('a heartbeat over WebSocket resets the timeout without reaching the application', async () => {
    const ws: any = {
      send: vi.fn(),
      close: vi.fn(),
      readyState: WebSocket.OPEN,
      onopen: null,
      onmessage: null,
      onerror: null,
      onclose: null,
      binaryType: 'arraybuffer',
    };
    global.WebSocket = vi.fn(function () { return ws; }) as any;
    const request: AtmosphereRequest = { url: 'ws://localhost/chat', transport: 'websocket', timeout: 1000 };
    const transport = new WebSocketTransport(request, handlers);
    const connected = transport.connect();
    ws.onopen?.({ type: 'open' });
    await connected;

    vi.advanceTimersByTime(800);
    ws.onmessage?.({ data: 'X' });
    vi.advanceTimersByTime(800);
    expect(handlers.clientTimeout).not.toHaveBeenCalled();
    expect(handlers.message).not.toHaveBeenCalled();

    vi.advanceTimersByTime(300);
    expect(handlers.clientTimeout).toHaveBeenCalledTimes(1);
  });

  it('a heartbeat over SSE resets the timeout without reaching the application', async () => {
    const source: any = { close: vi.fn(), onopen: null, onmessage: null, onerror: null };
    global.EventSource = vi.fn(function () { return source; }) as any;
    const request: AtmosphereRequest = { url: 'http://localhost/chat', transport: 'sse', timeout: 1000 };
    const transport = new SSETransport(request, handlers);
    const connected = transport.connect();
    source.onopen?.({} as Event);
    await connected;

    vi.advanceTimersByTime(800);
    source.onmessage?.({ data: 'X' } as MessageEvent);
    vi.advanceTimersByTime(800);
    expect(handlers.clientTimeout).not.toHaveBeenCalled();
    expect(handlers.message).not.toHaveBeenCalled();

    vi.advanceTimersByTime(300);
    expect(handlers.clientTimeout).toHaveBeenCalledTimes(1);
  });
});
