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
package org.atmosphere.integrationtests.mcp;

import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.atmosphere.integrationtests.ai.isolation.NamedTokenValidator;
import org.atmosphere.mcp.runtime.McpHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MCP connections that name the same {@code X-Atmosphere-tracking-id}, over a
 * live server. The id is the client's to choose, so it must not carry one
 * principal's connection to another when the MCP endpoint itself validates the
 * bearer token, and a WebSocket's own end must end its own session.
 */
@Tag("core")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class McpTrackingIdIntegrationTest {

    private EmbeddedAtmosphereServer server;
    private HttpClient httpClient;

    private void start(boolean authorized) throws Exception {
        server = new EmbeddedAtmosphereServer()
                .withAnnotationPackage("org.atmosphere.integrationtests.mcp")
                .withInitParam("org.atmosphere.annotation.packages", "org.atmosphere.agent.processor");
        if (authorized) {
            server.withInitParam("org.atmosphere.mcp.auth.resource", "https://api.example.com/mcp")
                    .withInitParam("org.atmosphere.mcp.auth.authorizationServers", "https://auth.example.com")
                    .withInitParam("org.atmosphere.auth.tokenValidator", NamedTokenValidator.class.getName());
        }
        server.withInitOnStart().start();
        httpClient = HttpClient.newHttpClient();
    }

    @AfterEach
    public void tearDown() throws Exception {
        // Event streams are still open by design; close() would wait for them.
        httpClient.shutdownNow();
        server.close();
    }

    @Test
    public void aSocketUnderAnotherPrincipalsIdIsRefusedAndLeavesTheirsOpen() throws Exception {
        start(true);
        var id = UUID.randomUUID().toString();
        var alice = new Frames();
        var aliceSocket = open(id, "alice", alice);
        initialize(aliceSocket, alice);
        var hers = server.getFramework().atmosphereFactory().findResource(id).orElseThrow();

        var bob = new Frames();
        open(id, "bob", bob);

        awaitTrue(bob.closed::isDone, "bob's socket under alice's tracking id must be closed");
        assertFalse(alice.closed.isDone(), "bob's connection must not close alice's");
        assertSame(hers, server.getFramework().atmosphereFactory().findResource(id).orElse(null),
                "the end of bob's connection must leave alice's registered under her id");
        assertFalse(hers.broadcasters().isEmpty(), "and subscribed");
        echo(aliceSocket, 2, "still-here");
        alice.awaitAnswer(2);
        assertEquals(1, handler().sessions().size(), "only alice has a session");
    }

    @Test
    public void anEventStreamUnderAnotherPrincipalsIdIsRefused() throws Exception {
        start(true);
        var id = UUID.randomUUID().toString();
        var alice = new Frames();
        var aliceSocket = open(id, "alice", alice);
        initialize(aliceSocket, alice);

        var refused = stream(id, "bob").get(10, TimeUnit.SECONDS);

        assertEquals(403, refused.statusCode());
        assertFalse(alice.closed.isDone(), "bob's stream must not close alice's socket");
        echo(aliceSocket, 2, "still-here");
        alice.awaitAnswer(2);
    }

    @Test
    public void aPrincipalsOwnReconnectionUnderItsIdIsTaken() throws Exception {
        start(true);
        var id = UUID.randomUUID().toString();
        var first = new Frames();
        initialize(open(id, "alice", first), first);

        var again = new Frames();
        var socket = open(id, "alice", again);
        initialize(socket, again);
        echo(socket, 2, "back");

        again.awaitAnswer(2);
        assertFalse(again.closed.isDone(), "her reconnection must stay open");
    }

    /** With nobody authenticated the id is all there is: the newest socket under it wins. */
    @Test
    public void anAnonymousReconnectionUnderOneIdIsAnsweredAndEndsOnlyItsOwnSession() throws Exception {
        start(false);
        var id = UUID.randomUUID().toString();
        var first = new Frames();
        initialize(open(id, null, first), first);
        var other = new Frames();
        var otherSocket = open(UUID.randomUUID().toString(), null, other);
        initialize(otherSocket, other);

        var again = new Frames();
        var socket = open(id, null, again);
        initialize(socket, again);
        echo(socket, 2, "back");
        again.awaitAnswer(2);
        awaitTrue(first.closed::isDone, "the replaced socket is closed");
        awaitTrue(() -> handler().sessions().size() == 2, "the replaced socket's session ends with it");

        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        awaitTrue(() -> handler().sessions().size() == 1, "a closed socket's session ends with it");
        echo(otherSocket, 2, "still-here");
        other.awaitAnswer(2);
    }

    @Test
    public void aClosedSocketsSessionEndsWithIt() throws Exception {
        start(false);
        var frames = new Frames();
        var socket = open(UUID.randomUUID().toString(), null, frames);
        initialize(socket, frames);
        assertEquals(1, handler().sessions().size());

        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);

        awaitTrue(() -> handler().sessions().isEmpty(), "the session of a closed socket must end with it");
    }

    private McpHandler handler() {
        return (McpHandler) server.getFramework().getAtmosphereHandlers().get("/mcp").atmosphereHandler();
    }

    private WebSocket open(String id, String user, Frames frames) {
        var builder = httpClient.newWebSocketBuilder();
        if (user != null) {
            builder.header("Authorization", "Bearer token-" + user);
        }
        return builder.buildAsync(URI.create(server.getWebSocketUrl() + "/mcp?X-Atmosphere-tracking-id=" + id
                + "&X-Atmosphere-Transport=websocket&X-Atmosphere-Framework=5.0.0"), frames).join();
    }

    private CompletableFuture<HttpResponse<Void>> stream(String id, String user) {
        return httpClient.sendAsync(HttpRequest.newBuilder(URI.create(server.getBaseUrl()
                        + "/mcp?X-Atmosphere-tracking-id=" + id
                        + "&X-Atmosphere-Transport=sse&X-Atmosphere-Framework=5.0.0"))
                .header("Authorization", "Bearer token-" + user)
                .header("Accept", "text/event-stream").GET().build(), HttpResponse.BodyHandlers.discarding());
    }

    private static void initialize(WebSocket socket, Frames frames) throws Exception {
        socket.sendText("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26",
                "capabilities":{},"clientInfo":{"name":"ws","version":"1"}}}""", true).get(5, TimeUnit.SECONDS);
        frames.awaitAnswer(1);
        socket.sendText("""
                {"jsonrpc":"2.0","method":"notifications/initialized","params":{}}""", true).get(5, TimeUnit.SECONDS);
    }

    private static void echo(WebSocket socket, int id, String text) throws Exception {
        socket.sendText("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"echo\",\"arguments\":{\"text\":\"" + text + "\"}}}", true).get(5, TimeUnit.SECONDS);
    }

    private static void awaitTrue(BooleanSupplier condition, String message) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), message);
    }

    /** The messages a socket received, and its end. */
    private static final class Frames implements WebSocket.Listener {
        private final List<String> messages = new CopyOnWriteArrayList<>();
        private final CompletableFuture<Void> closed = new CompletableFuture<>();
        private final StringBuilder buffer = new StringBuilder();

        void awaitAnswer(int id) throws InterruptedException {
            awaitTrue(() -> messages.stream().anyMatch(m -> m.contains("\"id\":" + id) && m.contains("\"result\"")),
                    "no answer to " + id + ", closed=" + closed.isDone() + ", got: " + messages);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                messages.add(buffer.toString());
                buffer.setLength(0);
            }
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
}
