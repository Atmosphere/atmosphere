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

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.atmosphere.mcp.registry.McpRegistry;
import org.atmosphere.mcp.runtime.McpHandler;
import org.atmosphere.mcp.runtime.McpProtocolHandler;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tool that asks for a role, called over a WebSocket on Jetty, which hands a
 * handshake to its endpoint in its own order: the container is asked for the
 * role while the handshake lasts, and the messages answer from that.
 */
@Tag("core")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class McpWebSocketRoleTest {

    /** Signs a request in by wrapping it, as Spring Security does. */
    private static final class SignIn extends HttpFilter {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doFilter(HttpServletRequest request, HttpServletResponse response,
                                FilterChain chain) throws IOException, ServletException {
            var user = request.getHeader("X-Test-User");
            var held = request.getHeader("X-Test-Role");
            chain.doFilter(user == null ? request : new HttpServletRequestWrapper(request) {
                @Override
                public Principal getUserPrincipal() {
                    return () -> user;
                }

                @Override
                public boolean isUserInRole(String role) {
                    return role.equals(held);
                }
            }, response);
        }
    }

    private final AtomicInteger executions = new AtomicInteger();
    private volatile String required = "operator";
    private EmbeddedAtmosphereServer server;
    private HttpClient client;

    @BeforeAll
    public void start() throws Exception {
        server = new EmbeddedAtmosphereServer().withFilter(new SignIn()).withInitOnStart();
        server.start();
        var registry = new McpRegistry();
        registry.registerTool("gated", "Asks for a role", List.of(), new McpRegistry.RoleGatedToolHandler() {
            @Override
            public String requiredRole() {
                return required;
            }

            @Override
            public Object refuse(Map<String, Object> arguments, String principal, String role) {
                return principal + " lacks " + role;
            }

            @Override
            public Object execute(Map<String, Object> arguments, String principal) {
                executions.incrementAndGet();
                return "served " + principal;
            }
        });
        server.getFramework().addAtmosphereHandler("/gated", new McpHandler(new McpProtocolHandler(
                "gated", "1.0.0", registry, server.getFramework().getAtmosphereConfig())));
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    public void stop() throws Exception {
        client.shutdownNow();
        server.close();
    }

    @Test
    public void onlyTheCallerWithTheRoleIsServed() throws Exception {
        for (var round = 0; round < 5; round++) {
            assertServed(open("olga", "operator"), "served olga");
            assertServed(open("bob", "user"), "bob lacks operator");
            // A caller nobody authenticated is left to the tool, and holds nothing.
            assertServed(open(null, "operator"), "served null");
        }
    }

    /** The answer is the one of the handshake: a role asked for since then is not known of. */
    @Test
    public void aRoleRequiredAfterTheHandshakeIsRefusedUntilTheCallerReconnects() throws Exception {
        try {
            var olga = open("olga", "auditor");
            required = "auditor";
            assertTrue(olga.call().contains("olga lacks auditor"));
            olga.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            assertServed(open("olga", "auditor"), "served olga");
        } finally {
            required = "operator";
        }
    }

    /** A broadcast is for the client to read: taken for the client's message, it ran with its role. */
    @Test
    public void aBroadcastIsSentToTheClientAndNotRunInItsName() throws Exception {
        var call = """
                {"jsonrpc":"2.0","id":99,"method":"tools/call","params":{"name":"gated","arguments":{}}}""";
        var olga = open("olga", "operator");
        var ran = executions.get();
        server.getFramework().getBroadcasterFactory().lookup("/gated", true).broadcast(call).get(10, TimeUnit.SECONDS);
        assertEquals(call, olga.answer(99), "the client gets the broadcast as it was sent");
        assertServed(olga, "served olga");
        assertEquals(ran + 2, executions.get(), "only the client's own two calls ran");
    }

    private static void assertServed(Connection connection, String expected) throws Exception {
        // Twice: a message must not use up what the handshake was granted.
        for (var i = 0; i < 2; i++) {
            var answer = connection.call();
            assertTrue(answer.contains(expected), answer);
        }
        connection.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    private record Connection(WebSocket socket, LinkedBlockingQueue<String> received) {

        String call() throws Exception {
            socket.sendText("""
                    {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"gated","arguments":{}}}""", true)
                    .get(5, TimeUnit.SECONDS);
            return answer(2);
        }

        String answer(int id) throws InterruptedException {
            for (var frame = received.poll(10, TimeUnit.SECONDS); frame != null;
                 frame = received.poll(10, TimeUnit.SECONDS)) {
                if (frame.contains("\"id\":" + id)) {
                    return frame;
                }
            }
            throw new AssertionError("no answer to request " + id);
        }
    }

    private Connection open(String user, String role) throws Exception {
        var received = new LinkedBlockingQueue<String>();
        var builder = client.newWebSocketBuilder().header("X-Test-Role", role);
        if (user != null) {
            builder.header("X-Test-User", user);
        }
        var text = new StringBuilder();
        var socket = builder.buildAsync(URI.create(server.getWebSocketUrl() + "/gated"), new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                text.append(data);
                if (last) {
                    received.add(text.toString());
                    text.setLength(0);
                }
                webSocket.request(1);
                return null;
            }
        }).get(10, TimeUnit.SECONDS);
        var connection = new Connection(socket, received);
        socket.sendText("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",
                 "capabilities":{},"clientInfo":{"name":"role-test","version":"1"}}}""", true).get(5, TimeUnit.SECONDS);
        connection.answer(1);
        socket.sendText("""
                {"jsonrpc":"2.0","method":"notifications/initialized","params":{}}""", true).get(5, TimeUnit.SECONDS);
        return connection;
    }
}
