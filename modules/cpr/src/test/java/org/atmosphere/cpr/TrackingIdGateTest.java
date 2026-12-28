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
import org.atmosphere.websocket.WebSocket;
import org.atmosphere.websocket.WebSocketHandlerAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.atmosphere.cpr.TrackingIdTestServer.ID;
import static org.atmosphere.cpr.TrackingIdTestServer.PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Who may send a request under the uuid of a live connection, and that a
 * refused one reaches no interceptor past the authentication.
 */
class TrackingIdGateTest {

    private static final String USER = "X-Test-User";
    private static final String UNREADABLE = "unreadable";

    /** Uuids seen past the gate. */
    private final List<String> passed = new CopyOnWriteArrayList<>();
    private TrackingIdTestServer server;

    /** Signs a request in as its {@code X-Test-User}, as AuthInterceptor does from a token. */
    private static final class SignIn extends AtmosphereInterceptorAdapter {
        @Override
        public Action inspect(AtmosphereResource r) {
            var user = r.getRequest().getHeader(USER);
            if (user != null && !Utils.webSocketMessage(r)) {
                r.getRequest().setAttribute(FrameworkConfig.AUTH_PRINCIPAL, (Principal) () -> {
                    if (UNREADABLE.equals(user)) {
                        throw new IllegalStateException("recycled");
                    }
                    return user;
                });
            }
            return Action.CONTINUE;
        }

        @Override
        public PRIORITY priority() {
            return InvokationOrder.FIRST_BEFORE_DEFAULT;
        }
    }

    private final class Probe extends AtmosphereInterceptorAdapter {
        @Override
        public Action inspect(AtmosphereResource r) {
            passed.add(r.uuid());
            return Action.CONTINUE;
        }

        @Override
        public PRIORITY priority() {
            return InvokationOrder.BEFORE_DEFAULT;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        // Registered out of order: the chain is sorted by priority.
        server = new TrackingIdTestServer(new Probe(), new SignIn());
    }

    @AfterEach
    void tearDown() {
        server.framework.destroy();
    }

    private static Map<String, String> as(String user) {
        return user == null ? Map.of() : Map.of(USER, user);
    }

    private TrackingIdTestServer.Socket connected(String user) throws Exception {
        var socket = server.open(PATH, as(user));
        assertEquals(ID, socket.resource().uuid());
        passed.clear();
        return socket;
    }

    @Test
    void anHttpRequestUnderAnotherUsersIdIsRefusedBeforeTheChainSeesIt() throws Exception {
        var alice = connected("alice");
        var connection = alice.resource();

        for (var transport : List.of(HeaderConfig.LONG_POLLING_TRANSPORT, HeaderConfig.SSE_TRANSPORT,
                HeaderConfig.STREAMING_TRANSPORT)) {
            assertEquals(403, server.http("GET", transport, as("bob")), transport);
            assertNotEquals(ID, server.last().uuid(), "it is closed under a uuid of its own");
            assertTrue(server.last().isCancelled(), "it is closed");
            assertEquals(403, server.http("POST", transport, as("bob")), transport);
        }
        assertEquals(403, server.http("POST", HeaderConfig.DISCONNECT_TRANSPORT_MESSAGE, as("bob")), "close message");
        assertEquals(403, server.http("POST", HeaderConfig.LONG_POLLING_TRANSPORT, as(null)), "nobody signed in");
        assertEquals(403, server.http("POST", HeaderConfig.LONG_POLLING_TRANSPORT, as(UNREADABLE)));

        assertEquals(List.of(), passed, "no interceptor past the authentication acts on it");
        assertEquals(List.of(), server.handled);
        server.assertHolds(alice, connection);
    }

    @Test
    void aWebSocketUnderAnotherUsersIdIsClosed() throws Exception {
        var alice = connected("alice");
        var connection = alice.resource();

        var bob = server.open(PATH, as("bob"));

        assertTrue(bob.closed);
        assertEquals(List.of(), passed);
        server.assertHolds(alice, connection);
    }

    @Test
    void aWebSocketHandlerIsNotGivenAConnectionUnderAnotherUsersId() throws Exception {
        var opened = new CopyOnWriteArrayList<String>();
        server.framework.addWebSocketHandler("/ws", new WebSocketHandlerAdapter() {
            @Override
            public void onOpen(WebSocket webSocket) {
                opened.add(webSocket.resource().uuid());
            }
        });
        var alice = server.open("/ws", as("alice"));
        var connection = alice.resource();
        assertTrue(connection.isSuspended(), "precondition: the processor suspends it");

        var bob = server.open("/ws", as("bob"));

        assertTrue(bob.closed);
        assertEquals(List.of(ID), opened, "a refused connection is not opened");
        assertSame(connection, server.framework.atmosphereFactory().findResource(ID).orElseThrow());
        assertFalse(alice.closed);
    }

