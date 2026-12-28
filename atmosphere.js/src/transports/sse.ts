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

/**
 * Server-Sent Events (SSE) transport implementation.
 *
 * Uses the browser EventSource API for server-to-client streaming.
 * Messages are sent via HTTP POST (fetch).
 */
export class SSETransport<T = unknown> extends BaseTransport<T> {
  private eventSource: EventSource | null = null;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;

  get name(): string {
    return 'sse';
  }

  static isAvailable(): boolean {
    return typeof EventSource !== 'undefined';
  }

  /**
   * `EventSource` cannot set headers: the connection sent its custom headers
   * and auth token as query parameters, and so does its close message.
   */
  protected closeMessageSendsRealHeaders(): boolean {
    return false;
  }

  async connect(): Promise<void> {
    if (!SSETransport.isAvailable()) {
      throw new Error('SSE (EventSource) is not supported in this environment');
    }

    return new Promise((resolve, reject) => {
      try {
        this._state = 'connecting';
        const url = this.protocol.buildUrl(this.request);

        logger.debug(`Connecting SSE: ${url}`);

        this.eventSource = new EventSource(url, {
          withCredentials: this.request.withCredentials ?? false,
        });

        this.eventSource.onopen = () => {
          this.handleOpen();
          resolve();
        };

        this.eventSource.onmessage = (event) => {
          this.handleMessage(event);
        };

        this.eventSource.onerror = () => {
          if (this._state === 'connecting') {
            const error = new Error('SSE connection failed');
            this.handleError(error, this.failedAttemptWillRetry());
            reject(error);
          } else {
            this.handleClose();
          }
        };
      } catch (error) {
        this.handleError(error as Error, this.failedAttemptWillRetry());
        reject(error);
      }
    });
  }

  async disconnect(): Promise<void> {
    if (this.reconnectTimer !== null) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    this.protocol.stopHeartbeat();

    if (this.eventSource) {
      this.eventSource.close();
      this.eventSource = null;
    }

    this._state = 'disconnected';
  }

  send(message: string | ArrayBuffer): void {
    // SSE is server-to-client only; send via HTTP POST
    const outgoing = this.applyOutgoing(message);

    this.postMessage({
      method: 'POST',
      headers: { 'Content-Type': this.request.contentType ?? 'text/plain' },
      credentials: this.request.withCredentials ? 'include' : 'same-origin',
      body: outgoing instanceof ArrayBuffer ? new Blob([outgoing]) : outgoing,
    }).then((response) => {
      if (response.ok) {
        this.protocol.extractSessionToken((name) => response.headers.get(name));
        this.handleAuthHeaders((name) => response.headers.get(name));
      }
    }).catch((error) => {
      logger.warn('SSE POST send failed:', error);
    });
  }

  private handleOpen(): void {
    this.reconnectAttempts = 0;
    logger.info('SSE connection established');

    this.protocol.setPushFunction((msg) => this.send(msg));

    const response: AtmosphereResponse<T> = {
      status: 200,
      reasonPhrase: 'OK',
      responseBody: '' as T,
      messages: [],
      headers: {},
      state: 'open',
      transport: 'sse',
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
    const result = this.protocol.processMessage(event.data, this.request);

    if (result === null) {
      // Handshake processed or partial message buffered
      this.notifyHandshakeOpen();
      return;
    }

    // Handshake may also arrive with trailing payload (issue #294).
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
        transport: 'sse',
        error: null,
        request: this.request,
      };
      this.notifyMessage(response);
    }
  }

  private handleClose(): void {
    logger.info('SSE connection closed');
    this.protocol.stopHeartbeat();

    const response: AtmosphereResponse<T> = {
      status: 0,
      reasonPhrase: 'SSE connection lost',
      responseBody: '' as T,
      messages: [],
      headers: {},
      state: 'closed',
      transport: 'sse',
      error: null,
      request: this.request,
    };

    this.notifyClose(response);

    if (this.eventSource) {
      this.eventSource.close();
      this.eventSource = null;
    }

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
    logger.debug('SSE error:', error);
    this.protocol.stopHeartbeat();
    this.notifyError(error, willRetry);
  }

  /**
   * A failed connect is retried only when it is a reconnect attempt: the
   * reconnect timer re-enters handleClose. The initial connect rejects to
   * `subscribe()` instead.
   */
  private failedAttemptWillRetry(): boolean {
    return this.reconnectAttempts > 0 && this.reconnectAllowed();
  }

  private scheduleReconnect(): void {
    const delay = this.nextReconnectDelay();
    this.reconnectAttempts++;

    logger.info(`SSE reconnect attempt ${this.reconnectAttempts} in ${delay}ms`);

    this.notifyReconnect(this.request, {
      status: 0,
      reasonPhrase: 'Reconnecting',
      responseBody: '' as T,
      messages: [],
      headers: {},
      state: 'reconnecting',
      transport: 'sse',
      error: null,
      request: this.request,
    });

    this.reconnectTimer = setTimeout(() => {
      this.protocol.reset();
      this.connect().catch((error) => {
        // notifyError already reported this attempt at the level its willRetry selects.
        logger.debug('SSE reconnection failed:', error);
        // Re-enter the close flow so the retry quota and delay policy apply to
        // the next attempt too; otherwise one failed attempt ends the chain.
        this.handleClose();
      });
    }, delay);
  }
}
