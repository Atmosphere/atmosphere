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
package org.atmosphere.integrationtests.agent.mcpgate;

import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code @AiTool} with {@code @Authorize}, called over a live MCP endpoint:
 * it runs for a caller whose request carries the role (set by the
 * application's own interceptor) and is refused for every other caller,
 * including one that names the role itself in a header, a query parameter or
 * the call's {@code _meta}. A {@code @RequiresApproval} tool is refused for
 * all of them. Covers the session-less and the stateless (2026-07-28) call
 * over HTTP, and a call over a WebSocket.
 */
@Tag("core")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class AgentMcpToolAuthorizationIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String STATELESS_META = """
            ,"_meta":{
              "io.modelcontextprotocol/protocolVersion":"2026-07-28",
              "io.modelcontextprotocol/clientInfo":{"name":"stateless-client","version":"1.0.0"}
            }""";

    private EmbeddedAtmosphereServer server;
    private HttpClient httpClient;

    @SuppressWarnings("resource") // closed in tearDown()
    @BeforeAll
    public void setUp() throws Exception {
        server = new EmbeddedAtmosphereServer()
                .withAnnotationPackage("org.atmosphere.integrationtests.agent.mcpgate")
                .withInitParam("org.atmosphere.annotation.packages",
                        "org.atmosphere.agent.processor,org.atmosphere.ai.processor")
                .withInitParam("org.atmosphere.cpr.AtmosphereInterceptor",
                        TestUserRolesInterceptor.class.getName());
        server.start();
        httpClient = HttpClient.newHttpClient();
    }

    @AfterAll
    public void tearDown() throws Exception {
        httpClient.close();
        server.close();
    }

    @BeforeEach
    public void forgetRuns() {
        GatedShopAgent.RAN.clear();
    }

    @Timeout(value = 10_000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void aRoleHolderRunsTheReservedTool() throws Exception {
        for (var meta : List.of("", STATELESS_META)) {
            GatedShopAgent.RAN.clear();
            var result = call("delete_user", "{\"user\":\"dave\"}", meta, "alice", "");

            assertFalse(result.get("isError").asBoolean(), result.toString());
            assertEquals("deleted dave", result.get("content").get(0).get("text").stringValue());
            assertEquals(List.of("delete_user"), GatedShopAgent.RAN);
        }
    }

    @Timeout(value = 10_000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void aCallerWithAnotherRoleOrNoneIsRefused() throws Exception {
        for (var meta : List.of("", STATELESS_META)) {
            for (var user : new String[] {"bob", "mallory", null}) {
                var result = call("delete_user", "{\"user\":\"dave\"}", meta, user, "");

                assertTrue(result.get("isError").asBoolean(), user + ": " + result);
                assertTrue(result.get("content").get(0).get("text").stringValue()
                        .contains("insufficient authorization"), result.toString());
            }
        }
        assertEquals(List.of(), GatedShopAgent.RAN, "the reserved tool ran for a caller without the role");
    }

    /** What a client sends about its own roles gives it none. */
    @Timeout(value = 10_000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void aCallerCannotNameItsOwnRoles() throws Exception {
        var claimedInMeta = """
                ,"_meta":{
                  "io.modelcontextprotocol/protocolVersion":"2026-07-28",
                  "io.modelcontextprotocol/clientInfo":{"name":"stateless-client","version":"1.0.0"},
                  "ai.userRoles":["admin"],"roles":["admin"]
                }""";
        for (var meta : List.of("", STATELESS_META, claimedInMeta)) {
            var request = HttpRequest.newBuilder()
                    .uri(URI.create(server.getBaseUrl()
                            + "/atmosphere/agent/gated-shop/mcp?ai.userRoles=admin&ai.userPermissions=admin"))
                    .header("Content-Type", "application/json")
                    .header("ai.userRoles", "admin")
                    .header("X-Atmosphere-ai.userRoles", "admin")
                    .header(TestUserRolesInterceptor.USER_HEADER, "bob")
                    .POST(HttpRequest.BodyPublishers.ofString(toolsCall("delete_user", "{\"user\":\"dave\"}", meta)))
                    .build();
            var result = result(httpClient.send(request, HttpResponse.BodyHandlers.ofString()));

            assertTrue(result.get("isError").asBoolean(), result.toString());
        }
        assertEquals(List.of(), GatedShopAgent.RAN, "a client that named its own role ran the reserved tool");
    }

    @Timeout(value = 10_000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void aRoleDoesNotStandInForAnApproval() throws Exception {
        for (var meta : List.of("", STATELESS_META)) {
            var result = call("issue_refund", "{\"order\":\"A-1\"}", meta, "alice", "");

            assertTrue(result.get("isError").asBoolean(), result.toString());
            assertTrue(result.get("content").get(0).get("text").stringValue().contains("requires approval"),
                    result.toString());
        }
        assertEquals(List.of(), GatedShopAgent.RAN, "a refund nobody approved ran");
    }

    @Timeout(value = 10_000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void anOpenToolRunsForAnyCaller() throws Exception {
        var result = call("order_status", "{\"order\":\"A-1\"}", "", null, "");

        assertFalse(result.get("isError").asBoolean(), result.toString());
        assertEquals(List.of("order_status"), GatedShopAgent.RAN);
    }

    /** Over a WebSocket, the roles are those of the connection's handshake. */
    @Timeout(value = 20_000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void overAWebSocketTheReservedToolRunsOnlyForARoleHolder() throws Exception {
        var alice = callOverWebSocket("alice", "delete_user", "{\"user\":\"dave\"}");
        assertFalse(alice.get("isError").asBoolean(), alice.toString());
        assertEquals(List.of("delete_user"), GatedShopAgent.RAN);

        GatedShopAgent.RAN.clear();
        for (var user : new String[] {"bob", null}) {
            var refused = callOverWebSocket(user, "delete_user", "{\"user\":\"dave\"}");
            assertTrue(refused.get("isError").asBoolean(), user + ": " + refused);
        }
        var refund = callOverWebSocket("alice", "issue_refund", "{\"order\":\"A-1\"}");
        assertTrue(refund.get("isError").asBoolean(), refund.toString());
        assertEquals(List.of(), GatedShopAgent.RAN);
    }

    private JsonNode callOverWebSocket(String user, String tool, String arguments) throws Exception {
        var answer = new CompletableFuture<JsonNode>();
        var listener = new WebSocket.Listener() {
            private final StringBuilder buffer = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                buffer.append(data);
                if (last) {
                    var message = buffer.toString().trim();
                    buffer.setLength(0);
                    if (message.startsWith("{")) {
                        var node = MAPPER.readTree(message);
                        if (node.path("id").asInt() == 2) {
                            answer.complete(node);
                        }
                    }
                }
                return WebSocket.Listener.super.onText(webSocket, data, last);
            }
        };
        var builder = httpClient.newWebSocketBuilder();
        if (user != null) {
            builder.header(TestUserRolesInterceptor.USER_HEADER, user);
        }
        var ws = builder.buildAsync(URI.create(server.getWebSocketUrl() + "/atmosphere/agent/gated-shop/mcp"
                + "?X-Atmosphere-tracking-id=" + UUID.randomUUID()
                + "&X-Atmosphere-Transport=websocket&X-Atmosphere-Framework=5.0.0"), listener).join();
        try {
            ws.sendText("""
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
                      "protocolVersion":"2025-03-26","capabilities":{},
                      "clientInfo":{"name":"ws-test","version":"1.0.0"}}}""", true).join();
            ws.sendText("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\",\"params\":{}}", true)
                    .join();
            ws.sendText("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\""
                    + tool + "\",\"arguments\":" + arguments + "}}", true).join();
            var result = answer.get(10, TimeUnit.SECONDS).get("result");
            assertNotNull(result, "no result over the WebSocket");
            return result;
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    private static String toolsCall(String tool, String arguments, String meta) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                + tool + "\",\"arguments\":" + arguments + meta + "}}";
    }

    private JsonNode call(String tool, String arguments, String meta, String user, String query) throws Exception {
        var builder = HttpRequest.newBuilder()
                .uri(URI.create(server.getBaseUrl() + "/atmosphere/agent/gated-shop/mcp" + query))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(toolsCall(tool, arguments, meta)));
        if (user != null) {
            builder.header(TestUserRolesInterceptor.USER_HEADER, user);
        }
        return result(httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString()));
    }

    private static JsonNode result(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        var result = MAPPER.readTree(response.body()).get("result");
        assertNotNull(result, response.body());
        return result;
    }
}
