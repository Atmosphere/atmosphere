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
package org.atmosphere.integrationtests.trackingid;

import org.atmosphere.integrationtests.ai.isolation.PromptIsolationTestEndpoint;
import org.atmosphere.integrationtests.trackingid.TrackingIdServer.Frames;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;

import java.net.http.WebSocket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.atmosphere.integrationtests.trackingid.TrackingIdServer.PATH;
import static org.atmosphere.integrationtests.trackingid.TrackingIdServer.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Requests that name the tracking id of Alice's live connection, at handlers
 * that know nothing of identities, over real transports with
 * {@code AuthInterceptor}: hers stays registered, open and subscribed.
 */
@Tag("core")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TrackingIdOwnershipTest {

    private static final String AI = PromptIsolationTestEndpoint.PATH;

    private TrackingIdServer server;

    @BeforeAll
    public void setUp() throws Exception {
        server = new TrackingIdServer(true, "org.atmosphere.integrationtests.ai.isolation", List.of());
    }

    @AfterAll
    public void tearDown() {
        server.close();
    }

    private void assertStillConnected(String id, Frames alice) throws Exception {
        assertEquals("alice", server.holder(id), "Alice's id must still name her connection");
        assertFalse(alice.closed.isDone(), "Alice's connection must stay open");
        var message = "after-" + UUID.randomUUID();
        server.plainBroadcaster().broadcast(message);
        await(() -> alice.text().contains(message), "Alice must still be sent broadcasts, got: " + alice.text());
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void anotherUsersRequestOnTheSameHandlerIsRefused() throws Exception {
        var id = "alice-" + UUID.randomUUID();
        var alice = new Frames();
        var socket = server.open(PATH, id, "alice", alice);
        server.awaitHolder(id, "alice");

        var bob = new Frames();
        server.open(PATH, id, "bob", bob);
        bob.closed.get(10, TimeUnit.SECONDS);
        for (var transport : List.of("sse", "streaming", "long-polling")) {
            assertEquals(403, server.get(PATH, id, transport, "bob").get(10, TimeUnit.SECONDS).statusCode(), transport);
        }
        assertEquals(403, server.post(PATH, id, "bob", "from-bob"));

        assertStillConnected(id, alice);
        assertFalse(alice.text().contains("from-bob"), "Bob's message is not broadcast");
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void anotherUsersConnectionAtAPlainHandlerLeavesAnAiConnectionItsId() throws Exception {
        var id = "alice-" + UUID.randomUUID();
        var alice = new Frames();
        var socket = server.open(AI, id, "alice", alice);
        server.awaitHolder(id, "alice");

        var bob = new Frames();
        server.open(PATH, id, "bob", bob);
        bob.closed.get(10, TimeUnit.SECONDS);
        assertEquals(403, server.get(PATH, id, "sse", "bob").get(10, TimeUnit.SECONDS).statusCode());

        assertEquals("alice", server.holder(id));
        socket.sendText("alice-prompt", true).get(5, TimeUnit.SECONDS);
        await(() -> alice.text().contains("reply-to:alice-prompt"), "Alice must be answered: " + alice.text());
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void aRequestWithoutATokenLeavesTheConnectionSubscribed() throws Exception {
        var id = "alice-" + UUID.randomUUID();
        var alice = new Frames();
        var socket = server.open(PATH, id, "alice", alice);
        server.awaitHolder(id, "alice");

        assertEquals(401, server.get(PATH, id, "long-polling", null).get(10, TimeUnit.SECONDS).statusCode());
        assertStillConnected(id, alice);
        assertEquals(401, server.post(PATH, id, null, "anonymous"));
        assertStillConnected(id, alice);
        var rejected = new Frames();
        server.open(PATH, id, null, rejected);
        rejected.closed.get(10, TimeUnit.SECONDS);
        assertStillConnected(id, alice);
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
    }

    /** No interceptor sees a request no handler maps: a socket opened there needs no token. */
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void aWebSocketNoHandlerMapsLeavesTheConnectionWhenItEnds() throws Exception {
        var id = "alice-" + UUID.randomUUID();
        var alice = new Frames();
        var socket = server.open(PATH, id, "alice", alice);
        server.awaitHolder(id, "alice");

        server.open("/atmosphere/nowhere", id, null, new Frames())
                .sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        Thread.sleep(300);
        assertStillConnected(id, alice);

        // The close of this one is delayed by a second.
        var delayed = server.open("/atmosphere/nowhere", id, null, new Frames(),
                "User-Agent", "Mozilla/5.0 Firefox/140.0", "X-atmo-protocol", "true");
        delayed.sendText("frame", true).get(5, TimeUnit.SECONDS);
        delayed.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        Thread.sleep(1500);
        assertStillConnected(id, alice);
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void aUsersOwnReconnectionReplacesTheConnection() throws Exception {
        var id = "alice-" + UUID.randomUUID();
        var first = new Frames();
        server.open(PATH, id, "alice", first);
        server.awaitHolder(id, "alice");

        var again = new Frames();
        var socket = server.open(PATH, id, "alice", again);
        first.closed.get(10, TimeUnit.SECONDS);

        assertStillConnected(id, again);
        assertEquals(200, server.post(PATH, id, "alice", "from-alice"));
        await(() -> again.text().contains("from-alice"), "got: " + again.text());
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        await(() -> server.holder(id) == null, "her connection ends with her socket");
        assertTrue(server.plainBroadcaster().getAtmosphereResources().stream().noneMatch(r -> id.equals(r.uuid())));
    }

    /** With no authentication the id is all that identifies a client, and nothing is refused. */
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void withoutAuthenticationTheIdIsEnough() throws Exception {
        try (var open = new TrackingIdServer(false, "org.atmosphere.integrationtests.trackingid", List.of())) {
            var id = "client-" + UUID.randomUUID();
            var first = new Frames();
            open.open(PATH, id, null, first);
            open.awaitHolder(id, "nobody");
            var again = new Frames();
            var socket = open.open(PATH, id, null, again);
            first.closed.get(10, TimeUnit.SECONDS);
            assertEquals(200, open.post(PATH, id, null, "posted"));
            await(() -> again.text().contains("posted"), "got: " + again.text());
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
            await(() -> open.holder(id) == null, "the connection ends with its socket");

            for (int i = 0; i < 3; i++) {
                var poll = open.get(PATH, id, "long-polling", null);
                open.awaitHolder(id, "nobody");
                assertEquals(200, open.post(PATH, id, null, "poll-" + i));
                var answer = poll.get(10, TimeUnit.SECONDS);
                assertEquals(200, answer.statusCode());
                assertTrue(answer.body().contains("poll-" + i), answer.body());
                await(() -> open.holder(id) == null, "the poll returned");
            }
        }
    }
}
