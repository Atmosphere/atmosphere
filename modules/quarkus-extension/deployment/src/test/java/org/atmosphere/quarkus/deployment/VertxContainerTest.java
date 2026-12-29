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
package org.atmosphere.quarkus.deployment;

import io.quarkus.maven.dependency.ArtifactDependency;
import io.quarkus.maven.dependency.Dependency;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import org.atmosphere.config.service.AtmosphereHandlerService;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceEventListenerAdapter;
import org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator;
import org.atmosphere.quarkus.runtime.vertx.VertxBlockingAsyncSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end coverage of {@code quarkus.atmosphere.container=vertx}: the
 * Atmosphere mapping is served from a Vert.x route with virtual-thread blocking
 * suspend. Covers long-polling, SSE and WebSocket delivery, the caller's
 * {@code SecurityIdentity} reaching the Atmosphere request, cancellation of a
 * suspended request when the client disconnects, the request-body bound, and
 * that the running framework really uses the Vert.x async support.
 */
public class VertxContainerTest {

    private static List<Dependency> securityDeps() {
        return List.of(new ArtifactDependency("io.quarkus",
                "quarkus-elytron-security-properties-file-deployment", null, "jar",
                System.getProperty("quarkus.version", "3.39.5")));
    }

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .setForcedDependencies(securityDeps())
            .withApplicationRoot(jar -> jar.addClasses(VertxContainerTest.class, Chat.class, Who.class, Role.class))
            .overrideConfigKey("quarkus.atmosphere.container", "vertx")
            .overrideConfigKey("quarkus.atmosphere.packages", "org.atmosphere.quarkus.deployment")
            .overrideConfigKey("quarkus.atmosphere.vertx.max-body-size", "1K")
            .overrideConfigKey("quarkus.http.test-port", "0")
            .overrideConfigKey("quarkus.http.auth.basic", "true")
            .overrideConfigKey("quarkus.security.users.embedded.enabled", "true")
            .overrideConfigKey("quarkus.security.users.embedded.plain-text", "true")
            .overrideConfigKey("quarkus.security.users.embedded.users.alice", "secret")
            .overrideConfigKey("quarkus.security.users.embedded.roles.alice", "operator")
            .overrideConfigKey("quarkus.security.users.embedded.users.bob", "secret")
            .overrideConfigKey("quarkus.security.users.embedded.roles.bob", "user")
            .overrideConfigKey("quarkus.http.auth.permission.who.paths", "/atmosphere/who")
            .overrideConfigKey("quarkus.http.auth.permission.who.policy", "authenticated");

    /** Suspends GETs; a POST (or a WebSocket message) broadcasts its body. */
    @AtmosphereHandlerService(path = "/atmosphere/chat")
    public static class Chat implements AtmosphereHandler {
        static volatile CountDownLatch suspended = new CountDownLatch(1);
        static volatile CountDownLatch disconnected = new CountDownLatch(1);

        @Override
        public void onRequest(AtmosphereResource r) throws IOException {
            if ("GET".equalsIgnoreCase(r.getRequest().getMethod())) {
                r.addEventListener(new AtmosphereResourceEventListenerAdapter() {
                    @Override
                    public void onSuspend(AtmosphereResourceEvent event) {
                        suspended.countDown();
                    }

                    @Override
                    public void onDisconnect(AtmosphereResourceEvent event) {
                        disconnected.countDown();
                    }
                });
                r.suspend();
            } else {
                var body = r.getRequest().getReader().readLine();
                r.getBroadcaster().broadcast(body);
            }
        }

        @Override
        public void onStateChange(AtmosphereResourceEvent event) throws IOException {
            var r = event.getResource();
            if (event.getMessage() == null || event.isCancelled() || event.isClosedByClient()) {
                return;
            }
            r.getResponse().write("msg:" + event.getMessage());
            if (r.transport() == AtmosphereResource.TRANSPORT.LONG_POLLING) {
                r.resume();
            }
        }

        @Override
        public void destroy() {
        }
    }

    /** Echoes the caller the Atmosphere request sees; protected by an HTTP permission. */
    @AtmosphereHandlerService(path = "/atmosphere/who")
    public static class Who implements AtmosphereHandler {
        @Override
        public void onRequest(AtmosphereResource r) throws IOException {
            var principal = r.getRequest().getUserPrincipal();
            r.getResponse().write(principal == null ? "<anonymous>" : principal.getName());
        }

        @Override
        public void onStateChange(AtmosphereResourceEvent event) {
        }

        @Override
        public void destroy() {
        }
    }

