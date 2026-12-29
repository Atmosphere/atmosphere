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
package org.atmosphere.admin;

import org.atmosphere.annotation.AnnotationUtil;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterFactory;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HandshakeRoles;
import org.atmosphere.cpr.InternalChannels;
import org.atmosphere.handler.AbstractReflectorAtmosphereHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.LinkedList;

/**
 * Atmosphere handler that streams {@link AdminEvent} instances to connected
 * admin dashboard clients over any transport. Registered at
 * {@code /atmosphere/admin/events}.
 *
 * <p>This handler eats its own dog food — the admin console connects to
 * Atmosphere using atmosphere.js to receive real-time control events.</p>
 *
 * <p>Events are sent on {@link #CHANNEL}, one of the framework's
 * {@linkplain InternalChannels internal channels}: a client gets them by
 * connecting to the path of this handler, and by no other means. The
 * broadcaster named after the path carries none of them.</p>
 *
 * <p><b>Registered by hand, this handler serves every caller.</b> The Spring
 * Boot starters and the Quarkus admin extensions register it with
 * {@link #register}, which asks each caller what their HTTP reads ask for.</p>
 *
 * @since 4.0
 */
public final class AdminEventHandler extends AbstractReflectorAtmosphereHandler {

    private static final Logger logger = LoggerFactory.getLogger(AdminEventHandler.class);

    /**
     * The path to register this handler at. No longer the id of the broadcaster
     * of the events, which is {@link #CHANNEL}.
     */
    public static final String ADMIN_BROADCASTER_ID = "/atmosphere/admin/events";

    /**
     * The id of the broadcaster the events are sent on.
     *
     * @since 4.0.84
     */
    public static final String CHANNEL = InternalChannels.PREFIX + "admin/events";

    /**
     * A handler that serves every caller of the path it is registered at. Use
     * {@link #register} to ask who they are.
     */
    public AdminEventHandler() {
    }

    /**
     * Serve the event stream at {@link #ADMIN_BROADCASTER_ID}, on every
     * transport, to the callers {@code gate} admits.
     *
     * @param framework the framework, whose {@code BroadcasterFactory} exists already
     * @param gate      what decides on each caller
     * @return withdraws the role {@code gate} has WebSocket handshakes ask the
     *         container for; to be closed by whoever removes the handler
     * @since 4.0.84
     */
    public static HandshakeRoles.Registration register(AtmosphereFramework framework, AdminReadGate gate) {
        var interceptors = new LinkedList<AtmosphereInterceptor>();
        // First: some of the others act on the request before the handler sees it.
        interceptors.add(gate.interceptor());
        AnnotationUtil.defaultManagedServiceInterceptors(framework, interceptors);
        framework.addAtmosphereHandler(ADMIN_BROADCASTER_ID, new AdminEventHandler(), interceptors);
        // Listed from the start, not from the first client on.
        framework.getBroadcasterFactory().lookup(CHANNEL, true);
        return framework.getAtmosphereConfig().handshakeRoles().register(gate::handshakeRoles);
    }

    @Override
    public void onRequest(AtmosphereResource resource) throws IOException {
        if (resource.getRequest().getAttribute(FrameworkConfig.WEBSOCKET_MESSAGE) != null) {
            // The stream takes no messages, and the frame's connection is subscribed already.
            return;
        }
        Broadcaster channel = resource.getAtmosphereConfig().getBroadcasterFactory().lookup(CHANNEL, true);
        // Leaves the broadcaster of the path, which anybody may name.
        resource.removeBroadcaster(resource.getBroadcaster());
        resource.setBroadcaster(channel).suspend();
        logger.debug("Admin event client connected: {}", resource.uuid());
    }

    @Override
    public void onStateChange(AtmosphereResourceEvent event) throws IOException {
        if (event.isCancelled() || event.isClosedByClient() || event.isClosedByApplication()) {
            logger.debug("Admin event client disconnected: {}", event.getResource().uuid());
            return;
        }

        var message = event.getMessage();
        if (message != null) {
            event.getResource().write(message.toString());
        }
    }

    /**
     * Broadcast an event to all connected admin dashboard clients.
     *
     * @param factory the broadcaster factory
     * @param json    the JSON-serialized event
     */
    public static void broadcastEvent(BroadcasterFactory factory, String json) {
        if (factory == null) {
            return;
        }
        Broadcaster b = factory.lookup(CHANNEL, false);
        if (b != null && !b.isDestroyed()) {
            b.broadcast(json);
        }
    }
}
