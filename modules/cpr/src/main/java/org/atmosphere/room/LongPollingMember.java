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
package org.atmosphere.room;

import org.atmosphere.client.TrackMessageSizeInterceptor;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereInterceptorWriter;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceEventListenerAdapter;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.cpr.RawMessage;
import org.atmosphere.interceptor.TrackMessageSizeB64Interceptor;
import org.atmosphere.util.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * What a room holds for a long-polling client. Each message ends the poll that
 * receives it, so no poll can be the member: this resource is, from the
 * client's join until it leaves, and it keeps what the room sends until a poll
 * of the client can take it. It has the client's uuid but is not registered
 * under it: the resource factory finds the client's waiting poll.
 */
final class LongPollingMember extends AtmosphereResourceImpl {

    private static final Logger logger = LoggerFactory.getLogger(LongPollingMember.class);

    /** The most characters, or bytes, kept for one client. */
    static final int MAX_KEPT = 4 * 1024 * 1024;

    private final String owner;
    private final int maxMessages;
    private final Consumer<LongPollingMember> whenLost;
    private final ReentrantLock lock = new ReentrantLock();
    // Guarded by lock.
    private final Deque<Object> messages = new ArrayDeque<>();
    private long kept;
    private AtmosphereResource poll;
    private long lastPoll = System.nanoTime();
    private long lastJoin = System.nanoTime();

    /**
     * @param joining     the request the client joins with
     * @param maxMessages the messages kept while no poll waits; past them the oldest is dropped
     * @param whenLost    told when the client's waiting poll is disconnected, or the member closed
     */
    LongPollingMember(AtmosphereConfig config, AtmosphereResource joining, int maxMessages,
                      Consumer<LongPollingMember> whenLost) {
        var request = ((AtmosphereResourceImpl) joining).getRequest(false);
        this.owner = Utils.principalName(request);
        this.maxMessages = maxMessages;
        this.whenLost = whenLost;
        var response = AtmosphereResponseImpl.newInstance();
        response.setHeader(HeaderConfig.X_ATMOSPHERE_TRACKING_ID, joining.uuid());
        initialize(config, null, snapshot(request), response, config.framework().getAsyncSupport(), new Keeper());
    }

