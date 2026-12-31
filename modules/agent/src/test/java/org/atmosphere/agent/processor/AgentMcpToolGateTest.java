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
package org.atmosphere.agent.processor;

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiTool;
import org.atmosphere.ai.annotation.Authorize;
import org.atmosphere.ai.annotation.Param;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.annotation.RequiresApproval;
import org.atmosphere.agent.annotation.Agent;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.mcp.runtime.McpHandler;
import org.atmosphere.ai.tool.PropertiesToolPermissionPolicy;
import org.atmosphere.ai.tool.ToolPermissionPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An {@code @AiTool} served over the MCP endpoint keeps the gates it has in a
 * model's turn: an MCP {@code tools/call} cannot be asked for an approval, so
 * a {@code @RequiresApproval} tool is refused there and does not run; an
 * {@code @Authorize} tool runs for a caller whose request carries the role it
 * requires and is refused for every other.
 */
class AgentMcpToolGateTest {

    /** The tools that ran, by name. */
    private static final List<String> RAN = new CopyOnWriteArrayList<>();

    @Agent(name = "mcp-gate-shop", description = "Shop assistant")
    public static class Shop {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.complete();
        }

        @AiTool(name = "order_status", description = "Status of an order")
        public String status(@Param(value = "order", description = "order id") String order) {
            RAN.add("order_status");
            return "shipped " + order;
        }

        @AiTool(name = "issue_refund", description = "Refund an order")
        @RequiresApproval("Refund this order?")
        public String refund(@Param(value = "order", description = "order id") String order) {
            RAN.add("issue_refund");
            return "refunded " + order;
        }

