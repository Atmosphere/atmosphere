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
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.atmosphere.interceptor.AuthInterceptor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.security.Principal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tracking id belongs to the identity that first connected under it, over
 * real WebSocket and long-polling with the framework's {@link AuthInterceptor}.
 * A client may name any id, and a connection suspended under an id closes the
 * one open under it and carries on what is kept by id, its conversation
 * included. Bob, signed in as himself, must not get a connection under Alice's
 * id: hers stays open and stays hers. Her own reconnection under it is taken,
 * and the id is free once she left.
 */
@Tag("core")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AiEndpointTrackingIdOwnershipTest {

    private EmbeddedAtmosphereServer server;
    private HttpClient httpClient;

    @BeforeAll
    public void setUp() throws Exception {
        server = new EmbeddedAtmosphereServer()
                .withAnnotationPackage("org.atmosphere.integrationtests.ai.isolation")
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
        // Polls are still suspended by design; close() would wait for them.
        httpClient.shutdownNow();
        server.close();
    }

    @BeforeEach
    public void reset() {
        PromptIsolationTestEndpoint.INVOCATIONS.clear();
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    public void webSocketUnderAnotherUsersIdIsRefusedAndLeavesTheirsOpen() throws Exception {
        var aliceId = "alice-" + UUID.randomUUID();
        var alice = new Frames();
        var aliceSocket = open(aliceId, "alice", alice);
        awaitRegistered(aliceId);

        var bob = new Frames();
        var bobSocket = open(aliceId, "bob", bob);
        bob.closed.get(10, TimeUnit.SECONDS);
        // Had it stayed open, a frame on it would run as a prompt under Alice's id.
        bobSocket.sendText("bob-prompt", true).exceptionally(e -> null);

        assertTrue(registeredTo(aliceId, "alice"), "Alice's id must still name her connection");
        assertFalse(alice.closed.isDone(), "Bob's connection must not close Alice's");
        aliceSocket.sendText("alice-prompt", true).get(5, TimeUnit.SECONDS);
        awaitTrue(() -> alice.text().contains("reply-to:alice-prompt"),
                "Alice must still be answered on her socket, got: " + alice.text());
        assertEquals(List.of(aliceId + "|alice-prompt"), PromptIsolationTestEndpoint.INVOCATIONS,
                "only Alice's prompt runs under her id");
        assertFalse(bob.text().contains("reply-to"), "Bob must be sent nothing of Alice's: " + bob.text());
        aliceSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    public void pollUnderAnotherUsersIdIsRefusedAndLeavesTheirsWaiting() throws Exception {
        var aliceId = "alice-" + UUID.randomUUID();
        var alicePoll = poll(aliceId, "alice");
        awaitRegistered(aliceId);

        assertEquals(403, poll(aliceId, "bob").get(10, TimeUnit.SECONDS).statusCode(),
                "Bob's poll under Alice's id must be refused");

        assertTrue(registeredTo(aliceId, "alice"), "Alice's id must still name her poll");
        assertFalse(alicePoll.isDone(), "Bob's poll must not end Alice's");
        assertEquals(200, post(aliceId, "alice", "alice-prompt").get(10, TimeUnit.SECONDS).statusCode());
        awaitTrue(() -> !PromptIsolationTestEndpoint.INVOCATIONS.isEmpty(), "Alice's prompt must run");
        assertEquals(List.of(aliceId + "|alice-prompt"), PromptIsolationTestEndpoint.INVOCATIONS);
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    public void aUsersOwnReconnectionUnderItsIdIsTaken() throws Exception {
        var aliceId = "alice-" + UUID.randomUUID();
        open(aliceId, "alice", new Frames());
        awaitRegistered(aliceId);

        var again = new Frames();
        var socket = open(aliceId, "alice", again);
        socket.sendText("after-reconnect", true).get(5, TimeUnit.SECONDS);

        awaitTrue(() -> again.text().contains("reply-to:after-reconnect"),
                "Alice must be answered on the connection she reopened, got: " + again.text());
        assertEquals(List.of(aliceId + "|after-reconnect"), PromptIsolationTestEndpoint.INVOCATIONS);
        assertFalse(again.closed.isDone(), "her own reconnection must stay open");
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
    }

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    public void anIdIsFreeOnceItsOwnerLeft() throws Exception {
        var id = "left-" + UUID.randomUUID();
        var aliceSocket = open(id, "alice", new Frames());
        awaitRegistered(id);
        aliceSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        awaitTrue(() -> server.getFramework().atmosphereFactory().findResource(id).isEmpty(),
                "Alice's connection must be gone");

        // Nothing of Alice's is kept under the id once she left on purpose.
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Frames bob;
        WebSocket bobSocket;
        do {
            bob = new Frames();
            bobSocket = open(id, "bob", bob);
            Thread.sleep(200);
        } while (bob.closed.isDone() && System.nanoTime() < deadline);
        assertFalse(bob.closed.isDone(), "the id of a user who left is free for another");
        bobSocket.sendText("bob-prompt", true).get(5, TimeUnit.SECONDS);
        var bobFrames = bob;
        awaitTrue(() -> bobFrames.text().contains("reply-to:bob-prompt"), "Bob must be answered: " + bobFrames.text());
        bobSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
    }

    /**
     * The close message a client sends as its page goes names the tracking id
     * of the connection to end, like any request. Bob's, naming Alice's id, must
     * not end her connection; her own does.
     */
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    public void closeMessageOfAnotherUserLeavesTheConnectionOpen() throws Exception {
        var aliceId = "alice-" + UUID.randomUUID();
        var alice = new Frames();
        var aliceSocket = open(aliceId, "alice", alice);
        awaitRegistered(aliceId);

        closeMessage(aliceId, "bob").get(10, TimeUnit.SECONDS);
        Thread.sleep(300);

        assertTrue(registeredTo(aliceId, "alice"), "Bob's close message must not end Alice's connection");
        aliceSocket.sendText("alice-prompt", true).get(5, TimeUnit.SECONDS);
        awaitTrue(() -> alice.text().contains("reply-to:alice-prompt"),
                "Alice must still be answered on her socket, got: " + alice.text());

        closeMessage(aliceId, "alice").get(10, TimeUnit.SECONDS);
        awaitTrue(() -> server.getFramework().atmosphereFactory().findResource(aliceId).isEmpty(),
                "Alice's own close message must end her connection");
    }

    /**
     * Between two polls no connection is suspended under a long-polling
     * client's id. Bob's close message naming Alice's id then must release
     * nothing of hers: the id stays hers, so his poll under it is still
     * refused and her next one is taken.
     */
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    public void closeMessageOfAnotherUserBetweenPollsLeavesTheIdWithItsOwner() throws Exception {
        var aliceId = "alice-" + UUID.randomUUID();
        var alicePoll = poll(aliceId, "alice");
        awaitRegistered(aliceId);
        assertEquals(200, post(aliceId, "alice", "alice-prompt").get(10, TimeUnit.SECONDS).statusCode());
        alicePoll.get(10, TimeUnit.SECONDS);
        awaitTrue(() -> server.getFramework().atmosphereFactory().findResource(aliceId).isEmpty(),
                "Alice is between two polls");

        closeMessage(aliceId, "bob").get(10, TimeUnit.SECONDS);

        assertEquals(403, poll(aliceId, "bob").get(10, TimeUnit.SECONDS).statusCode(),
                "the id is still Alice's after Bob's close message");
        // Taken either way: answered at once with what was kept for her, or left waiting.
        var next = poll(aliceId, "alice");
        try {
            assertEquals(200, next.get(2, TimeUnit.SECONDS).statusCode(), "Alice's next poll is taken under her id");
        } catch (java.util.concurrent.TimeoutException waiting) {
            assertTrue(registeredTo(aliceId, "alice"), "Alice's next poll waits under her id");
        }
    }

    private CompletableFuture<HttpResponse<String>> closeMessage(String trackingId, String user) {
        return httpClient.sendAsync(HttpRequest.newBuilder(uri(trackingId, "close", user, server.getBaseUrl()))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Collects the text a socket is sent and tells when it was closed. */
    private static final class Frames implements WebSocket.Listener {

        private final StringBuffer text = new StringBuffer();
        private final CompletableFuture<Void> closed = new CompletableFuture<>();

        String text() {
            return text.toString();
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

    private WebSocket open(String trackingId, String user, Frames frames) throws Exception {
        return httpClient.newWebSocketBuilder()
                .buildAsync(uri(trackingId, "websocket", user, server.getWebSocketUrl()), frames)
                .get(5, TimeUnit.SECONDS);
    }

    private boolean registeredTo(String trackingId, String user) {
        return server.getFramework().atmosphereFactory().findResource(trackingId)
                .map(r -> r.getRequest().getAttribute(FrameworkConfig.AUTH_PRINCIPAL)
                        instanceof Principal p && user.equals(p.getName()))
                .orElse(false);
    }

    private CompletableFuture<HttpResponse<String>> poll(String trackingId, String user) {
        return httpClient.sendAsync(HttpRequest.newBuilder(uri(trackingId, "long-polling", user,
                server.getBaseUrl())).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> post(String trackingId, String user, String prompt) {
        return httpClient.sendAsync(HttpRequest.newBuilder(uri(trackingId, "long-polling", user,
                        server.getBaseUrl()))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(prompt))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static URI uri(String trackingId, String transport, String user, String base) {
        return URI.create(base + PromptIsolationTestEndpoint.PATH
                + "?X-Atmosphere-tracking-id=" + trackingId
                + "&X-Atmosphere-Transport=" + transport
                + "&X-Atmosphere-Framework=5.0.0"
                + "&X-Atmosphere-Auth=" + NamedTokenValidator.PREFIX + user);
    }

    private void awaitRegistered(String trackingId) throws InterruptedException {
        awaitTrue(() -> server.getFramework().atmosphereFactory().findResource(trackingId).isPresent(),
                trackingId + " must be registered");
    }

    private static void awaitTrue(BooleanSupplier condition, String message) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(message);
            }
            Thread.sleep(20);
        }
    }
}
