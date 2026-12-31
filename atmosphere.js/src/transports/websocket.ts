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

import { BaseTransport } from './base';
import type { AtmosphereResponse } from '../types';
import { logger } from '../utils/logger';

/** A socket open for this long worked, even when nothing was said on it. */
const STABLE_CONNECTION_MS = 10_000;

/**
 * WebSocket transport implementation.
 *
 * Full-duplex communication via the browser WebSocket API.
 * Supports the Atmosphere protocol handshake, heartbeat, and
 * length-delimited message tracking.
 */
export class WebSocketTransport<T = unknown> extends BaseTransport<T> {
  private openedAt = 0;
  private ws: WebSocket | null = null;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  /** Set by disconnect(): the close is deliberate, so it neither reports nor reconnects. */
  private aborted = false;

  get name(): string {
    return 'websocket';
  }

  /** Closing the socket tells the server; no close message is needed. */
  get needsCloseMessage(): boolean {
    return false;
  }

  async connect(): Promise<void> {
    return new Promise((resolve, reject) => {
      try {
        this._state = 'connecting';
        this.aborted = false;
        const wsUrl = this.buildWebSocketUrl(this.request.url);

        logger.debug(`Connecting to WebSocket: ${wsUrl}`);
        this.ws = new WebSocket(wsUrl);
        this.ws.binaryType = 'arraybuffer';

        this.ws.onopen = () => {
          this.handleOpen();
          resolve();
        };

        this.ws.onmessage = (event) => {
          this.handleMessage(event);
        };

        this.ws.onerror = () => {
          const error = new Error('WebSocket connection error');
          this.noteConnectionEnded();
          if (!this.aborted) {
            // The browser fires onclose right after onerror, and handleClose
            // reconnects while the quota allows it.
            this.handleError(error, !this.request.closed && this.reconnectAllowed());
          }
          reject(error);
        };

        this.ws.onclose = (event) => {
          this.handleClose(event);
        };
      } catch (error) {
        // No socket was created, so no onclose follows: nothing is retried.
        this.handleError(error as Error, false);
        reject(error);
      }
    });
  }

  async disconnect(): Promise<void> {
    this.aborted = true;
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    this.protocol.stopHeartbeat();

    // A socket still connecting (a reconnect in flight) is closed too, or it
    // would open after the subscription was closed.
    if (this.ws?.readyState === WebSocket.OPEN || this.ws?.readyState === WebSocket.CONNECTING) {
      // 1000 tells the server the client left; with no code it sees 1005 and
      // reports the close to @Disconnect as a lost connection.
      this.ws.close(1000, 'Client disconnect');
    }

    this.ws = null;
    this._state = 'disconnected';
  }

