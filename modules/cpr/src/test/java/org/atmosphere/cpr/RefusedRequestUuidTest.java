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

import org.atmosphere.websocket.WebSocketProcessor;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;
import java.util.HashMap;
import org.atmosphere.websocket.WebSocketHandlerAdapter;
import org.atmosphere.websocket.WebSocket;
import org.atmosphere.websocket.DefaultWebSocketProcessor;
import org.atmosphere.auth.TokenValidator;
import org.atmosphere.interceptor.AuthInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.atmosphere.cpr.TrackingIdTestServer.ID;
import static org.atmosphere.cpr.TrackingIdTestServer.PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request that is turned away may name the uuid of another client's
 * connection: it is closed under one of its own.
 */
class RefusedRequestUuidTest {

    private static final Map<String, String> ALICE = Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, "alice");

    private TrackingIdTestServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = new TrackingIdTestServer(new AuthInterceptor(token -> "alice".equals(token)
                ? new TokenValidator.Valid(token) : new TokenValidator.Invalid("unknown token")));
    }

    @AfterEach
    void tearDown() {
        server.framework.destroy();
    }

    @Test
    void aWebSocketWithoutATokenIsClosedUnderAUuidOfItsOwn() throws Exception {
        var alice = server.open(PATH, ALICE);
        var connection = alice.resource();

        var rejected = server.open(PATH, Map.of());

        assertTrue(rejected.closed, "the rejected socket is closed");
        assertNotEquals(ID, server.last().uuid(), "under a uuid that is not the one it named");
        server.assertHolds(alice, connection);
    }

    @Test
    void anHttpRequestWithoutATokenIsClosedUnderAUuidOfItsOwn() throws Exception {
        var alice = server.open(PATH, ALICE);
        var connection = alice.resource();

        for (var method : new String[] {"GET", "POST"}) {
            assertEquals(401, server.http(method, HeaderConfig.LONG_POLLING_TRANSPORT, Map.of()));
            assertNotEquals(ID, server.last().uuid(), method + " ends under a uuid that is not the one it named");
        }
        server.assertHolds(alice, connection);
    }

    @Test
    void aWebSocketNoHandlerMapsGivesUpTheUuidItNamed() throws Exception {
        var alice = server.open(PATH, ALICE);
        var connection = alice.resource();

        var unmapped = server.open("/nowhere", ALICE);

        assertNotEquals(ID, unmapped.resource().uuid(), "the socket may stay open: not under the uuid it named");
        server.processor.close(unmapped, 1000);
        server.assertHolds(alice, connection);
    }

    /** A handshake the framework turns away before any interceptor runs is not opened at a WebSocketHandler. */
    @Test
    void aHandshakeTurnedAwayBeforeItsAuthenticationIsNotOpened() throws Exception {
        var opened = new CopyOnWriteArrayList<String>();
        server.framework.addWebSocketHandler("/ws", new WebSocketHandlerAdapter() {
            @Override
            public void onOpen(WebSocket webSocket) {
                opened.add(webSocket.resource().uuid());
            }
        });
        var alice = server.open("/ws", ALICE);
        var connection = alice.resource();

        var refused = server.open("/ws", Map.of("Connection", "x", "sec-websocket-version", "13"));

        assertTrue(refused.closed);
        assertEquals(List.of(ID), opened);
        assertSame(connection, server.framework.atmosphereFactory().findResource(ID).orElseThrow());
        assertFalse(alice.closed || connection.isCancelled());
    }

    /** No AtmosphereHandler maps its path, so no interceptor applies there: nothing refused the connection. */
    @Test
    void aWebSocketHandlerRegisteredOnTheProcessorAloneIsOpened() throws Exception {
        var opened = new CopyOnWriteArrayList<String>();
        server.processor.registerWebSocketHandler("/alone", new WebSocketProcessor.WebSocketHandlerProxy(
                new WebSocketHandlerAdapter() {
                    @Override
                    public void onOpen(WebSocket webSocket) {
                        opened.add(webSocket.resource().uuid());
                    }
                }));

        var socket = server.open("/alone", Map.of());

        assertEquals(List.of(ID), opened);
        assertFalse(socket.closed);

        // Nothing checked who the next one is: it does not take the first one's uuid.
        var other = server.open("/alone", Map.of());
        assertEquals(2, opened.size());
        assertNotEquals(ID, other.resource().uuid());
        assertSame(socket.resource(), server.framework.atmosphereFactory().findResource(ID).orElseThrow());
        assertFalse(socket.closed);
    }

    @Test
    void theEventOfAResourceNamesItsUuidRenewedOrNot() throws Exception {
        var resource = (AtmosphereResourceImpl) server.open("/nowhere", Map.of("Connection", "Upgrade")).resource();
        assertNotEquals(ID, resource.uuid(), "precondition: renewed");
        assertEquals(resource.uuid(), resource.getAtmosphereResourceEvent().uuid());

        var kept = (AtmosphereResourceImpl) server.open(TrackingIdTestServer.PATH, ALICE).resource();
        assertEquals(ID, kept.getAtmosphereResourceEvent().uuid());
    }

    /** The query string of a WebSocket does not decide whether its request is an upgrade. */
    @Test
    void theQueryStringLeavesTheConnectionHeaderAlone() {
        var request = new AtmosphereRequestImpl.Builder().queryStrings(new HashMap<>(Map.of(
                "Connection", new String[] {"x"}, "upgrade", new String[] {"x"}, "X-Other", new String[] {"y"}))).build();

        var headers = DefaultWebSocketProcessor.configureHeader(request);

        assertEquals("y", headers.get("X-Other"));
        assertFalse(headers.containsKey("Connection") || headers.containsKey("upgrade"), headers.toString());
    }

    @Test
    void aSocketNoWebSocketHandlerMapsIsNotReportedAsTheEndOfTheConnectionItNamed() throws Exception {
        var ended = new CopyOnWriteArrayList<String>();
        server.framework.addWebSocketHandler("/ws", new WebSocketHandlerAdapter());
        var alice = server.open("/ws", ALICE);
        server.framework.atmosphereResourceListener(new AtmosphereResourceListener() {
            @Override
            public void onSuspended(String uuid) {
            }

            @Override
            public void onDisconnect(String uuid) {
                ended.add(uuid);
            }
        });

        assertThrows(AtmosphereMappingException.class, () -> server.open("/nowhere", Map.of()));

        assertEquals(1, ended.size());
        assertNotEquals(ID, ended.get(0));
        assertFalse(alice.closed);
    }

    @Test
    void aResourceSubscribedButNotSuspendedLeavesItsBroadcasterWithTheUuidItGivesUp() {
        var config = server.framework.getAtmosphereConfig();
        var broadcaster = config.getBroadcasterFactory().lookup("/renewed", true);
        var refused = (AtmosphereResourceImpl) config.resourcesFactory()
                .create(config, "named-by-client", AtmosphereRequestImpl.newInstance());
        broadcaster.addAtmosphereResource(refused);
        assertEquals(1, broadcaster.getAtmosphereResources().size());

        refused.renewUuid();

        assertEquals(0, broadcaster.getAtmosphereResources().size());
        assertTrue(broadcaster.getAtmosphereResources().isEmpty());
    }

    @Test
    void anAcceptedConnectionKeepsTheUuidItNamed() throws Exception {
        assertEquals(ID, server.open(PATH, ALICE).resource().uuid());
    }
}