    /** Answers each request, a WebSocket message included, with whether its caller has the role. */
    @AtmosphereHandlerService(path = "/atmosphere/role")
    public static class Role implements AtmosphereHandler {
        @Override
        public void onRequest(AtmosphereResource r) throws IOException {
            var request = r.getRequest();
            r.getResponse().write(request.getMethod() + " operator=" + request.isUserInRole("operator")
                    + " other=" + request.isUserInRole("other"));
        }

        @Override
        public void onStateChange(AtmosphereResourceEvent event) {
        }

        @Override
        public void destroy() {
        }
    }

    @TestHTTPResource("/atmosphere/role")
    URL roleUrl;

    @TestHTTPResource("/atmosphere/chat")
    URL chatUrl;

    @TestHTTPResource("/atmosphere/who")
    URL whoUrl;

    private final HttpClient http = HttpClient.newHttpClient();

    private URI chat(String transport) {
        return URI.create(chatUrl + "?X-Atmosphere-Transport=" + transport + "&X-Atmosphere-tracking-id=0");
    }

    private void post(String message) throws Exception {
        var res = http.send(HttpRequest.newBuilder(chat("polling"))
                .POST(HttpRequest.BodyPublishers.ofString(message)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode(), "broadcast POST");
    }

    @Test
    public void frameworkRunsOnTheVertxAsyncSupport() {
        var framework = LazyAtmosphereConfigurator.getFramework();
        assertNotNull(framework, "vertx mode must publish its framework to the shared consumers");
        assertInstanceOf(VertxBlockingAsyncSupport.class, framework.getAsyncSupport());
    }

    @Test
    public void longPollingIsSuspendedThenResumedByABroadcast() throws Exception {
        Chat.suspended = new CountDownLatch(1);
        var poll = http.sendAsync(HttpRequest.newBuilder(chat("long-polling")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(Chat.suspended.await(10, TimeUnit.SECONDS), "the GET must suspend");
        assertTrue(!poll.isDone(), "a suspended long-poll must not answer before a broadcast");
        post("hello");
        var res = poll.get(10, TimeUnit.SECONDS);
        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("msg:hello"), res.body());
    }

    @Test
    public void sseStreamsBroadcasts() throws Exception {
        Chat.suspended = new CountDownLatch(1);
        var lines = new LinkedBlockingQueue<String>();
        var stream = http.sendAsync(HttpRequest.newBuilder(chat("sse"))
                        .header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofLines());
        assertTrue(Chat.suspended.await(10, TimeUnit.SECONDS), "the SSE GET must suspend");
        var response = stream.get(10, TimeUnit.SECONDS);
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"),
                "SSE content type: " + response.headers().map());
        Thread.ofVirtual().start(() -> {
            try {
                response.body().forEach(lines::add);
            } catch (java.io.UncheckedIOException closedAtTeardown) {
                // The stream is torn down with the test app; nothing left to read.
                lines.add("<closed>");
            }
        });
        post("streamed");
        String line;
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            line = lines.poll(1, TimeUnit.SECONDS);
        } while ((line == null || !line.contains("msg:streamed")) && System.nanoTime() < deadline);
        assertNotNull(line, "no SSE event received");
        assertTrue(line.startsWith("data:") && line.contains("msg:streamed"), line);
    }