  send(message: string | ArrayBuffer): void {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
      throw new Error('WebSocket is not connected');
    }
    this.ws.send(this.applyOutgoing(message));
  }

  private buildWebSocketUrl(_url: string): string {
    const builtUrl = this.protocol.buildUrl(this.request);
    let base: string | undefined;
    if (typeof window !== 'undefined' && window.location?.href) {
      base = window.location.href;
    }
    if (!base) {
      // React Native or non-browser environment — URL must be absolute
      try {
        new URL(builtUrl);
      } catch {
        throw new Error(
          'In React Native or non-browser environments, request.url must be an absolute URL ' +
          `(e.g. "https://example.com/chat"). Got: "${this.request.url}"`,
        );
      }
    }
    const fullUrl = new URL(builtUrl, base);
    fullUrl.protocol = fullUrl.protocol.replace('http', 'ws');
    return fullUrl.toString();
  }

  private handleOpen(): void {
    // reconnectAttempts is not reset here: a server that refuses the client
    // may accept the socket and close it at once. The connection works once it
    // delivered a message (deliver()), or stayed open (noteConnectionEnded()).
    this.openedAt = Date.now();
    logger.info('WebSocket connection established');

    this.protocol.setPushFunction((msg) => this.send(msg));

    const response: AtmosphereResponse<T> = {
      status: 200,
      reasonPhrase: 'OK',
      responseBody: '' as T,
      messages: [],
      headers: {},
      state: 'open',
      transport: 'websocket',
      error: null,
      request: this.request,
    };

    if (!this.request.enableProtocol) {
      this.notifyOpen(response);
      this.protocol.startHeartbeat();
    } else if (this.hasOpened || this.protocol.uuid !== '0') {
      // Server sends the protocol handshake only on the first connection;
      // subsequent reopens (with an existing tracking-id) won't repeat it,
      // nor does a first connection under a tracking id carried over from a
      // subscription it replaces (request.trackingId),
      // so fire reopen + restart the heartbeat from the cached config (#294).
      this.notifyHandshakeOpen();
    }
  }

  private handleMessage(event: MessageEvent): void {
    this.noteFrameReceived();
    // Binary messages pass through directly
    if (event.data instanceof ArrayBuffer) {
      const response: AtmosphereResponse<T> = {
        status: 200,
        reasonPhrase: 'OK',
        responseBody: event.data as T,
        messages: [event.data],
        headers: {},
        state: 'messageReceived',
        transport: 'websocket',
        error: null,
        request: this.request,
      };
      this.deliver(response);
      return;
    }

    // The server's in-band durable session token: kept for the reconnect,
    // never handed to the application.
    if (typeof event.data === 'string' && this.protocol.consumeSessionTokenFrame(event.data, this.request)) {
      return;
    }

    const result = this.protocol.processMessage(event.data, this.request);

    if (result === null) {
      // Handshake processed or partial message buffered
      this.notifyHandshakeOpen();
      return;
    }

    // Handshake may also arrive with trailing payload — issue #294.
    if (result.wasHandshake) {
      this.notifyHandshakeOpen();
    }

    for (const msg of result.messages) {
      if (msg === this.protocol.heartbeatPadding) {
        continue; // Filter heartbeat padding
      }

      const response: AtmosphereResponse<T> = {
        status: 200,
        reasonPhrase: 'OK',
        responseBody: this.applyIncoming(msg) as T,
        messages: [msg],
        headers: {},
        state: 'messageReceived',
        transport: 'websocket',
        error: null,
        request: this.request,
      };
      this.deliver(response);
    }
  }

  /** Hand a message to the subscriber: the connection works, so the reconnect count starts again. */
  private deliver(response: AtmosphereResponse<T>): void {
    this.reconnectAttempts = 0;
    this.notifyMessage(response);
  }

  /** The socket failed or closed: one that stayed open worked, so the reconnect count starts again. */
  private noteConnectionEnded(): void {
    if (this.openedAt > 0 && Date.now() - this.openedAt >= STABLE_CONNECTION_MS) {
      this.reconnectAttempts = 0;
    }
    this.openedAt = 0;
  }

  private handleClose(event: CloseEvent): void {
    if (this.aborted || this.request.closed) {
      return;
    }
    this.noteConnectionEnded();

    logger.info(`WebSocket closed: code=${event.code}, reason=${event.reason}`);
    this.protocol.stopHeartbeat();

    const response: AtmosphereResponse<T> = {
      status: event.code,
      reasonPhrase: event.reason || 'Connection closed',
      responseBody: '' as T,
      messages: [],
      headers: {},
      state: 'closed',
      transport: 'websocket',
      error: null,
      request: this.request,
    };

    this.notifyClose(response);

    if (
      this.request.reconnect &&
      this.reconnectAttempts < this.maxReconnectAttempts()
    ) {
      this.scheduleReconnect();
    } else if (this.request.reconnect) {
      this.notifyFailureToReconnect(response);
    }
  }

  private handleError(error: Error, willRetry: boolean): void {
    logger.debug('WebSocket error:', error);
    this.protocol.stopHeartbeat();
    this.notifyError(error, willRetry);
  }

  private scheduleReconnect(): void {
    const delay = this.nextReconnectDelay();
    this.reconnectAttempts++;

    logger.info(
      `Scheduling reconnection attempt ${this.reconnectAttempts} in ${delay}ms`,
    );

    this.notifyReconnect(this.request, {
      status: 0,
      reasonPhrase: 'Reconnecting',
      responseBody: '' as T,
      messages: [],
      headers: {},
      state: 'reconnecting',
      transport: 'websocket',
      error: null,
      request: this.request,
    });

    this.reconnectTimer = setTimeout(() => {
      this.protocol.reset();
      this.connect().catch((error) => {
        // notifyError already reported this attempt at the level its willRetry selects.
        logger.debug('Reconnection failed:', error);
      });
    }, delay);
  }
}
