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
package org.atmosphere.cpr;

import org.atmosphere.interceptor.InvokationOrder;
import org.atmosphere.util.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps a request from acting under the tracking id of another authenticated
 * user's connection. The uuid of a resource is the id its client names, and
 * what follows in the chain (interceptors, handlers, the resource factory)
 * takes the uuid for the client: a connection suspended under it replaces the
 * registered one, a room frame acts as its member.
 * <p>
 * Whoever a request was authenticated as is recorded on its resource as it
 * passes the gate, and a request that names the uuid of a live connection
 * recorded for somebody is refused unless it was authenticated as the same. A
 * connection nobody was authenticated on is not protected: its id is then all
 * that identifies its client. Nothing is protected between two long-polls
 * either, as no connection is live.
 */
final class TrackingIdGate {

    private static final Logger logger = LoggerFactory.getLogger(TrackingIdGate.class);

    private static final long WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);

    /** Recorded for a request whose principal could not be read: the same as nobody else's. */
    private static final Object UNREADABLE = new Object();

    private final AtomicLong warnedAt = new AtomicLong();

    /**
     * Where in the chain the gate stands: right after the last interceptor that
     * runs {@link InvokationOrder#FIRST_BEFORE_DEFAULT}, as the one that
     * authenticates does, and before any that acts on the uuid.
     *
     * @return the index of the interceptor the gate precedes, the size of the chain when it is last
     */
    static int position(List<AtmosphereInterceptor> chain) {
        int position = 0;
        int i = 0;
        for (var interceptor : chain) {
            i++;
            if (interceptor instanceof InvokationOrder order
                    && order.priority() == InvokationOrder.FIRST_BEFORE_DEFAULT) {
                position = i;
            }
        }
        return position;
    }

    /**
     * Admit {@code r}, or refuse it: it is then answered {@code 403} (a WebSocket
     * is only closed), and closed under a uuid of its own.
     *
     * @return true when the dispatch goes on
     */
    boolean admit(AtmosphereConfig config, AtmosphereResourceImpl r) {
        var request = r.getRequest(false);
        // A frame belongs to its socket, which was admitted, and so was a suspended resource.
        if (request == null || r.isSuspended() || Utils.webSocketMessage(r)) {
            return true;
        }
        var identity = identityOf(request);
        r.trackingIdOwner(identity);

        if (mayUse(config, r, identity)) {
            return true;
        }
        refuse(r);
        return false;
    }

    private static boolean mayUse(AtmosphereConfig config, AtmosphereResourceImpl r, Object identity) {
        var factory = config != null ? config.resourcesFactory() : null;
        if (factory == null) {
            return true;
        }
        AtmosphereResource live;
        try {
            live = factory.findResource(r.uuid()).orElse(null);
        } catch (RuntimeException e) {
            logger.debug("Could not look up the connection a request names", e);
            return false;
        }
        if (live == r || !(live instanceof AtmosphereResourceImpl held) || held.isCancelled()) {
            return true;
        }
        var owner = held.trackingIdOwner();
        return owner == null || owner != UNREADABLE && owner.equals(identity);
    }

    private static Object identityOf(AtmosphereRequest request) {
        try {
            return Utils.principalName(request);
        } catch (RuntimeException e) {
            logger.trace("Could not read the principal of a request", e);
            return UNREADABLE;
        }
    }

    private void refuse(AtmosphereResourceImpl r) {
        // Not logged with the id or the identities: they are another user's.
        var now = System.nanoTime();
        var last = warnedAt.get();
        if ((last == 0 || now - last > WARN_INTERVAL_NANOS) && warnedAt.compareAndSet(last, now == 0 ? 1 : now)) {
            logger.warn("Refusing a request that names the tracking id of another user's connection"
                    + " (further refusals are logged at DEBUG for 10s)");
        } else {
            logger.debug("Refusing a request that names the tracking id of another user's connection");
        }
        // First: its close must not be taken for the end of the connection it names.
        r.renewUuid();
        try {
            if (r.transport() != AtmosphereResource.TRANSPORT.WEBSOCKET) {
                r.getResponse(false).setStatus(403);
                r.getResponse(false).setHeader(HeaderConfig.X_ATMOSPHERE_ERROR, "Forbidden");
            }
            r.close();
        } catch (IOException | RuntimeException e) {
            logger.debug("Could not close a refused request", e);
        }
    }
}
