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
package org.atmosphere.integrationtests;

import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.cpr.AtmosphereInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.handler.AbstractReflectorAtmosphereHandler;
import org.atmosphere.interceptor.AtmosphereResourceLifecycleInterceptor;
import org.atmosphere.interceptor.BroadcastOnPostAtmosphereInterceptor;
import org.atmosphere.interceptor.InvokationOrder;
import org.atmosphere.interceptor.RateLimitingInterceptor;
import org.atmosphere.util.Utils;
import org.atmosphere.websocket.WebSocketHandlerAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A request that makes an interceptor throw is refused, on each transport, and nothing else is affected. */
@Tag("core")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class ThrowingInterceptorTransportTest {

    private static final String HANDLED = "/handled";
    private static final String SOCKET = "/socket";
    private static final String BOOM = "X-Boom";

    private final List<String> events = new CopyOnWriteArrayList<>();
    private final AtomicInteger scopes = new AtomicInteger();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private EmbeddedAtmosphereServer server;

    /** Opens something in inspect that only postInspect closes, as a tracing interceptor does. */
    private final class Scoped extends AtmosphereInterceptorAdapter {
        @Override
        public Action inspect(AtmosphereResource r) {
            scopes.incrementAndGet();
            return Action.CONTINUE;
        }

        @Override
        public void postInspect(AtmosphereResource r) {
            scopes.decrementAndGet();
            if (r.getRequest().getAttribute(FrameworkConfig.REJECTED_REQUEST) != null) {
                events.add("rejected");
            }
        }

        @Override
        public InvokationOrder.PRIORITY priority() {
            return InvokationOrder.BEFORE_DEFAULT;
        }
    }

    private static final class Throwing extends AtmosphereInterceptorAdapter {
        @Override
        public Action inspect(AtmosphereResource r) {
            var request = r.getRequest();
            var boom = Utils.webSocketMessage(r) ? bodyOf(request) : request.getHeader(BOOM);
            if ("exception".equals(boom)) {
                throw new IllegalStateException("secret detail");
            }
            if ("error".equals(boom)) {
                throw new NoClassDefFoundError("secret detail");
            }
            return Action.CONTINUE;
        }

        private static String bodyOf(AtmosphereRequest request) {
            return request.body().hasString() ? request.body().asString() : null;
        }
    }

    private final class Recording extends WebSocketHandlerAdapter {
        @Override
        public void onTextMessage(org.atmosphere.websocket.WebSocket webSocket, String data) throws IOException {
            events.add("handler " + data);
            webSocket.write("echo " + data);
        }
    }

    static final class Client implements WebSocket.Listener {
        private final StringBuffer frames = new StringBuffer();
        final CompletableFuture<Void> closed = new CompletableFuture<>();

        /** What it was sent, without the padding a connection starts with. */
        String text() {
            return frames.toString().strip();
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            frames.append(data);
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

    @BeforeEach
    public void setUp() throws Exception {
        server = new EmbeddedAtmosphereServer()
                .withAnnotationPackage("org.atmosphere.integrationtests.none")
                .withInitParam(ApplicationConfig.RATE_LIMIT_MAX_MESSAGES, "1000")
                .withInitOnStart();
    }

    private void startWithHandler() throws Exception {
        AtmosphereHandler handler = new AbstractReflectorAtmosphereHandler() {
            @Override
            public void onRequest(AtmosphereResource r) {
                events.add("handler " + r.getRequest().getMethod());
            }

            @Override
            public void destroy() {
            }
        };
        List<AtmosphereInterceptor> chain = List.of(new RateLimitingInterceptor(), new Scoped(),
                new BroadcastOnPostAtmosphereInterceptor(), new AtmosphereResourceLifecycleInterceptor(), new Throwing());
        server.getFramework().addAtmosphereHandler(HANDLED, handler, chain);
        server.start();
    }

    private void startWithWebSocketHandler() throws Exception {
        server.start();
        server.getFramework().interceptor(new Scoped()).interceptor(new Throwing())
                .addWebSocketHandler(SOCKET, new Recording());
    }

    @AfterEach
    public void tearDown() throws Exception {
        http.shutdownNow();
        server.close();
    }

    private static String query(String trackingId, String transport) {
        return "?X-Atmosphere-tracking-id=" + trackingId + "&X-Atmosphere-Transport=" + transport;
    }

    private WebSocket open(String path, String trackingId, String boom, Client client) throws Exception {
        return http.newWebSocketBuilder().buildAsync(URI.create(server.getWebSocketUrl() + path
                        + query(trackingId, "websocket") + (boom != null ? "&" + BOOM + "=" + boom : "")), client)
                .get(5, TimeUnit.SECONDS);
    }

    private HttpResponse<String> send(String method, String trackingId, String transport, String boom) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(server.getBaseUrl() + HANDLED + query(trackingId, transport)))
                        .header(BOOM, boom).timeout(Duration.ofSeconds(10))
                        .method(method, "POST".equals(method)
                                ? HttpRequest.BodyPublishers.ofString("from a refused request")
                                : HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private AtmosphereResource connection(String trackingId) {
        return server.getFramework().atmosphereFactory().findResource(trackingId).orElse(null);
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(message);
            }
            Thread.sleep(20);
        }
    }

    /** A connection whose tracking id the refused requests name. */
    private final class Named {
        final String id = UUID.randomUUID().toString();
        final Client client = new Client();
        final AtmosphereResource resource;

        Named() throws Exception {
            open(HANDLED, id, null, client);
            await(() -> connection(id) != null && connection(id).isSuspended(), "the connection must be suspended");
            resource = connection(id);
            events.clear();
        }

        void assertUntouched() throws Exception {
            assertSame(resource, connection(id));
            assertTrue(resource.isSuspended());
            resource.getBroadcaster().broadcast("still here").get(5, TimeUnit.SECONDS);
            await(() -> client.text().contains("still here"), "it must still get its messages");
            assertEquals("still here", client.text());
            assertFalse(client.closed.isDone());
        }
    }

    @ParameterizedTest
    @CsvSource({"GET,long-polling,exception", "GET,long-polling,error", "GET,sse,exception", "GET,sse,error",
            "GET,streaming,exception", "GET,polling,exception", "POST,long-polling,exception", "POST,sse,error"})
    public void anHttpRequestIsAnswered500(String method, String transport, String boom) throws Exception {
        startWithHandler();
        var named = new Named();

        var answer = send(method, named.id, transport, boom);

        assertEquals(500, answer.statusCode());
        assertEquals("Internal Server Error", answer.headers().firstValue("X-Atmosphere-error").orElse(null));
        assertFalse(answer.body().contains("secret") || answer.headers().toString().contains("secret"), answer.body());
        assertEquals(List.of("rejected"), events, "the handler does not see it, and nobody acts on its body");
        assertEquals(0, scopes.get());
        named.assertUntouched();
        assertEquals(1, named.resource.getBroadcaster().getAtmosphereResources().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"exception", "error"})
    public void aWebSocketBeingOpenedIsClosed(String boom) throws Exception {
        startWithHandler();
        var named = new Named();

        var refused = new Client();
        open(HANDLED, named.id, boom, refused);

        refused.closed.get(10, TimeUnit.SECONDS);
        assertEquals("", refused.text());
        assertEquals(List.of("rejected"), events);
        assertEquals(0, scopes.get());
        named.assertUntouched();
    }

    @ParameterizedTest
    @ValueSource(strings = {"exception", "error"})
    public void aWebSocketMessageIsDroppedAndTheNextOneIsNot(String boom) throws Exception {
        startWithHandler();
        var named = new Named();
        var client = new Client();
        var socket = open(HANDLED, UUID.randomUUID().toString(), null, client);
        await(() -> events.contains("handler GET"), "it must be open");
        events.clear();

        socket.sendText(boom, true).get(5, TimeUnit.SECONDS);
        socket.sendText("hello", true).get(5, TimeUnit.SECONDS);

        // BroadcastOnPost sends a message from postInspect, unless it was rejected.
        await(() -> client.text().contains("hello"), "the connection must stay open and in use");
        assertEquals("hello", client.text());
        assertEquals("hello", named.client.text());
        assertEquals(List.of("rejected", "handler POST"), events);
        await(() -> scopes.get() == 0, "each scope is closed");
        assertFalse(client.closed.isDone());
    }

    @Test
    public void aMessageHandledWhileAnotherIsRefusedIsNotDropped() throws Exception {
        var refusing = new CountDownLatch(1);
        var refused = new CountDownLatch(1);
        var slow = new AtmosphereInterceptorAdapter() {
            @Override
            public void postInspect(AtmosphereResource r) {
                if (r.getRequest().getAttribute(FrameworkConfig.REJECTED_REQUEST) != null) {
                    refusing.countDown();
                    try {
                        refused.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        server.withInitParam(ApplicationConfig.WEBSOCKET_PROTOCOL_EXECUTION, "true");
        server.getFramework().addAtmosphereHandler(HANDLED, new AbstractReflectorAtmosphereHandler.Default(),
                List.of(new BroadcastOnPostAtmosphereInterceptor(), new AtmosphereResourceLifecycleInterceptor(),
                        slow, new Throwing()));
        server.start();
        var client = new Client();
        var id = UUID.randomUUID().toString();
        var socket = open(HANDLED, id, null, client);
        await(() -> connection(id) != null, "it must be open");

        socket.sendText("exception", true).get(5, TimeUnit.SECONDS);
        assertTrue(refusing.await(10, TimeUnit.SECONDS), "the first one is being refused");
        socket.sendText("hello", true).get(5, TimeUnit.SECONDS);
        try {
            await(() -> client.text().contains("hello"), "the second one is broadcast meanwhile");
        } finally {
            refused.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"exception", "error"})
    public void aMessageForAWebSocketHandlerIsDroppedAndTheNextOneIsNot(String boom) throws Exception {
        startWithWebSocketHandler();
        var client = new Client();
        var socket = open(SOCKET, UUID.randomUUID().toString(), null, client);

        socket.sendText("first", true).get(5, TimeUnit.SECONDS);
        socket.sendText(boom, true).get(5, TimeUnit.SECONDS);
        socket.sendText("second", true).get(5, TimeUnit.SECONDS);

        await(() -> client.text().contains("echo second"), "the connection must stay open and in use");
        assertEquals("echo firstecho second", client.text());
        assertEquals(List.of("handler first", "rejected", "handler second"), events);
        assertFalse(client.closed.isDone());
    }

    @Test
    public void aWebSocketHandlerDoesNotGetAConnectionThatIsRefused() throws Exception {
        startWithWebSocketHandler();
        server.getFramework().addAtmosphereHandler(SOCKET, new AbstractReflectorAtmosphereHandler.Default());
        var refused = new Client();
        open(SOCKET, UUID.randomUUID().toString(), "exception", refused);

        refused.closed.get(10, TimeUnit.SECONDS);
        assertEquals(List.of("rejected"), events);
    }
}
