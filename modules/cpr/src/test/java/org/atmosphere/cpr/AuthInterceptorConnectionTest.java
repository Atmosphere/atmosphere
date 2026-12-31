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

import org.atmosphere.interceptor.AtmosphereResourceLifecycleInterceptor;
import org.atmosphere.handler.AbstractReflectorAtmosphereHandler;
import org.atmosphere.interceptor.BroadcastOnPostAtmosphereInterceptor;
import org.atmosphere.websocket.WebSocketHandlerAdapter;
import org.atmosphere.websocket.WebSocket;
import org.atmosphere.auth.TokenValidator;
import org.atmosphere.interceptor.AuthInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.atmosphere.cpr.TrackingIdTestServer.ID;
import static org.atmosphere.cpr.TrackingIdTestServer.PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AuthInterceptor} on real connections: what a request it rejects, and a
 * frame of a socket it did not authenticate, can reach.
 */
class AuthInterceptorConnectionTest {

    private static final Map<String, String> ALICE = Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, "alice");

    private final Set<String> tokens = ConcurrentHashMap.newKeySet();
    private TrackingIdTestServer server;

    private void start(boolean disconnectOnFailure, AtmosphereInterceptor... others) throws Exception {
        tokens.add("alice");
        var auth = new AuthInterceptor(token -> {
            if (token.equals("malformed")) {
                throw new IllegalArgumentException("not a token");
            }
            return tokens.contains(token) ? new TokenValidator.Valid(token) : new TokenValidator.Invalid("unknown token");
        }) {
            @Override
            public void configure(AtmosphereConfig config) {
                config.framework().addInitParameter(ApplicationConfig.AUTH_DISCONNECT_ON_FAILURE,
                        String.valueOf(disconnectOnFailure));
                super.configure(config);
            }
        };
        var interceptors = new java.util.ArrayList<AtmosphereInterceptor>(List.of(auth));
        interceptors.addAll(List.of(others));
        server = new TrackingIdTestServer(interceptors.toArray(AtmosphereInterceptor[]::new));
    }

    @AfterEach
    void tearDown() {
        server.framework.destroy();
    }

    @Test
    void withoutAValidatorNobodyConnects() throws Exception {
        server = new TrackingIdTestServer(new AuthInterceptor());
        for (var transport : List.of(HeaderConfig.LONG_POLLING_TRANSPORT, HeaderConfig.SSE_TRANSPORT)) {
            assertEquals(401, server.http("GET", transport, ALICE));
        }
        assertTrue(server.open(PATH, ALICE).closed);
        assertEquals(List.of(), server.handled);
    }

    @Test
    void aRejectedHttpRequestThatIsNotDisconnectedIsNotSuspended() throws Exception {
        start(false);
        var alice = server.open(PATH, ALICE);
        var connection = alice.resource();

        for (var transport : List.of(HeaderConfig.LONG_POLLING_TRANSPORT, HeaderConfig.SSE_TRANSPORT)) {
            assertEquals(401, server.http("GET", transport, Map.of()));
            assertFalse(server.last().isSuspended(), transport + " must not wait for a broadcast");
        }

        assertEquals(1, server.framework.getBroadcasterFactory().findBroadcaster(PATH).orElseThrow()
                .getAtmosphereResources().size(), "only Alice is subscribed");
        server.assertHolds(alice, connection);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTokenItsValidatorThrowsOnReachesNothing(boolean disconnectOnFailure) throws Exception {
        start(disconnectOnFailure);
        var malformed = Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, "malformed");

        for (var transport : List.of(HeaderConfig.LONG_POLLING_TRANSPORT, HeaderConfig.SSE_TRANSPORT)) {
            assertEquals(401, server.http("GET", transport, malformed));
        }
        var socket = server.open(PATH, malformed);
        assertEquals(disconnectOnFailure, socket.closed);

        assertEquals(List.of(), server.handled);
        assertEquals(0, server.framework.getBroadcasterFactory().findBroadcaster(PATH)
                .map(b -> b.getAtmosphereResources().size()).orElse(0), "nobody is subscribed");
    }

    @Test
    void aRejectedWebSocketThatIsNotDisconnectedIsSentNoBroadcastAndReachesNoHandler() throws Exception {
        start(false);
        var alice = server.open(PATH, ALICE);
        var connection = alice.resource();

        var rejected = server.open(PATH, Map.of());
        assertFalse(rejected.closed, "precondition: the socket stays open");
        assertNotEquals(ID, rejected.resource().uuid(), "under a uuid that is not the one it named");
        server.processor.invokeWebSocketProtocol(rejected, "from-the-rejected-socket");

        assertEquals(List.of(), server.handled, "its frames are not those of Alice's authenticated socket");
        server.assertHolds(alice, connection);
        assertFalse(rejected.written.toString().contains("after"), "it is subscribed to nothing");
    }

    @Test
    void aRejectedWebSocketThatIsNotDisconnectedIsNotOpenedAtItsWebSocketHandler() throws Exception {
        start(false);
        var opened = new java.util.concurrent.CopyOnWriteArrayList<WebSocket>();
        server.framework.addWebSocketHandler("/ws", new WebSocketHandlerAdapter() {
            @Override
            public void onOpen(WebSocket webSocket) {
                opened.add(webSocket);
            }
        });
        var alice = server.open("/ws", ALICE);

        server.open("/ws", Map.of());

        assertEquals(List.of(alice), opened);
    }

    /** The broadcasts are asynchronous, in order: the authenticated one shows the others would have come first. */
    @Test
    void whatARejectedRequestCarriesIsNotBroadcast() throws Exception {
        start(false, new BroadcastOnPostAtmosphereInterceptor());
        // Leaves the body to the interceptor.
        server.framework.addAtmosphereHandler("/posted", new AbstractReflectorAtmosphereHandler.Default(),
                List.of(new AtmosphereResourceLifecycleInterceptor()));
        var alice = server.open("/posted", ALICE);

        assertEquals(401, server.http("/posted", "POST", HeaderConfig.LONG_POLLING_TRANSPORT, Map.of(), "from-nobody"));
        var rejected = server.open("/posted", Map.of());
        server.processor.invokeWebSocketProtocol(rejected, "from-the-rejected-socket");
        server.http("/posted", "POST", HeaderConfig.LONG_POLLING_TRANSPORT, ALICE, "from-alice");

        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!alice.written.toString().contains("from-alice") && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals("from-alice", alice.written.toString().strip());
    }

    /** A request that never suspends has no end to be told of: nothing is kept under the uuid it names. */
    @Test
    void anAuthenticatedRequestThatIsOverIsNotCounted() throws Exception {
        start(true);
        var auth = server.framework.interceptors().stream().filter(AuthInterceptor.class::isInstance)
                .map(AuthInterceptor.class::cast).findFirst().orElseThrow();
        for (int i = 0; i < 5; i++) {
            server.http("POST", HeaderConfig.LONG_POLLING_TRANSPORT, Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, "alice",
                    HeaderConfig.X_ATMOSPHERE_TRACKING_ID, "request-" + i));
        }
        assertEquals(0, auth.authenticatedCount());

        server.open(PATH, ALICE);
        server.http("POST", HeaderConfig.LONG_POLLING_TRANSPORT, ALICE);
        assertEquals(1, auth.authenticatedCount(), "a connection is, and a request beside it changes nothing");
    }

    /** An interceptor with grounds of its own refuses a request whose token was accepted. */
    @Test
    void aRequestTurnedAwayAfterItsTokenWasAcceptedLeavesNothingAndNoOtherConnectionAlone() throws Exception {
        start(true, new AtmosphereInterceptorAdapter() {
            @Override
            public Action inspect(AtmosphereResource r) {
                return r.getRequest().getHeader("X-Refused") == null ? Action.CONTINUE
                        : AuthInterceptor.turnAway(this, r, 403, "Forbidden");
            }

            @Override
            public PRIORITY priority() {
                return org.atmosphere.interceptor.InvokationOrder.FIRST_BEFORE_DEFAULT;
            }
        });
        var auth = server.framework.interceptors().stream().filter(AuthInterceptor.class::isInstance)
                .map(AuthInterceptor.class::cast).findFirst().orElseThrow();
        for (var transport : List.of(HeaderConfig.LONG_POLLING_TRANSPORT, HeaderConfig.SSE_TRANSPORT)) {
            assertEquals(403, server.http("GET", transport, Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, "alice",
                    "X-Refused", "true", HeaderConfig.X_ATMOSPHERE_TRACKING_ID, "refused-" + transport)));
            assertFalse(server.last().isSuspended(), transport);
        }
        assertEquals(0, auth.authenticatedCount());

        var alice = server.open(PATH, ALICE);
        var connection = alice.resource();
        assertEquals(403, server.http("GET", HeaderConfig.SSE_TRANSPORT,
                Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, "alice", "X-Refused", "true")));
        var refused = server.open(PATH, Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, "alice", "X-Refused", "true"));
        assertTrue(refused.closed);
        assertEquals(1, auth.authenticatedCount(), "the connection both named");
        server.assertHolds(alice, connection);
    }

    /** Every poll ends by being resumed, which drops its listeners: the client may come back under another uuid. */
    @Test
    void anAuthenticatedPollThatWasResumedIsNotCounted() throws Exception {
        start(true);
        var auth = server.framework.interceptors().stream().filter(AuthInterceptor.class::isInstance)
                .map(AuthInterceptor.class::cast).findFirst().orElseThrow();
        for (int i = 0; i < 5; i++) {
            server.http("GET", HeaderConfig.LONG_POLLING_TRANSPORT, Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, "alice",
                    HeaderConfig.X_ATMOSPHERE_TRACKING_ID, "poll-" + i % 3));
            assertEquals(1, auth.authenticatedCount(), "while it waits");
            server.last().resume();
            assertEquals(0, auth.authenticatedCount(), "once it was answered");
        }
    }

    @Test
    void aFrameIsAuthenticatedByItsOwnSocketsHandshake() throws Exception {
        start(true);
        var alice = server.open(PATH, ALICE);
        // The handshake maps no handler, so no interceptor saw it; its frames may name a path.
        var unseen = server.open("/nowhere", Map.of());
        // As a connection that named Alice's uuid and kept it.
        ((AtmosphereResourceImpl) unseen.resource()).getRequest(false)
                .setAttribute(ApplicationConfig.SUSPENDED_ATMOSPHERE_RESOURCE_UUID, ID);
        unseen.shiftAttributes();

        server.processor.invokeWebSocketProtocol(unseen, "@@" + PATH + "@@unauthenticated");
        assertEquals(List.of(), server.handled, "Alice's uuid authenticates no other socket");

        // Alice's token expires: her socket was authenticated by its handshake.
        tokens.clear();
        server.processor.invokeWebSocketProtocol(alice, "hello");
        assertEquals(List.of("hello"), server.handled);
    }

    @Test
    void aFrameOutlivesTheEndOfAnotherConnectionUnderItsUuid() throws Exception {
        start(true);
        var first = server.open(PATH, ALICE);
        // The same client again: its connection replaces the first, whose end is reported.
        var second = server.open(PATH, ALICE);
        assertTrue(first.resource() == null || first.resource().isCancelled(), "precondition: replaced");

        tokens.clear();
        server.processor.invokeWebSocketProtocol(second, "still-here");

        assertEquals(List.of("still-here"), server.handled, "the second socket stays authenticated");
        server.framework.getBroadcasterFactory().findBroadcaster(PATH).orElseThrow()
                .broadcast("after").get(5, TimeUnit.SECONDS);
    }
}
