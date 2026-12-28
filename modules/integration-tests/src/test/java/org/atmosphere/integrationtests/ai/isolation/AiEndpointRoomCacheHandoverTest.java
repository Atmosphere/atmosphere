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
package org.atmosphere.integrationtests.ai.isolation;

import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.atmosphere.integrationtests.ai.isolation.cached.CachedRoomsTestEndpoint;
import org.atmosphere.interceptor.AuthInterceptor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * What a room's broadcaster cache keeps for a member that lost its connection
 * is that member's. Alice's id is free once her connection is gone, and the
 * cache goes on keeping the room's frames under it: Bob, taking the id, must
 * not be written them; Alice, coming back under it, must be.
 */
@Tag("core")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AiEndpointRoomCacheHandoverTest {

    private EmbeddedAtmosphereServer server;
    private HttpClient httpClient;

    @BeforeAll
    public void setUp() throws Exception {
        server = new EmbeddedAtmosphereServer()
                .withAnnotationPackage("org.atmosphere.integrationtests.ai.isolation.cached")
                .withInitParam("org.atmosphere.annotation.packages", "org.atmosphere.ai.processor")
                .withInitParam(ApplicationConfig.ATMOSPHERE_INTERCEPTORS, AuthInterceptor.class.getName())
                .withInitParam(ApplicationConfig.AUTH_TOKEN_VALIDATOR, NamedTokenValidator.class.getName());
        server.start();
        httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        // The framework initialises on the first request.
        httpClient.send(HttpRequest.newBuilder(URI.create(server.getBaseUrl() + "/")).GET().build(),
                HttpResponse.BodyHandlers.discarding());
    }

    @AfterAll
    public void tearDown() throws Exception {
        httpClient.shutdownNow();
        server.close();
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void whatTheCacheKeptForALostMemberIsNotWrittenToAnotherIdentityUnderItsId() throws Exception {
        var room = "math-" + UUID.randomUUID();
        var id = missATurn(room);

        var bob = openOnceFree(room, id, "bob");
        // His own turn, after whatever joining the room wrote him.
        bob.send("turn:bobs");
        awaitTrue(() -> bob.text().contains("bobs-7"), "Bob is a member of the room: " + bob.text());

        assertFalse(bob.text().contains("missed-"), "Bob is sent nothing kept for Alice: " + bob.text());
        bob.close();
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void whatTheCacheKeptForALostMemberIsWrittenToItWhenItComesBack() throws Exception {
        var room = "math-" + UUID.randomUUID();
        var id = missATurn(room);

        var alice = openOnceFree(room, id, "alice");

        awaitTrue(() -> alice.text().contains("missed-7"), "Alice gets the turn she missed: " + alice.text());
        alice.close();
    }

    /** Bob holds the id by then: his second connection is his own, in a room where the cache still has hers. */
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void anIdentityThatTookTheIdInAnotherRoomIsNotWrittenWhatTheFirstRoomKept() throws Exception {
        var room = "math-" + UUID.randomUUID();
        var id = missATurn(room);
        var elsewhere = openOnceFree("art-" + UUID.randomUUID(), id, "bob");
        elsewhere.close();
        awaitGone(id);

        var bob = openOnceFree(room, id, "bob");
        bob.send("turn:bobs");
        awaitTrue(() -> bob.text().contains("bobs-7"), "Bob is a member of the room: " + bob.text());

        assertFalse(bob.text().contains("missed-"), "Bob is sent nothing kept for Alice: " + bob.text());
        bob.close();
    }

    /** Alice joins {@code room}, loses her connection, and Carol's turn is answered there. */
    private String missATurn(String room) throws Exception {
        var id = "alice-" + UUID.randomUUID();
        var alice = open(room, id, "alice");
        var carol = open(room, "carol-" + UUID.randomUUID(), "carol");
        awaitTrue(() -> server.getFramework().atmosphereFactory().findResource(id).isPresent(),
                "Alice is connected");
        // The TCP connection goes, with no close frame.
        alice.socket.abort();
        awaitGone(id);
        carol.send("turn:missed");
        awaitTrue(() -> carol.text().contains("missed-7") && carol.text().contains("\"complete\""),
                "Carol's turn is answered: " + carol.text());
        carol.close();
        return id;
    }

    private void awaitGone(String id) throws InterruptedException {
        awaitTrue(() -> server.getFramework().atmosphereFactory().findResource(id).isEmpty(),
                id + " must be gone");
    }

    /** Connect again until the id is free: what the last connection left is released after it is gone. */
    private Member openOnceFree(String room, String id, String user) throws Exception {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            var member = open(room, id, user);
            try {
                member.closed.get(300, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException stillOpen) {
                return member;
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the id must be free for " + user);
            }
        }
    }

    private Member open(String room, String id, String user) throws Exception {
        var member = new Member();
        member.socket = httpClient.newWebSocketBuilder()
                .buildAsync(URI.create(server.getWebSocketUrl() + CachedRoomsTestEndpoint.PATH + room
                        + "?X-Atmosphere-tracking-id=" + id
                        + "&X-Atmosphere-Transport=websocket"
                        + "&X-Atmosphere-Framework=5.0.0"
                        + "&X-Atmosphere-Auth=" + NamedTokenValidator.PREFIX + user), member)
                .get(5, TimeUnit.SECONDS);
        return member;
    }

    /** A connection, and the text it was sent. */
    private static final class Member implements WebSocket.Listener {

        private final StringBuffer text = new StringBuffer();
        private final CompletableFuture<Void> closed = new CompletableFuture<>();
        private volatile WebSocket socket;

        String text() {
            return text.toString();
        }

        void send(String message) throws Exception {
            socket.sendText(message, true).get(5, TimeUnit.SECONDS);
        }

        void close() throws Exception {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            text.append(data);
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closed.complete(null);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closed.complete(null);
        }
    }

    private static void awaitTrue(BooleanSupplier condition, String message) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(message);
            }
            Thread.sleep(20);
        }
    }
}
