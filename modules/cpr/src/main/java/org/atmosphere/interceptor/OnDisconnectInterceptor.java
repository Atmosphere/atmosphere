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
package org.atmosphere.interceptor;

import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.AsynchronousProcessor;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEventImpl;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.util.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.atmosphere.util.Utils.closeMessage;


/**
 * When the browser close the connection, the atmosphere.js will send an unsubscribe message to tell
 * framework the browser is disconnecting.
 * <p>
 * A close message carrying {@link HeaderConfig#X_ATMOSPHERE_CLOSE_REASON} {@code going-away} (atmosphere.js
 * sends it from {@code pagehide}) marks the disconnect event {@link AtmosphereResourceEventImpl#closedGoingAway()}:
 * the page is reloading or navigating, as a WebSocket closed with 1001. Without it, the client left on purpose.
 *
 * @author Jeanfrancois Arcand
 */
public class OnDisconnectInterceptor extends AtmosphereInterceptorAdapter {

    /**
     * The request attribute under which a suspended connection carries its
     * {@link CloseGuard}.
     */
    public static final String CLOSE_GUARD_ATTRIBUTE = OnDisconnectInterceptor.class.getName() + ".closeGuard";

    private final Logger logger = LoggerFactory.getLogger(OnDisconnectInterceptor.class);
    private AtmosphereConfig config;

    @Override
    public void configure(AtmosphereConfig config) {
        this.config = config;
    }

    @Override
    public Action inspect(final AtmosphereResource r) {

        if (Utils.webSocketMessage(r)) return Action.CONTINUE;

        AtmosphereRequest request = ((AtmosphereResourceImpl) r).getRequest(false);
        String uuid = r.uuid();
        if (closeMessage(request)) {
            if (config.resourcesFactory() == null || uuid == null ) {
                logger.debug("Illegal state for uuid {} and AtmosphereResourceFactory {}", r.uuid(), config.resourcesFactory());
                return Action.CANCELLED;
            }

            AtmosphereResource ss = config.resourcesFactory().findResource(uuid).orElseGet(() -> {
                logger.debug("No Suspended Connection found for {}. Using the AtmosphereResource associated with the close message", uuid);
                return r;
            });

            if (ss != r && !sameClient(ss, request)) {
                // Not logged with the id: it is another user's.
                logger.debug("Close message ignored: it names the connection of another authenticated user");
                return Action.CANCELLED;
            }

            logger.debug("AtmosphereResource {} disconnected", uuid);

            // Block websocket closing detection
            var event = (AtmosphereResourceEventImpl) ss.getAtmosphereResourceEvent();
            // A page being hidden or unloaded (a reload, a navigation) may come back, as a
            // WebSocket closed with 1001; without the reason the client left on purpose.
            // Marked before the client's close: a disconnect read on another thread (the
            // container cancelling the aborted connection) reads the reason once it sees
            // that close, as the WebSocket close code is set before it.
            if (goingAway(request)) {
                event.closedGoingAway(true);
            }
            event.isClosedByClient(true);

            if (config.framework().getAsyncSupport() instanceof AsynchronousProcessor asyncProcessor) {
                asyncProcessor.completeLifecycle(ss, false);
            }
            return Action.CANCELLED;
        }
        return Action.CONTINUE;
    }

    /**
     * Decides which close messages may end a connection. A handler that knows
     * its client by more than the container's principal sets one on the
     * connection's request, under {@link #CLOSE_GUARD_ATTRIBUTE}, before it
     * suspends it.
     */
    @FunctionalInterface
    public interface CloseGuard {

        /** Whether {@code closing}, a close message naming the connection's tracking id, may end it. */
        boolean allows(AtmosphereRequest closing);
    }

    /**
     * Whether the close message {@code closing} may end {@code suspended}, the
     * connection registered under the tracking id it names. A client may name
     * any tracking id, so the close message of one authenticated user must not
     * end the connection of another. The connection's {@link CloseGuard}
     * decides when it has one. Otherwise a connection that carries a principal
     * is ended only by a close message that carries the same one, and one
     * whose principal cannot be read is ended by none. A connection nobody
     * authenticated is ended by any close message naming it, as the tracking
     * id is then all that identifies its client.
     */
    private boolean sameClient(AtmosphereResource suspended, AtmosphereRequest closing) {
        AtmosphereRequest owned = suspended instanceof AtmosphereResourceImpl impl
                ? impl.getRequest(false) : suspended.getRequest();
        String owner;
        try {
            if (owned != null && owned.getAttribute(CLOSE_GUARD_ATTRIBUTE) instanceof CloseGuard guard) {
                return guard.allows(closing);
            }
            owner = principalName(owned);
        } catch (RuntimeException e) {
            // Whose connection it is cannot be told: no close message is known to be its client's.
            logger.trace("Could not read whose connection a close message names", e);
            return false;
        }
        if (owner == null) {
            return true;
        }
        try {
            return owner.equals(principalName(closing));
        } catch (RuntimeException e) {
            logger.trace("Could not read the principal of a close message", e);
            return false;
        }
    }

    /**
     * The name of the principal {@code request} was authenticated as, by the
     * framework ({@link FrameworkConfig#AUTH_PRINCIPAL}) or by the container;
     * {@code null} for none.
     */
    private static String principalName(AtmosphereRequest request) {
        if (request == null) {
            return null;
        }
        if (request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL) instanceof java.security.Principal p) {
            return p.getName();
        }
        var principal = request.getUserPrincipal();
        return principal != null ? principal.getName() : null;
    }

    /**
     * Whether the close message says the page that held the connection is going
     * away ({@link HeaderConfig#X_ATMOSPHERE_CLOSE_REASON}). The reason only lets
     * a listener tell a reload from a leave; the resource is released either way.
     */
    private static boolean goingAway(AtmosphereRequest request) {
        return HeaderConfig.CLOSE_REASON_GOING_AWAY.equalsIgnoreCase(
                request.getHeader(HeaderConfig.X_ATMOSPHERE_CLOSE_REASON));
    }

    public String toString() {
        return "Browser disconnection detection";
    }
}

