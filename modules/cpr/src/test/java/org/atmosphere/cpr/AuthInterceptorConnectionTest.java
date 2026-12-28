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

import org.atmosphere.auth.TokenValidator;
import org.atmosphere.interceptor.AuthInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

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

    private void start(boolean disconnectOnFailure) throws Exception {
        tokens.add("alice");
        var auth = new AuthInterceptor(token -> tokens.contains(token)
                ? new TokenValidator.Valid(token) : new TokenValidator.Invalid("unknown token")) {
            @Override
            public void configure(AtmosphereConfig config) {
                config.framework().addInitParameter(ApplicationConfig.AUTH_DISCONNECT_ON_FAILURE,
                        String.valueOf(disconnectOnFailure));
                super.configure(config);
            }
        };
        server = new TrackingIdTestServer(auth);
    }

    @AfterEach
    void tearDown() {
        server.framework.destroy();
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
