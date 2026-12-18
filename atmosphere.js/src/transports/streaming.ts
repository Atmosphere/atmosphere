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
 * HTTP Streaming transport implementation.
 *
 * Opens a long-lived fetch connection and reads the response body
 * incrementally via ReadableStream. Unlike long-polling, the connection
 * stays open and data is read progressively.
 */
export class StreamingTransport<T = unknown> extends BaseTransport<T> {
  private abortController: AbortController | null = null;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private aborted = false;
  private opened = false;

  get name(): string {
    return 'streaming';
  }

  async connect(): Promise<void> {
    this._state = 'connecting';
    this.aborted = false;
    this.opened = false;

    this.protocol.setPushFunction((msg) => this.send(msg));

    const { url, headers } = this.buildFetchRequest();
    logger.debug(`Streaming connect: ${url}`);

    this.abortController = new AbortController();

    let response: Response;
    try {
      response = await fetch(url, {
        headers: { ...headers, 'Content-Type': this.request.contentType ?? 'text/plain' },
        credentials: this.request.withCredentials ? 'include' : 'same-origin',
        signal: this.abortController.signal,
      });
    } catch (error) {
      if (this.aborted || (error as Error).name === 'AbortError') return;
      const connectError = new Error('Streaming connection error');
      this.handleError(connectError, this.failedAttemptWillRetry());
      throw connectError;
    }

    if (!response.ok || !response.body) {
      const error = new Error(`Streaming connection failed: ${response.status}`);
      this.handleError(error, this.failedAttemptWillRetry());
      throw error;
    }

    // Connection established
    this.opened = true;
    this.reconnectAttempts = 0;
    this.protocol.extractSessionToken((name) => response.headers.get(name));
    this.handleAuthHeaders((name) => response.headers.get(name));

    const openResponse: AtmosphereResponse<T> = {
      status: 200,
      reasonPhrase: 'OK',
      responseBody: '' as T,
      messages: [],
      headers: {},
      state: 'open',
      transport: 'streaming',
      error: null,
      request: this.request,
    };

    if (!this.request.enableProtocol) {
      this.notifyOpen(openResponse);
      this.protocol.startHeartbeat();
    } else if (this.hasOpened || this.protocol.uuid !== '0') {
      // Server sends the protocol handshake only on the first connection;
      // subsequent reopens (with an existing tracking-id) won't repeat it,
      // nor does a first connection under a tracking id carried over from a
      // subscription it replaces (request.trackingId),
      // so fire reopen + restart the heartbeat from the cached config (#294).
      this.notifyHandshakeOpen();
    }

    // Read stream incrementally in the background
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    this.readStream(reader, decoder);
  }

  async disconnect(): Promise<void> {
    this.aborted = true;

    if (this.reconnectTimer !== null) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    this.protocol.stopHeartbeat();

    if (this.abortController) {
      this.abortController.abort();
      this.abortController = null;
    }

    this._state = 'disconnected';
  }

  send(message: string | ArrayBuffer): void {
    const outgoing = this.applyOutgoing(message);

    this.postMessage({
      method: 'POST',
      headers: { 'Content-Type': this.request.contentType ?? 'text/plain' },
      credentials: this.request.withCredentials ? 'include' : 'same-origin',
      body: outgoing instanceof ArrayBuffer ? new Blob([outgoing]) : outgoing,
    }).catch((error) => {
      logger.warn('Streaming POST send failed:', error);
    });
  }

  private async readStream(
    reader: ReadableStreamDefaultReader<Uint8Array>,
    decoder: TextDecoder,
  ): Promise<void> {
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done || this.aborted) break;
        const chunk = decoder.decode(value, { stream: true });
        this.handleChunk(chunk);
      }
    } catch (error) {
      if (this.aborted || (error as Error).name === 'AbortError') return;
      if (this.opened) {
        this.handleClose();
      } else {
        // Not followed by handleClose, so nothing is retried.
        this.handleError(error as Error, false);
      }
      return;
    }
    // Stream ended normally
    if (this.opened && !this.aborted) {
      this.handleClose();
    }
  }

  private handleChunk(chunk: string): void {
    this.noteFrameReceived();
    const result = this.protocol.processMessage(chunk, this.request);

    if (result === null) {
      // Handshake or partial message
      this.notifyHandshakeOpen();
      return;
    }

    // Handshake may also arrive with trailing payload (issue #294).
    if (result.wasHandshake) {
      this.notifyHandshakeOpen();
    }

    for (const msg of result.messages) {
      if (msg === this.protocol.heartbeatPadding) {
        continue;
      }

      const response: AtmosphereResponse<T> = {
        status: 200,
        reasonPhrase: 'OK',
        responseBody: this.applyIncoming(msg) as T,
        messages: [msg],
        headers: {},
        state: 'messageReceived',
        transport: 'streaming',
        error: null,
        request: this.request,
      };
      this.notifyMessage(response);
    }
  }

  private handleClose(): void {
    logger.info('Streaming connection closed');
    this.protocol.stopHeartbeat();

    const response: AtmosphereResponse<T> = {
      status: 0,
      reasonPhrase: 'Streaming connection closed',
      responseBody: '' as T,
      messages: [],
      headers: {},
      state: 'closed',
      transport: 'streaming',
      error: null,
      request: this.request,
    };
    this.notifyClose(response);

    if (
      !this.aborted &&
      this.request.reconnect &&
      this.reconnectAttempts < this.maxReconnectAttempts()
    ) {
      this.scheduleReconnect();
    } else if (!this.aborted && this.request.reconnect) {
      this.notifyFailureToReconnect(response);
    }
  }

  private handleError(error: Error, willRetry: boolean): void {
    logger.debug('Streaming error:', error);
    this.protocol.stopHeartbeat();
    this.notifyError(error, willRetry);
  }

  /**
   * A failed connect is retried only when it is a reconnect attempt: the
   * reconnect timer re-enters handleClose. The initial connect rejects to
   * `subscribe()` instead.
   */
  private failedAttemptWillRetry(): boolean {
    return this.reconnectAttempts > 0 && !this.aborted && this.reconnectAllowed();
  }

  private scheduleReconnect(): void {
    const delay = this.nextReconnectDelay();
    this.reconnectAttempts++;

    logger.info(`Streaming reconnect attempt ${this.reconnectAttempts} in ${delay}ms`);

    this.notifyReconnect(this.request, {
      status: 0,
      reasonPhrase: 'Reconnecting',
      responseBody: '' as T,
      messages: [],
      headers: {},
      state: 'reconnecting',
      transport: 'streaming',
      error: null,
      request: this.request,
    });

    this.reconnectTimer = setTimeout(() => {
      this.protocol.reset();
      this.opened = false;
      this.connect().catch((error) => {
        // notifyError already reported this attempt at the level its willRetry selects.
        logger.debug('Streaming reconnection failed:', error);
        // Re-enter the close flow so the retry quota and delay policy apply to
        // the next attempt too; otherwise one failed attempt ends the chain.
        if (!this.aborted) {
          this.handleClose();
        }
      });
    }, delay);
  }
}