    /** What a presence listener may read of the member; the joining request itself is recycled. */
    private static AtmosphereRequest snapshot(AtmosphereRequest request) {
        var copy = new AtmosphereRequestImpl.Builder()
                .method(request.getMethod())
                .headers(request.headersMap())
                .queryStrings(request.getParameterMap())
                .queryString(request.getQueryString())
                .requestURI(request.getRequestURI())
                .requestURL(request.getRequestURL().toString())
                .contextPath(request.getContextPath())
                .servletPath(request.getServletPath())
                .pathInfo(request.getPathInfo())
                .remoteAddr(request.getRemoteAddr())
                .remoteHost(request.getRemoteHost())
                .remotePort(request.getRemotePort())
                .principal(request.getUserPrincipal())
                .build();
        var principal = request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL);
        if (principal != null) {
            copy.setAttribute(FrameworkConfig.AUTH_PRINCIPAL, principal);
        }
        return copy;
    }

    @Override
    public boolean isSuspended() {
        return !isCancelled();
    }

    /** A message ends the poll that gets it, not the member. */
    @Override
    protected boolean endsWithMessage() {
        return false;
    }

    /** One of its rooms' broadcasters: it is in no other. */
    @Override
    public Broadcaster getBroadcaster() {
        var rooms = broadcasters();
        return rooms.isEmpty() ? super.getBroadcaster() : rooms.getFirst();
    }

    /** Closed by the application: the client can join again. */
    @Override
    public void cancel() throws IOException {
        try {
            super.cancel();
        } finally {
            whenLost.accept(this);
        }
    }

    @Override
    public TRANSPORT transport() {
        return TRANSPORT.LONG_POLLING;
    }

    /** Whether {@code request} comes from who joined; a client that did not authenticate is known by its uuid alone. */
    boolean belongsTo(AtmosphereRequest request) {
        return owner == null || Objects.equals(owner, Utils.principalName(request));
    }

    /** Sends the client {@code message}, now or with its next poll. */
    void send(Object message) {
        var sent = message instanceof byte[] ? message : message.toString();
        lock.lock();
        try {
            messages.addLast(sent);
            kept += size(sent);
            trim();
        } finally {
            lock.unlock();
        }
        flush();
    }

    /** {@code suspended} is the client's waiting poll from now on. */
    void take(AtmosphereResource suspended) {
        lock.lock();
        try {
            if (poll == suspended) {
                return;
            }
            poll = suspended;
            whenDelivered((AtmosphereResourceImpl) suspended, this::flush);
            suspended.addEventListener(new AtmosphereResourceEventListenerAdapter() {
                @Override
                public void onResume(AtmosphereResourceEvent event) {
                    ended(suspended);
                }

                @Override
                public void onDisconnect(AtmosphereResourceEvent event) {
                    lost(suspended);
                }

                @Override
                public void onClose(AtmosphereResourceEvent event) {
                    lost(suspended);
                }
            });
        } finally {
            lock.unlock();
        }
        flush();
    }

    /**
     * The client sent another poll. The one that waits may be a dead connection, which
     * is closed when the new one is suspended: that is not the client leaving.
     */
    void pollsAgain() {
        lock.lock();
        try {
            poll = null;
            lastPoll = System.nanoTime();
        } finally {
            lock.unlock();
        }
    }

    private void lost(AtmosphereResource disconnected) {
        if (ended(disconnected) && !idle(disconnected)) {
            whenLost.accept(this);
        }
    }

    /** Whether the server ended the poll because nothing was sent for long: its client polls again. */
    private static boolean idle(AtmosphereResource poll) {
        return ((AtmosphereResourceImpl) poll).getRequest(false).getAttribute(ApplicationConfig.MAX_INACTIVE)
                instanceof Long since && since == -1L;
    }

    private boolean ended(AtmosphereResource finished) {
        lock.lock();
        try {
            if (poll != finished) {
                return false;
            }
            poll = null;
            lastPoll = System.nanoTime();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** The client is about to join a room: it is in none until then. */
    void joins() {
        lock.lock();
        try {
            lastJoin = System.nanoTime();
        } finally {
            lock.unlock();
        }
    }

    /** Whether the member can be dropped: no poll of it for {@code nanos}, or in no room and nothing left to give it. */
    boolean expired(long nanos) {
        lock.lock();
        try {
            var now = System.nanoTime();
            return poll == null && now - lastPoll > nanos
                    || now - lastJoin > nanos && messages.isEmpty() && broadcasters().isEmpty();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Answers the waiting poll with what is kept, unless a broadcaster of the
     * poll is writing to it: then again once that is done, if the poll still
     * waits, or with the next poll. {@link #lock} is not held meanwhile: ending
     * the poll tells this member.
     */
    private void flush() {
        AtmosphereResource waiting;
        lock.lock();
        try {
            if (poll == null || messages.isEmpty()) {
                return;
            }
            waiting = poll;
        } finally {
            lock.unlock();
        }
        if (waiting.isSuspended() && take((AtmosphereResourceImpl) waiting)) {
            answer(waiting);
        }
    }

    private void answer(AtmosphereResource waiting) {
        List<Object> batch;
        lock.lock();
        try {
            // Nobody else answers it now. Gone since: the next poll takes what is kept.
            var gone = !ended(waiting) || !waiting.isSuspended();
            batch = gone ? List.of() : taken(tracksMessageSize(waiting) ? messages.size() : Math.min(1, messages.size()));
        } finally {
            lock.unlock();
        }
        try {
            var response = waiting.getResponse();
            for (var message : batch) {
                // As bytes, like a broadcast: a String is escaped for HTML when the answer has no content type.
                response.write(message instanceof byte[] bytes ? bytes
                        : message.toString().getBytes(response.getCharacterEncoding()));
            }
            response.flushBuffer();
        } catch (IOException | RuntimeException e) {
            logger.debug("Could not answer a poll of {}", uuid(), e);
            // Kept for its next poll, before what came since.
            lock.lock();
            try {
                for (var message : batch.reversed()) {
                    messages.addFirst(message);
                    kept += size(message);
                }
                trim();
            } finally {
                lock.unlock();
            }
        }
        resumeTaken((AtmosphereResourceImpl) waiting);
    }

    /**
     * Whether the client can tell several messages in one answer apart: it asks for
     * their length, and an interceptor writes it. One that
     * cannot gets them one per poll.
     */
    private static boolean tracksMessageSize(AtmosphereResource poll) {
        return Boolean.parseBoolean(((AtmosphereResourceImpl) poll).getRequest(false)
                .getHeader(HeaderConfig.X_ATMOSPHERE_TRACKMESSAGESIZE))
                && poll.getResponse().getAsyncIOWriter() instanceof AtmosphereInterceptorWriter writer
                && writer.filters().stream().map(filter -> filter.getClass().getEnclosingClass())
                .anyMatch(by -> by == TrackMessageSizeInterceptor.class || by == TrackMessageSizeB64Interceptor.class);
    }

    /** The {@code count} oldest messages, no longer kept. With {@link #lock} held. */
    private List<Object> taken(int count) {
        var batch = new ArrayList<>(count);
        for (var i = 0; i < count; i++) {
            var message = messages.removeFirst();
            kept -= size(message);
            batch.add(message);
        }
        return batch;
    }

    /** Drops the oldest messages past the bounds, never the last one. With {@link #lock} held. */
    private void trim() {
        while (messages.size() > maxMessages || kept > MAX_KEPT && messages.size() > 1) {
            kept -= size(messages.removeFirst());
            logger.debug("Dropped the oldest message kept for long-polling client {}", uuid());
        }
    }

    private static int size(Object message) {
        return message instanceof byte[] bytes ? bytes.length : ((String) message).length();
    }

    /** What the rooms' broadcasters deliver to the member. */
    private final class Keeper implements AtmosphereHandler {

        @Override
        public void onRequest(AtmosphereResource resource) {
        }

        @Override
        public void onStateChange(AtmosphereResourceEvent event) {
            // A broadcaster's cache delivers what it kept as one list.
            if (event.getMessage() instanceof List<?> cached) {
                List.copyOf(cached).forEach(this::keep);
            } else {
                keep(event.getMessage());
            }
        }

        private void keep(Object delivered) {
            var message = delivered instanceof RawMessage raw ? raw.message() : delivered;
            if (message != null) {
                send(message);
            }
        }

        @Override
        public void destroy() {
        }
    }
}