    /** A chain with nothing after the authentication, or nothing at all, ends with the gate. */
    @Test
    void aChainThatEndsWithTheAuthenticationIsGatedToo() throws Exception {
        connected("alice");
        for (var chain : List.of(List.<AtmosphereInterceptor>of(new SignIn()), List.<AtmosphereInterceptor>of())) {
            var request = new AtmosphereRequestImpl.Builder().headers(new java.util.HashMap<>(Map.of(
                    HeaderConfig.X_ATMOSPHERE_TRACKING_ID, ID, USER, "bob"))).build();
            var bob = server.framework.atmosphereFactory().create(server.framework.getAtmosphereConfig(),
                    AtmosphereResponseImpl.newInstance(request), server.framework.getAsyncSupport());
            assertEquals(ID, bob.uuid());

            var action = ((AsynchronousProcessor) server.framework.getAsyncSupport()).invokeInterceptors(chain, bob, 0);

            assertEquals(Action.TYPE.CANCELLED, action.type());
            assertNotEquals(ID, bob.uuid());
        }
    }

    @Test
    void aConnectionWhosePrincipalCannotBeReadIsNobodyElses() throws Exception {
        connected(UNREADABLE);
        assertEquals(403, server.http("POST", HeaderConfig.LONG_POLLING_TRANSPORT, as("bob")));
        assertEquals(403, server.http("POST", HeaderConfig.LONG_POLLING_TRANSPORT, as(UNREADABLE)));
    }

    @Test
    void theSameUserIsAdmitted() throws Exception {
        var first = connected("alice");
        var connection = first.resource();

        assertEquals(200, server.http("POST", HeaderConfig.LONG_POLLING_TRANSPORT, as("alice")));
        assertEquals(List.of("post"), server.handled);
        server.assertHolds(first, connection);

        var again = connected("alice");
        assertFalse(again.closed, "a user's own reconnection is taken");
        server.assertHolds(again, again.resource());
    }

    @Test
    void theIdOfAConnectionNobodySignedInOnIsNotProtected() throws Exception {
        connected(null);
        assertEquals(200, server.http("POST", HeaderConfig.LONG_POLLING_TRANSPORT, as(null)));
        assertEquals(200, server.http("POST", HeaderConfig.LONG_POLLING_TRANSPORT, as("bob")));
        var next = connected(null);
        server.assertHolds(next, next.resource());
    }

    @Test
    void anIdIsFreeOnceItsConnectionEnded() throws Exception {
        var alice = connected("alice");
        // Still registered, but over.
        var connection = alice.resource();
        ((AtmosphereResourceImpl) connection).cancel();
        server.framework.atmosphereFactory().registerUuidForFindCandidate(connection);

        var bob = connected("bob");
        assertFalse(bob.closed);
        assertSame(bob.resource(), server.framework.atmosphereFactory().findResource(ID).orElseThrow());
    }

    @Test
    void aFrameIsNotGatedAgain() throws Exception {
        var alice = connected("alice");
        // A frame's principal is not compared: its socket was admitted.
        var request = ((AtmosphereResourceImpl) alice.resource()).getRequest(false);
        request.setAttribute(FrameworkConfig.AUTH_PRINCIPAL, (Principal) () -> "renamed");
        alice.shiftAttributes();

        server.processor.invokeWebSocketProtocol(alice, "frame");

        assertEquals(List.of("frame"), server.handled);
    }

    @Test
    void aLookupThatFailsRefusesAndOneThatCannotBeMadeAdmits() {
        var r = mock(AtmosphereResourceImpl.class);
        when(r.getRequest(false)).thenReturn(mock(AtmosphereRequest.class));
        when(r.uuid()).thenReturn(ID);
        var config = mock(AtmosphereConfig.class);
        var gate = new TrackingIdGate();

        assertTrue(gate.admit(null, r), "no configuration");
        assertTrue(gate.admit(config, r), "no resource factory");
        verify(r, never()).renewUuid();

        var factory = mock(AtmosphereResourceFactory.class);
        when(config.resourcesFactory()).thenReturn(factory);
        when(factory.findResource(ID)).thenThrow(new IllegalStateException("down"));
        assertFalse(gate.admit(config, r));
        verify(r).renewUuid();
    }

    @Test
    void theGateStandsRightAfterTheLastInterceptorThatRunsFirst() {
        AtmosphereInterceptor first = new SignIn();
        AtmosphereInterceptor later = new Probe();
        AtmosphereInterceptor unordered = mock(AtmosphereInterceptor.class);
        assertEquals(0, TrackingIdGate.position(List.of()));
        assertEquals(0, TrackingIdGate.position(List.of(later, unordered)));
        assertEquals(1, TrackingIdGate.position(List.of(first)));
        assertEquals(2, TrackingIdGate.position(List.of(first, first, later, unordered)));
        assertEquals(2, TrackingIdGate.position(List.of(later, first, unordered)),
                "never before an authentication, whatever the order");
    }
}