    @Test
    public void webSocketMessagesAreBroadcastBack() throws Exception {
        var received = new LinkedBlockingQueue<String>();
        var uri = URI.create(chat("websocket").toString().replaceFirst("^http", "ws"));
        var ws = http.newWebSocketBuilder().buildAsync(uri, new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                received.add(data.toString());
                webSocket.request(1);
                return null;
            }
        }).get(10, TimeUnit.SECONDS);
        ws.sendText("over-ws", true).get(5, TimeUnit.SECONDS);
        String frame;
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            frame = received.poll(1, TimeUnit.SECONDS);
        } while ((frame == null || !frame.contains("msg:over-ws")) && System.nanoTime() < deadline);
        assertNotNull(frame, "no WebSocket frame received");
        assertTrue(frame.contains("msg:over-ws"), frame);
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    public void callerIdentityReachesTheAtmosphereRequest() throws Exception {
        var anonymous = http.send(HttpRequest.newBuilder(whoUrl.toURI()).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, anonymous.statusCode(), "the HTTP permission must reject before Atmosphere");
        var basic = "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));
        var res = http.send(HttpRequest.newBuilder(whoUrl.toURI()).header("Authorization", basic).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode());
        assertEquals("alice", res.body());
    }

    /**
     * {@code isUserInRole} answered no to everybody here: neither an HTTP
     * request nor a WebSocket message has a servlet request to ask.
     */
    @Test
    public void callerRolesReachTheAtmosphereRequest() throws Exception {
        for (var user : new String[] {"alice", "bob", null}) {
            var expected = " operator=" + "alice".equals(user) + " other=false";
            var request = HttpRequest.newBuilder(roleUrl.toURI()).GET();
            var builder = http.newWebSocketBuilder();
            if (user != null) {
                var basic = "Basic " + Base64.getEncoder()
                        .encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8));
                request.header("Authorization", basic);
                builder.header("Authorization", basic);
            }
            assertEquals("GET" + expected,
                    http.send(request.build(), HttpResponse.BodyHandlers.ofString()).body(), user + " over HTTP");

            var received = new LinkedBlockingQueue<String>();
            var ws = builder.buildAsync(URI.create(roleUrl.toString().replaceFirst("^http", "ws")),
                    new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                            received.add(data.toString());
                            webSocket.request(1);
                            return null;
                        }
                    }).get(10, TimeUnit.SECONDS);
            ws.sendText("anything", true).get(5, TimeUnit.SECONDS);
            String frame;
            do {
                frame = received.poll(10, TimeUnit.SECONDS);
            } while (frame != null && !frame.contains("POST"));
            assertNotNull(frame, "no answer to the message of " + user);
            assertTrue(frame.contains("POST" + expected), user + " over a WebSocket: " + frame);
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        }
    }

    @Test
    public void clientDisconnectCancelsTheSuspendedRequest() throws Exception {
        Chat.suspended = new CountDownLatch(1);
        Chat.disconnected = new CountDownLatch(1);
        var client = HttpClient.newHttpClient();
        CompletableFuture<HttpResponse<String>> poll = client.sendAsync(
                HttpRequest.newBuilder(chat("long-polling")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(Chat.suspended.await(10, TimeUnit.SECONDS), "the GET must suspend");
        poll.cancel(true);
        client.shutdownNow();
        assertTrue(Chat.disconnected.await(15, TimeUnit.SECONDS),
                "a client disconnect must cancel the parked request and fire onDisconnect");
    }

    /**
     * A client that upgrades to h2c and then drops the connection before sending the
     * HTTP/2 preface leaves no stream-level signal: the server never reads a
     * RST_STREAM, and with everything it wrote already sent no write fails either;
     * only the connection goes inactive. The parked request must still be cancelled.
     */
    @Test
    public void connectionLostAfterH2cUpgradeCancelsTheSuspendedRequest() throws Exception {
        Chat.suspended = new CountDownLatch(1);
        Chat.disconnected = new CountDownLatch(1);
        var target = chat("long-polling");
        try (var socket = new Socket(target.getHost(), target.getPort())) {
            var upgrade = "GET " + target.getRawPath() + "?" + target.getRawQuery() + " HTTP/1.1\r\n"
                    + "Host: " + target.getHost() + ":" + target.getPort() + "\r\n"
                    + "Connection: Upgrade, HTTP2-Settings\r\n"
                    + "Upgrade: h2c\r\n"
                    + "HTTP2-Settings: AAMAAABkAAQAoAAAAAIAAAAA\r\n"
                    + "\r\n";
            socket.getOutputStream().write(upgrade.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            assertTrue(Chat.suspended.await(10, TimeUnit.SECONDS), "the upgraded GET must suspend");
            // Read what the suspend wrote (the 101, then the stream's HEADERS and padding
            // DATA) so that closing below fails no pending write on the server.
            socket.setSoTimeout(10_000);
            var in = new DataInputStream(socket.getInputStream());
            awaitUpgradeResponse(in);
            awaitFirstDataFrame(in, 1);
        }
        assertTrue(Chat.disconnected.await(15, TimeUnit.SECONDS),
                "a connection lost before the HTTP/2 preface must cancel the parked request and fire onDisconnect");
    }

    private static void awaitUpgradeResponse(DataInputStream in) throws IOException {
        var head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            head.append((char) in.readUnsignedByte());
        }
        assertTrue(head.toString().startsWith("HTTP/1.1 101"), head.toString());
    }

    /** Reads HTTP/2 frames until a DATA frame of the given stream has been read whole. */
    private static void awaitFirstDataFrame(DataInputStream in, int streamId) throws IOException {
        while (true) {
            int length = in.readUnsignedByte() << 16 | in.readUnsignedByte() << 8 | in.readUnsignedByte();
            int type = in.readUnsignedByte();
            in.readUnsignedByte();
            int stream = in.readInt() & 0x7fffffff;
            in.readFully(new byte[length]);
            if (type == 0 && stream == streamId) {
                return;
            }
        }
    }

    @Test
    public void oversizedBodyIsRejectedWith413() throws Exception {
        var res = http.send(HttpRequest.newBuilder(chat("polling"))
                .POST(HttpRequest.BodyPublishers.ofString("x".repeat(4096))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(413, res.statusCode());
    }
}
