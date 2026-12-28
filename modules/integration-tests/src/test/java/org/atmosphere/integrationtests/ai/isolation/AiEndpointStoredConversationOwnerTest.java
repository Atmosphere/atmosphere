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

import com.sun.net.httpserver.HttpServer;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.atmosphere.integrationtests.ai.isolation.stored.StoredConversationTestEndpoint;
import org.atmosphere.interceptor.AuthInterceptor;
import org.atmosphere.session.sqlite.SqliteConversationPersistence;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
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
 * Two nodes over one conversation store (the SQLite one the classpath
 * provides, in its default file). Alice's conversation is stored by the first
 * node, which goes on without telling anyone, as a node that crashed would.
 * The second node knows no connection under her tracking id: Bob, naming it
 * there, must not go on with her conversation; she must. A third node, which
 * authenticates nobody, shares the store too.
 */
@Tag("core")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AiEndpointStoredConversationOwnerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private HttpServer model;
    private EmbeddedAtmosphereServer first;
    private EmbeddedAtmosphereServer second;
    /** A node that authenticates nobody. */
    private EmbeddedAtmosphereServer anonymous;
    private HttpClient httpClient;

    @BeforeAll
    public void setUp() throws Exception {
        for (var env : List.of("LLM_BASE_URL", "LLM_API_KEY", "LLM_MODE", "LLM_MODEL")) {
            var value = System.getenv(env);
            if (value != null && !value.isBlank()) {
                throw new IllegalStateException(env + " is set for this JVM and overrides the fake model; unset it");
            }
        }
        model = echoModel();
        httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        first = node(true);
        second = node(true);
        anonymous = node(false);
    }

    @AfterAll
    public void tearDown() throws Exception {
        httpClient.shutdownNow();
        first.close();
        second.close();
        anonymous.close();
        model.stop(0);
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void aConversationStoredByAnotherNodeIsContinuedByItsOwnerOnly() throws Exception {
        var id = "alice-" + UUID.randomUUID();
        var alice = open(first, id, "alice");
        ask(alice, "alices-secret");
        var store = new SqliteConversationPersistence();
        try {
            awaitTrue(() -> store.load(id).orElse("").contains("answer-to:"), "Alice's turn must be stored");

            assertEquals(403, poll(second, id, "bob").statusCode(), "the id is Alice's on every node");
            var bob = open(second, id, "bob");
            bob.closed.get(10, TimeUnit.SECONDS);
            assertFalse(bob.text().contains("alices-secret"), "Bob is sent nothing of hers: " + bob.text());

            var again = open(second, id, "alice");
            ask(again, "alices-next");
            assertTrue(again.text().contains("answer-to:[alices-secret|"),
                    "Alice goes on with her conversation: " + again.text());
            again.close();
        } finally {
            store.close();
        }
        alice.close();
    }

    /** Both connected before anything was stored, so neither could be refused. */
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void twoIdentitiesThatTookOneIdOnTwoNodesDoNotShareAConversation() throws Exception {
        for (var other : new String[] {"bob", null}) {
            var id = "race-" + UUID.randomUUID();
            var there = open(other != null ? second : anonymous, id, other);
            var alice = open(first, id, "alice");
            ask(alice, "alices-secret");
            var store = new SqliteConversationPersistence();
            try {
                awaitTrue(() -> store.load(id).orElse("").contains("answer-to:"), "Alice's turn must be stored");
                ask(there, "others-question");
                assertFalse(there.text().contains("alices-secret"), other + " is told her turn: " + there.text());

                ask(alice, "alices-next");
                assertFalse(store.load(id).orElse("").contains("others-question"), "nor is his turn in hers");
            } finally {
                store.close();
            }
            there.close();
            alice.close();
        }
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void aConversationStoredWithoutAnOwnerIsNotContinuedByAnAuthenticatedUser() throws Exception {
        var id = "old-" + UUID.randomUUID();
        var store = new SqliteConversationPersistence();
        try {
            store.save(id, "{\"v\":2,\"messages\":[{\"role\":\"user\",\"content\":\"somebodys-secret\"}]}");

            var bob = open(second, id, "bob");
            ask(bob, "bobs-question");

            assertFalse(bob.text().contains("somebodys-secret"), "Bob starts empty: " + bob.text());
            bob.close();
        } finally {
            store.close();
        }
    }

    private EmbeddedAtmosphereServer node(boolean authenticates) throws Exception {
        var server = new EmbeddedAtmosphereServer()
                .withAnnotationPackage("org.atmosphere.integrationtests.ai.isolation.stored")
                .withInitParam("org.atmosphere.annotation.packages", "org.atmosphere.ai.processor")
                .withInitParam("org.atmosphere.ai.llmMode", "local")
                .withInitParam("org.atmosphere.ai.llmModel", "echo")
                .withInitParam("org.atmosphere.ai.llmBaseUrl",
                        "http://127.0.0.1:" + model.getAddress().getPort() + "/v1");
        if (authenticates) {
            server.withInitParam(ApplicationConfig.ATMOSPHERE_INTERCEPTORS, AuthInterceptor.class.getName())
                    .withInitParam(ApplicationConfig.AUTH_TOKEN_VALIDATOR, NamedTokenValidator.class.getName());
        }
        server.start();
        // The framework initialises on the first request.
        httpClient.send(HttpRequest.newBuilder(URI.create(server.getBaseUrl() + "/")).GET().build(),
                HttpResponse.BodyHandlers.discarding());
        return server;
    }

    /** An OpenAI-compatible model that answers with the messages it was sent. */
    private static HttpServer echoModel() throws IOException {
        var model = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        model.createContext("/v1/chat/completions", exchange -> {
            var sent = new ArrayList<String>();
            for (var message : MAPPER.readTree(exchange.getRequestBody().readAllBytes()).path("messages")) {
                if (!"system".equals(message.path("role").asString())) {
                    sent.add(message.path("content").asString());
                }
            }
            var chunk = MAPPER.createObjectNode().put("id", "c").put("object", "chat.completion.chunk");
            var choice = chunk.putArray("choices").addObject().put("index", 0);
            choice.putObject("delta").put("content", "answer-to:[" + String.join("|", sent) + "]");
            choice.put("finish_reason", "stop");
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                out.write(("data: " + MAPPER.writeValueAsString(chunk) + "\n\ndata: [DONE]\n\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
        });
        model.start();
        return model;
    }

    private static void ask(Frames connection, String prompt) throws Exception {
        connection.socket.sendText(prompt, true).get(5, TimeUnit.SECONDS);
        awaitTrue(() -> connection.text().contains(prompt + "]") && connection.text().contains("\"complete\""),
                "the prompt must be answered: " + connection.text());
    }

    private HttpResponse<String> poll(EmbeddedAtmosphereServer node, String id, String user) throws Exception {
        return httpClient.sendAsync(HttpRequest.newBuilder(uri(node.getBaseUrl(), id, "long-polling", user))
                .GET().build(), HttpResponse.BodyHandlers.ofString()).get(10, TimeUnit.SECONDS);
    }

    private Frames open(EmbeddedAtmosphereServer node, String id, String user) throws Exception {
        var frames = new Frames();
        frames.socket = httpClient.newWebSocketBuilder()
                .buildAsync(uri(node.getWebSocketUrl(), id, "websocket", user), frames).get(5, TimeUnit.SECONDS);
        return frames;
    }

    private static URI uri(String base, String id, String transport, String user) {
        return URI.create(base + StoredConversationTestEndpoint.PATH
                + "?X-Atmosphere-tracking-id=" + id
                + "&X-Atmosphere-Transport=" + transport
                + "&X-Atmosphere-Framework=5.0.0"
                + (user != null ? "&X-Atmosphere-Auth=" + NamedTokenValidator.PREFIX + user : ""));
    }

    /** A connection, and the text it was sent. */
    private static final class Frames implements WebSocket.Listener {

        private final StringBuffer text = new StringBuffer();
        private final CompletableFuture<Void> closed = new CompletableFuture<>();
        private volatile WebSocket socket;

        String text() {
            return text.toString();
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