        @AiTool(name = "delete_user", description = "Delete a user")
        @Authorize(roles = "admin")
        public String delete(@Param(value = "user", description = "user name") String user) {
            RAN.add("delete_user");
            return "deleted " + user;
        }
    }

    /** Served over the protocols only: its class is scanned for {@code @McpTool} methods too. */
    @Agent(name = "mcp-gate-store", description = "Store keeper", headless = true)
    public static class Store {
        @AiTool(name = "wipe", description = "Wipe the store")
        @org.atmosphere.mcp.annotation.McpTool(name = "wipe", description = "Wipe the store")
        public String wipe() {
            RAN.add("wipe");
            return "wiped";
        }
    }

    private AtmosphereFramework framework;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void register() {
        RAN.clear();
        framework = new AtmosphereFramework();
        framework.init();
        new AgentProcessor().handle(framework, (Class) Shop.class);
        new AgentProcessor().handle(framework, (Class) Store.class);
    }

    @AfterEach
    void destroy() {
        framework.destroy();
    }

    private JsonNode call(String tool, String arguments) {
        return call(tool, arguments, null);
    }

    /** A {@code tools/call} of a caller whose request carries {@code roles} as {@code ai.userRoles}. */
    private JsonNode call(String tool, String arguments, Object roles) {
        return callAgent("mcp-gate-shop", tool, arguments, roles);
    }

    private JsonNode callAgent(String agent, String tool, String arguments, Object roles) {
        var handler = (McpHandler) framework.getAtmosphereHandlers()
                .get("/atmosphere/agent/" + agent + "/mcp").atmosphereHandler();
        var resource = mock(AtmosphereResource.class);
        var request = mock(AtmosphereRequest.class);
        when(request.getAttribute("ai.userRoles")).thenReturn(roles);
        when(resource.getRequest()).thenReturn(request);
        when(resource.uuid()).thenReturn("mcp-caller");
        var response = handler.protocolHandler().handleMessage(resource,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                        + tool + "\",\"arguments\":" + arguments + "}}");
        return JsonMapper.builder().build().readTree(response).get("result");
    }

    @Test
    void anUngatedToolRuns() {
        var result = call("order_status", "{\"order\":\"A-1\"}");

        assertFalse(result.get("isError").asBoolean(), result.toString());
        assertEquals("shipped A-1", result.get("content").get(0).get("text").stringValue());
        assertEquals(List.of("order_status"), RAN);
    }

    @Test
    void aToolThatNeedsAnApprovalIsRefusedAndDoesNotRun() {
        var result = call("issue_refund", "{\"order\":\"A-1\"}");

        assertTrue(result.get("isError").asBoolean(), result.toString());
        assertTrue(result.get("content").get(0).get("text").stringValue().contains("requires approval"),
                result.toString());
        assertEquals(List.of(), RAN, "a refund nobody approved must not run");
    }

    @Test
    void aToolThatRequiresARoleIsRefusedAndDoesNotRun() {
        var result = call("delete_user", "{\"user\":\"dave\"}");

        assertTrue(result.get("isError").asBoolean(), result.toString());
        assertTrue(result.get("content").get(0).get("text").stringValue().contains("insufficient authorization"),
                result.toString());
        assertEquals(List.of(), RAN, "a tool reserved for a role must not run for a caller without it");
    }

    @Test
    void aToolThatRequiresARoleRunsForACallerThatHoldsIt() {
        var result = call("delete_user", "{\"user\":\"dave\"}", java.util.Set.of("admin"));

        assertFalse(result.get("isError").asBoolean(), result.toString());
        assertEquals("deleted dave", result.get("content").get(0).get("text").stringValue());
        assertEquals(List.of("delete_user"), RAN);
    }

    @Test
    void aToolThatRequiresARoleIsRefusedForACallerWithAnotherRole() {
        var result = call("delete_user", "{\"user\":\"dave\"}", "support,billing");

        assertTrue(result.get("isError").asBoolean(), result.toString());
        assertEquals(List.of(), RAN);
    }

    @Test
    void aRoleDoesNotStandInForAnApproval() {
        var result = call("issue_refund", "{\"order\":\"A-1\"}", java.util.Set.of("admin"));

        assertTrue(result.get("isError").asBoolean(), result.toString());
        assertEquals(List.of(), RAN);
    }

    /** Declared as both, a tool keeps the gates of its {@code @AiTool} side: the operator's policy applies. */
    @Test
    void aToolThatIsAnMcpToolTooKeepsThePermissionPolicy() {
        var permissions = new java.util.Properties();
        permissions.setProperty("atmosphere.tools.permissions.wipe", "deny");
        var before = ToolPermissionPolicy.setGlobal(PropertiesToolPermissionPolicy.from(permissions));
        try {
            var result = callAgent("mcp-gate-store", "wipe", "{}", null);

            assertTrue(result.get("isError").asBoolean(), result.toString());
            assertEquals(List.of(), RAN, "a denied tool must not run");
        } finally {
            ToolPermissionPolicy.setGlobal(before);
        }
        assertFalse(callAgent("mcp-gate-store", "wipe", "{}", null).get("isError").asBoolean());
        assertEquals(List.of("wipe"), RAN);
    }

    /** The harness gives the agent its workspace, plan and fleet tools: they only work in a turn. */
    @Test
    void theToolsThatNeedATurnAreNotListed() {
        var handler = (McpHandler) framework.getAtmosphereHandlers()
                .get("/atmosphere/agent/mcp-gate-shop/mcp").atmosphereHandler();
        var resource = mock(AtmosphereResource.class);
        when(resource.getRequest()).thenReturn(mock(AtmosphereRequest.class));
        when(resource.uuid()).thenReturn("mcp-caller");
        var response = handler.protocolHandler().handleMessage(resource,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}");
        var names = new java.util.TreeSet<String>();
        JsonMapper.builder().build().readTree(response).get("result").get("tools")
                .forEach(tool -> names.add(tool.get("name").stringValue()));

        assertEquals(new java.util.TreeSet<>(List.of("order_status", "issue_refund", "delete_user")), names);
    }
}
