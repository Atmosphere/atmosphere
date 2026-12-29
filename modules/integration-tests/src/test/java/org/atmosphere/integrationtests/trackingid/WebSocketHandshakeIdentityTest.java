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

import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.handler.AbstractReflectorAtmosphereHandler;
import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.atmosphere.integrationtests.ai.isolation.NamedTokenValidator;
import org.atmosphere.integrationtests.trackingid.TrackingIdServer.Frames;
import org.atmosphere.interceptor.AtmosphereResourceLifecycleInterceptor;
import org.atmosphere.interceptor.AuthInterceptor;
import org.atmosphere.websocket.WebSocket;
import org.atmosphere.websocket.WebSocketHandlerAdapter;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.Principal;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.atmosphere.integrationtests.trackingid.TrackingIdServer.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who a WebSocket is taken for from its handshake, on a real container. */
@Tag("core")
public class WebSocketHandshakeIdentityTest {

    private static final String ID = "alice-connection";

    /** Signs a request in by wrapping it, as Spring Security does. */
    private static final class WrappingFilter extends HttpFilter {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doFilter(HttpServletRequest request, HttpServletResponse response,
                                jakarta.servlet.FilterChain chain) throws IOException, jakarta.servlet.ServletException {
            var user = request.getHeader("X-Test-User");
            chain.doFilter(user == null ? request : new HttpServletRequestWrapper(request) {
                @Override
                public Principal getUserPrincipal() {
                    return () -> user;
                }
            }, response);
        }
    }

    private static java.net.http.WebSocket open(HttpClient client, EmbeddedAtmosphereServer server, String path,
                                                String query, String user, Frames frames) throws Exception {
        var builder = client.newWebSocketBuilder();
        if (user != null) {
            builder.header("X-Test-User", user);
        }
        return builder.buildAsync(URI.create(server.getWebSocketUrl() + path + "?X-Atmosphere-tracking-id=" + ID
                + "&X-Atmosphere-Transport=websocket&X-Atmosphere-Framework=5.0.0" + query), frames)
                .get(5, TimeUnit.SECONDS);
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void aPrincipalAFilterSuppliedIsTheWebSocketsToo() throws Exception {
        var server = new EmbeddedAtmosphereServer().withFilter(new WrappingFilter()).withInitOnStart();
        try {
            server.getFramework().addAtmosphereHandler("/plain", new AbstractReflectorAtmosphereHandler.Default(),
                    List.of(new AtmosphereResourceLifecycleInterceptor()));
            server.start();
            var client = HttpClient.newHttpClient();
            try {
                var resources = server.getFramework().atmosphereFactory();
                var stream = client.sendAsync(HttpRequest.newBuilder(URI.create(server.getBaseUrl()
                                + "/plain?X-Atmosphere-tracking-id=" + ID + "&X-Atmosphere-Transport=streaming"))
                        .header("X-Test-User", "alice").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
                await(() -> resources.findResource(ID).isPresent(), "Alice's stream is registered");
                var streaming = resources.findResource(ID).orElseThrow();

                var alice = new Frames();
                open(client, server, "/plain", "", "alice", alice);
                await(() -> resources.findResource(ID).filter(r -> r != streaming).isPresent(),
                        "her WebSocket replaces her stream");
                assertFalse(alice.closed.isDone());
                var connection = resources.findResource(ID).orElseThrow();
                assertEquals("alice", connection.getRequest().getUserPrincipal().getName());

                for (var user : new String[] {"bob", null}) {
                    var other = new Frames();
                    open(client, server, "/plain", "", user, other);
                    other.closed.get(10, TimeUnit.SECONDS);
                }
                assertTrue(resources.findResource(ID).orElseThrow() == connection && !alice.closed.isDone(),
                        "and it is hers: nobody else takes it over");
                stream.cancel(true);
            } finally {
                client.shutdownNow();
            }
        } finally {
            server.close();
        }
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void aWebSocketHandlerIsOnlyOpenedForAnAuthenticatedHandshake() throws Exception {
        for (var disconnect : List.of("true", "false")) {
            var opened = new CopyOnWriteArrayList<String>();
            var received = new CopyOnWriteArrayList<String>();
            var server = new EmbeddedAtmosphereServer().withInitOnStart()
                    .withInitParam(ApplicationConfig.ATMOSPHERE_INTERCEPTORS, AuthInterceptor.class.getName())
                    .withInitParam(ApplicationConfig.AUTH_DISCONNECT_ON_FAILURE, disconnect)
                    .withInitParam(ApplicationConfig.AUTH_TOKEN_VALIDATOR, NamedTokenValidator.class.getName());
            try {
                server.start();
                server.getFramework().addWebSocketHandler("/ws", new WebSocketHandlerAdapter() {
                    @Override
                    public void onOpen(WebSocket webSocket) {
                        opened.add(webSocket.resource().uuid());
                    }

                    @Override
                    public void onTextMessage(WebSocket webSocket, String data) {
                        received.add(data);
                    }
                }, new AbstractReflectorAtmosphereHandler.Default(), List.<AtmosphereInterceptor>of());
                var client = HttpClient.newHttpClient();
                try {
                    // The second is turned away as no upgrade, by its query string, before it is authenticated.
                    for (var query : List.of("", "&Connection=x", "&connection=x")) {
                        var frames = new Frames();
                        var socket = open(client, server, "/ws", query, null, frames);
                        try {
                            socket.sendText("unauthenticated", true).get(5, TimeUnit.SECONDS);
                        } catch (java.util.concurrent.ExecutionException closed) {
                            // It was closed first.
                            assertTrue(closed.getCause() instanceof IOException, String.valueOf(closed.getCause()));
                        }
                        if ("true".equals(disconnect)) {
                            frames.closed.get(10, TimeUnit.SECONDS);
                        }
                    }
                    open(client, server, "/ws", "&X-Atmosphere-Auth=token-alice", null, new Frames())
                            .sendText("hello", true).get(5, TimeUnit.SECONDS);
                    await(() -> received.contains("hello"), "Alice's is served, got " + received);
                    assertEquals(List.of("hello"), received);
                    assertEquals(1, opened.size(), "disconnectOnFailure=" + disconnect);
                } finally {
                    client.shutdownNow();
                }
            } finally {
                server.close();
            }
        }
    }

    /** See {@link HandshakeOutsideJUnit} for why it runs in a JVM of its own. */
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    @Test
    public void aQueryStringDoesNotTakeAWebSocketAroundItsInterceptors() throws Exception {
        var classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var withoutJUnit = java.util.Arrays.stream(classpath.split(java.io.File.pathSeparator))
                .filter(entry -> !entry.contains("junit"))
                .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
        var output = java.nio.file.Files.createTempFile("handshake", ".log");
        try {
            var builder = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java")
                    .toString(), HandshakeOutsideJUnit.class.getName())
                    .redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().put("CLASSPATH", withoutJUnit);
            var process = builder.start();
            try {
                assertTrue(process.waitFor(80, TimeUnit.SECONDS), "it ends");
            } finally {
                process.destroyForcibly();
            }
            var log = java.nio.file.Files.readString(output);
            var expected = new java.util.ArrayList<String>();
            for (var query : HandshakeOutsideJUnit.QUERIES) {
                expected.add("RESULT " + query + " anonymous []");
                expected.add("RESULT " + query + " alice [alice]");
            }
            expected.add("RESULT no-upgrade anonymous [] closed");
            assertEquals(expected, log.lines().filter(line -> line.startsWith("RESULT ")).toList(), log);
        } finally {
            java.nio.file.Files.deleteIfExists(output);
        }
    }
}
