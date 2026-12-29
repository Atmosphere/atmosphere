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
package org.atmosphere.container.version;

import org.atmosphere.cache.BroadcastMessage;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.WebSocketProcessorFactory;
import org.atmosphere.websocket.WebSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.websocket.SendHandler;
import jakarta.websocket.SendResult;
import jakarta.websocket.Session;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Asynchronous based {@link Session} websocket
 *
 * @author Jeanfrancois Arcand
 */
public class JSR356WebSocket extends WebSocket {

    private final Logger logger = LoggerFactory.getLogger(JSR356WebSocket.class);
    private final Session session;
    private final Semaphore semaphore = new Semaphore(1, true);// https://issues.apache.org/bugzilla/show_bug.cgi?id=56026
    private final int writeTimeout;
    private final AtomicBoolean closed = new AtomicBoolean();
    // A failed send caches the message as it was before the AsyncIOInterceptors ran,
    // because a replay from the cache runs them again and would frame it twice.
    private final ThreadLocal<Object> untransformed = new ThreadLocal<>();

    public JSR356WebSocket(Session session, AtmosphereConfig config) {
        super(config);
        this.session = session;
        this.writeTimeout = config.getInitParameter(ApplicationConfig.WEBSOCKET_WRITE_TIMEOUT, 60 * 1000);
        session.getAsyncRemote().setSendTimeout(writeTimeout);
    }

    @Override
    public boolean isOpen() {
        return session.isOpen() && !closed.get();
    }

    @Override
    public WebSocket write(String s) throws IOException {

        if (!isOpen()) {
            throw new IOException("Socket closed {}");
        }

        boolean acquired = false;
        try {
            acquired = semaphore.tryAcquire(writeTimeout, TimeUnit.MILLISECONDS);
            if (acquired) {
                session.getAsyncRemote().sendText(s, new WriteResult(resource(), messageToCache(s)));
            } else {
                throw new IOException("Socket closed");
            }
        } catch (Throwable e) {
            if (e instanceof IOException ioe) {
                throw ioe;
            }
            handleError(e, acquired);
        }
        return this;
    }

    @Override
    public WebSocket write(byte[] data, int offset, int length) throws IOException {

        if (!isOpen()) {
            throw new IOException("Socket closed {}");
        }

        boolean acquired = false;
        try {
            acquired = semaphore.tryAcquire(writeTimeout, TimeUnit.MILLISECONDS);
            if (acquired) {
                ByteBuffer b = ByteBuffer.wrap(data, offset, length);
                session.getAsyncRemote().sendBinary(b,
                        new WriteResult(resource(), messageToCache(b.array())));
            } else {
                throw new IOException("Socket closed");
            }
        } catch (Throwable e) {
            if (e instanceof IOException ioe) {
                throw ioe;
            }
            handleError(e, acquired);
        }
        return this;
    }

    @Override
    public WebSocket write(AtmosphereResponse r, String data) throws IOException {
        untransformed.set(data);
        try {
            return super.write(r, data);
        } finally {
            untransformed.remove();
        }
    }

    @Override
    public WebSocket write(AtmosphereResponse r, byte[] b, int offset, int length) throws IOException {
        // Without interceptors what is sent is the original message, so skip the copy
        if (b != null && !filters.isEmpty() && r.getStatus() < 400) {
            // Cached in the form it is sent: a broadcast reaches a text WebSocket as bytes, and
            // what reads the cache (a replay, the AI rooms' catch-up) expects its text.
            if (binaryWrite || resource().forceBinaryWrite()) {
                untransformed.set(Arrays.copyOfRange(b, offset, offset + length));
            } else {
                String charset = r.getCharacterEncoding() == null ? "UTF-8" : r.getCharacterEncoding();
                untransformed.set(new String(b, offset, length, charset));
            }
        }
        try {
            return super.write(r, b, offset, length);
        } finally {
            untransformed.remove();
        }
    }

    private Object messageToCache(Object sent) {
        Object message = untransformed.get();
        return message != null ? message : sent;
    }

    private void handleError(Throwable e, boolean acquired) throws IOException {
        if (acquired) {
            semaphore.release();
        }

        if (e instanceof NullPointerException npe) {
            patchGlassFish(npe);
            return;
        }

        if (e instanceof RuntimeException re) {
            throw re;
        }

        throw new RuntimeException("Unexpected error while writing to socket", e);
    }

    void patchGlassFish(NullPointerException e) {
        // https://java.net/jira/browse/TYRUS-175
        logger.trace("", e);
        WebSocketProcessorFactory.getDefault().getWebSocketProcessor(config().framework()).close(this, 1002);
    }

    @Override
    public void close() {

        if (!session.isOpen() || closed.getAndSet(true)) return;

        logger.trace("WebSocket.close() for AtmosphereResource {}", resource() != null ? resource().uuid() : "null");
        try {
            session.close();
            // Tomcat may throw  https://gist.github.com/jfarcand/6702738
        } catch (Exception e) {
            logger.trace("", e);
        }
    }

    @Override
    public void close(int statusCode, String reasonText) {

        if (!session.isOpen() || closed.getAndSet(true)) return;

        logger.trace("WebSocket.close({}, {}) for AtmosphereResource {}", statusCode, reasonText,
                resource() != null ? resource().uuid() : "null");
        try {
            // RFC 6455 caps the close reason at 123 UTF-8 bytes; truncate
            // rather than let the container reject the whole close frame.
            var reason = reasonText != null && reasonText.length() > 123
                    ? reasonText.substring(0, 123) : reasonText;
            session.close(new jakarta.websocket.CloseReason(
                    jakarta.websocket.CloseReason.CloseCodes.getCloseCode(statusCode), reason));
            // Tomcat may throw  https://gist.github.com/jfarcand/6702738
        } catch (Exception e) {
            logger.trace("", e);
        }
    }

    @Override
    public WebSocket sendPing(byte[] payload) {
        if (!isOpen()) {
            throw new IllegalStateException("Socket closed");
        }
        try {
            session.getBasicRemote().sendPing(ByteBuffer.wrap(payload));
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("Failed to send WebSocket ping", e);
        }
        return this;
    }

    @Override
    public WebSocket sendPong(byte[] payload) {
        if (!isOpen()) {
            throw new IllegalStateException("Socket closed");
        }
        try {
            session.getBasicRemote().sendPong(ByteBuffer.wrap(payload));
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("Failed to send WebSocket pong", e);
        }
        return this;
    }

    private final class WriteResult implements SendHandler {

        private final AtmosphereResource r;
        private final Object message;

        private WriteResult(AtmosphereResource r, Object message) {
            this.r = r;
            this.message = message;
        }

        @Override
        public void onResult(SendResult result) {
            try {
                if (!result.isOK() || result.getException() != null) {
                    logger.trace("WebSocket {} failed to write {}", r, message);
                    if (r != null) {
                        Broadcaster b = r.getBroadcaster();
                        b.getBroadcasterConfig().getBroadcasterCache().addToCache(b.getID(), r.uuid(), new BroadcastMessage(message));
                    }
                }
            } finally {
                // After the message is cached: the next write may fail too, and is cached behind it.
                semaphore.release();
            }
        }
    }
}