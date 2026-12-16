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

import org.atmosphere.container.BlockingIOCometSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.atmosphere.cpr.ApplicationConfig.MAX_INACTIVE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The idle clock {@link org.atmosphere.interceptor.IdleResourceInterceptor}
 * sweeps ({@code MAX_INACTIVE}) measures how long the server has heard nothing
 * from a client. A WebSocket refreshes it with its own frames, so a broadcast
 * written to it must not: a half-open WebSocket in a room that keeps
 * broadcasting would never be evicted. The other transports send their
 * messages and heartbeats on separate requests, so the write stays their
 * refresh.
 */
class BroadcastWriteIdleClockTest {

    /** Long before any write the test makes. */
    private static final long LAST_HEARD = System.currentTimeMillis() - 60_000;

    private AtmosphereFramework framework;
    private Broadcaster broadcaster;

    private static final class Recording implements AtmosphereHandler {

        final List<Object> delivered = new CopyOnWriteArrayList<>();

        @Override
        public void onRequest(AtmosphereResource resource) {
        }

        @Override
        public void onStateChange(AtmosphereResourceEvent event) {
            if (event.getMessage() != null) {
                delivered.add(event.getMessage());
            }
        }

        @Override
        public void destroy() {
        }
    }

    @BeforeEach
    void setUp() {
        framework = new AtmosphereFramework();
        AtmosphereConfig config = framework.getAtmosphereConfig();
        DefaultBroadcasterFactory factory = new DefaultBroadcasterFactory();
        factory.configure(DefaultBroadcaster.class, "NEVER", config);
        config.framework().setBroadcasterFactory(factory);
        broadcaster = factory.get("idle-clock");
    }

    @AfterEach
    void tearDown() {
        framework.destroy();
    }

    private AtmosphereResourceImpl member(AtmosphereResource.TRANSPORT transport, Recording handler) {
        AtmosphereConfig config = framework.getAtmosphereConfig();
        var resource = (AtmosphereResourceImpl) config.resourcesFactory().create(config, broadcaster,
                AtmosphereRequestImpl.newInstance(), AtmosphereResponseImpl.newInstance(),
                mock(BlockingIOCometSupport.class), handler, transport);
        assertEquals(transport, resource.transport());
        resource.getRequest(false).setAttribute(MAX_INACTIVE, LAST_HEARD);
        broadcaster.addAtmosphereResource(resource);
        return resource;
    }

    private static long idleClock(AtmosphereResourceImpl resource) {
        return (Long) resource.getRequest(false).getAttribute(MAX_INACTIVE);
    }

    @Test
    void aBroadcastWrittenToAWebSocketLeavesItsIdleClockAlone() throws Exception {
        var handler = new Recording();
        var webSocket = member(AtmosphereResource.TRANSPORT.WEBSOCKET, handler);

        broadcaster.broadcast("hello").get(5, TimeUnit.SECONDS);

        assertEquals(List.of("hello"), handler.delivered, "the write reached the WebSocket");
        assertEquals(LAST_HEARD, idleClock(webSocket),
                "a write proves nothing about a half-open WebSocket: only its own frames refresh the idle clock");
    }

    @ParameterizedTest
    @EnumSource(value = AtmosphereResource.TRANSPORT.class, names = {"SSE", "LONG_POLLING", "STREAMING"})
    void aBroadcastWrittenToAnHttpConnectionRefreshesItsIdleClock(AtmosphereResource.TRANSPORT transport)
            throws Exception {
        var handler = new Recording();
        var connection = member(transport, handler);
        long before = System.currentTimeMillis();

        broadcaster.broadcast("hello").get(5, TimeUnit.SECONDS);

        assertEquals(List.of("hello"), handler.delivered, "the write reached the " + transport + " connection");
        assertTrue(idleClock(connection) >= before,
                "the write is the only refresh of a " + transport + " connection's idle clock, got "
                        + idleClock(connection) + " for a write after " + before);
    }
}
