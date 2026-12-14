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
package org.atmosphere.mcp;

import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.mcp.annotation.McpTool;
import org.atmosphere.mcp.protocol.McpInputContext;
import org.atmosphere.mcp.protocol.McpInputRequiredException;
import org.atmosphere.mcp.registry.McpRegistry;
import org.atmosphere.mcp.runtime.McpProtocolHandler;
import org.atmosphere.mcp.runtime.McpSession;
import org.atmosphere.mcp.runtime.McpTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.security.Principal;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A task is visible only to the client that created it: the authenticated
 * principal when the request carries one, otherwise the initialized MCP
 * session. Every task operation of both dialects ({@code tasks/list},
 * {@code tasks/get}, {@code tasks/result}, {@code tasks/cancel},
 * {@code tasks/update}) answers a task created by another client exactly as
 * it answers an unknown task id, and the owner keeps full access.
 */
class McpTaskOwnershipTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static class TaskTools {
        final CountDownLatch release = new CountDownLatch(1);

        @McpTool(name = "report", description = "Returns a private report")
        public String report() {
            return "private-report";
        }

        @McpTool(name = "hold", description = "Blocks until released")
        public String hold() throws InterruptedException {
            release.await(10, TimeUnit.SECONDS);
            return "held-report";
        }

        @McpTool(name = "confirm", description = "Asks for confirmation", longRunning = true)
        public String confirm(McpInputContext input) {
            if (!input.has("ok")) {
                throw new McpInputRequiredException(Map.of("ok",
                        Map.of("method", "elicitation/create", "params", Map.of("message", "Proceed?"))));
            }
            return "confirmed-" + input.get("ok");
        }
    }

    private TaskTools tools;
    private McpProtocolHandler handler;

    @BeforeEach
    void setUp() {
        tools = new TaskTools();
        var registry = new McpRegistry();
        registry.scan(tools);
        handler = new McpProtocolHandler("test", "1.0", registry, mock(AtmosphereConfig.class));
    }

    @AfterEach
    void tearDown() {
        tools.release.countDown();
        handler.taskManager().shutdown();
    }

    // ── Session dialect: two sessions, no principal ──────────────────────

    @Test
    void anotherSessionIsAnsweredAsForAnUnknownTask() throws Exception {
        var alice = client(initializedSession(), null, null);
        var bob = client(initializedSession(), null, null);
        var taskId = createSessionTask(alice, "hold");

        assertSessionRefusals(bob, taskId);
        assertEquals("working", handler.taskManager().get(taskId).orElseThrow().status().wireValue(),
                "a refused cancel leaves the task running");

        assertOwnerKeepsSessionAccess(alice, taskId);
    }

    @Test
    void tasksListUsesOnlyTheCallersTasksForItsCursor() throws Exception {
        var alice = client(initializedSession(), null, null);
        var bob = client(initializedSession(), null, null);
        var bobTask = createSessionTask(bob, "report");
        Thread.sleep(5); // a later createdAt, so an unfiltered listing would put alice's task after bob's
        var aliceTask = createSessionTask(alice, "report");

        // A foreign id as cursor is not found among bob's tasks: the first page.
        var page = session(bob, "tasks/list", Map.of("cursor", aliceTask)).get("result");
        assertEquals(1, page.get("tasks").size(), "bob's page holds bob's task only: " + page);
        assertEquals(bobTask, page.get("tasks").get(0).get("taskId").stringValue());
        assertNull(page.get("nextCursor"), "no cursor points at another client's task");
    }

    // ── Session dialect: two principals ──────────────────────────────────

    @Test
    void anotherContainerPrincipalIsAnsweredAsForAnUnknownTask() throws Exception {
        var alice = client(initializedSession(), "alice", null);
        var bob = client(initializedSession(), "bob", null);
        var taskId = createSessionTask(alice, "hold");

        assertSessionRefusals(bob, taskId);

        // The principal, not the session, owns the task: alice reaches it from a new session.
        var aliceElsewhere = client(initializedSession(), "alice", null);
        assertOwnerKeepsSessionAccess(aliceElsewhere, taskId);
    }

    @Test
    void anotherBearerTokenPrincipalIsAnsweredAsForAnUnknownTask() throws Exception {
        // McpAuthorization publishes a validated bearer token's principal as
        // FrameworkConfig.AUTH_PRINCIPAL; no MCP session is needed then.
        var alice = client(null, null, "alice");
        var bob = client(null, null, "bob");
        var taskId = createSessionTask(alice, "hold");

        assertSessionRefusals(bob, taskId);
        // Bob's session, if any, does not reach alice's task either.
        assertSessionRefusals(client(initializedSession(), null, "bob"), taskId);

        assertOwnerKeepsSessionAccess(alice, taskId);
    }

    // ── Session dialect: nothing to bind a task to ───────────────────────

    @Test
    void noSessionAndNoPrincipalCannotCreateOrListTasks() throws Exception {
        var anonymous = client(null, null, null);
        var pending = client(new McpSession(), null, null); // initialize answered, not yet initialized

        for (var caller : new AtmosphereResource[] {anonymous, pending}) {
            var create = session(caller, "tools/call", Map.of("name", "report", "task", Map.of()));
            assertNotNull(create.get("error"), "a task needs an owner: " + create);
            assertEquals(-32600, create.get("error").get("code").asInt());
            var list = session(caller, "tasks/list", Map.of());
            assertNotNull(list.get("error"), "tasks/list needs an owner: " + list);
        }
        assertEquals(0, handler.taskManager().size(), "no task was created");

        var taskId = createSessionTask(client(initializedSession(), null, null), "report");
        assertSessionRefusals(anonymous, taskId);
    }

    // ── Stateless dialect ────────────────────────────────────────────────

    @Test
    void statelessTaskOfAnotherPrincipalIsAnsweredAsForAnUnknownTask() throws Exception {
        var alice = client(null, null, "alice");
        var bob = client(null, null, "bob");
        var taskId = createStatelessTask(alice);
        pollStateless(alice, taskId, "input_required");

        assertStatelessRefusals(bob, taskId);
        // Neither an anonymous caller nor a session reaches it.
        assertStatelessRefusals(client(null, null, null), taskId);
        assertStatelessRefusals(client(initializedSession(), null, null), taskId);
        assertEquals(McpTask.Status.INPUT_REQUIRED, handler.taskManager().get(taskId).orElseThrow().status(),
                "refused updates and cancels leave the task waiting for its owner");

        var update = stateless(alice, "tasks/update", Map.of("taskId", taskId,
                "inputResponses", Map.of("ok", "yes")));
        assertNull(update.get("error"), "the owner resumes its task: " + update);
        var done = pollStateless(alice, taskId, "completed");
        assertEquals("confirmed-yes",
                done.get("result").get("result").get("content").get(0).get("text").stringValue());

        var second = createStatelessTask(alice);
        pollStateless(alice, second, "input_required");
        var cancel = stateless(alice, "tasks/cancel", Map.of("taskId", second));
        assertEquals("cancelled", cancel.get("result").get("status").stringValue(),
                "the owner cancels its task: " + cancel);
    }

    @Test
    void anonymousStatelessTaskIsReachedByItsIdOnlyAndNeverListed() throws Exception {
        var anonymous = client(null, null, null);
        var taskId = createStatelessTask(anonymous);
        pollStateless(anonymous, taskId, "input_required");

        // An identified caller is a different owner.
        assertStatelessRefusals(client(null, null, "bob"), taskId);
        assertStatelessRefusals(client(initializedSession(), null, null), taskId);
        var sessionClient = client(initializedSession(), null, null);
        assertSessionRefusals(sessionClient, taskId);
        var listed = session(sessionClient, "tasks/list", Map.of()).get("result").get("tasks");
        assertEquals(0, listed.size(), "an anonymous task is never listed: " + listed);

        var update = stateless(anonymous, "tasks/update", Map.of("taskId", taskId,
                "inputResponses", Map.of("ok", "anon")));
        assertNull(update.get("error"), "the id holder resumes the task: " + update);
        pollStateless(anonymous, taskId, "completed");
    }

    @Test
    void sessionTaskIsNotReachableThroughTheStatelessDialect() throws Exception {
        var alice = client(initializedSession(), null, null);
        var taskId = createSessionTask(alice, "hold");

        assertStatelessRefusals(client(null, null, null), taskId);
        assertStatelessRefusals(client(null, null, "bob"), taskId);
        assertStatelessRefusals(client(initializedSession(), null, null), taskId);
        assertEquals("working", handler.taskManager().get(taskId).orElseThrow().status().wireValue());
    }

    // ── Assertions ───────────────────────────────────────────────────────

    /**
     * {@code caller} does not see {@code taskId} in {@code tasks/list}, and
     * {@code tasks/get}, {@code tasks/result} and {@code tasks/cancel} answer
     * it with the very error an unknown id gets.
     */
    private void assertSessionRefusals(AtmosphereResource caller, String taskId) throws Exception {
        var list = session(caller, "tasks/list", Map.of());
        if (list.get("result") != null) {
            for (var task : list.get("result").get("tasks")) {
                assertFalse(taskId.equals(task.get("taskId").stringValue()),
                        "tasks/list must not show another client's task: " + list);
            }
        }
        for (var method : new String[] {"tasks/get", "tasks/result", "tasks/cancel"}) {
            var foreign = session(caller, method, Map.of("taskId", taskId)).get("error");
            var unknown = session(caller, method, Map.of("taskId", UUID.randomUUID().toString())).get("error");
            assertNotNull(foreign, method + " must refuse another client's task");
            assertEquals(unknown, foreign, method + " must answer as for an unknown task id");
        }
    }

    /** As {@link #assertSessionRefusals} for the stateless {@code tasks/get}, {@code tasks/update}, {@code tasks/cancel}. */
    private void assertStatelessRefusals(AtmosphereResource caller, String taskId) throws Exception {
        var unknownId = UUID.randomUUID().toString();
        for (var method : new String[] {"tasks/get", "tasks/update", "tasks/cancel"}) {
            var foreign = stateless(caller, method, Map.of("taskId", taskId,
                    "inputResponses", Map.of("ok", "other"))).get("error");
            var unknown = stateless(caller, method, Map.of("taskId", unknownId,
                    "inputResponses", Map.of("ok", "other"))).get("error");
            assertNotNull(foreign, method + " must refuse another client's task");
            assertEquals(unknown.get("code"), foreign.get("code"), method + ": same error code as an unknown id");
            assertEquals(unknown.get("message").stringValue().replace(unknownId, "<id>"),
                    foreign.get("message").stringValue().replace(taskId, "<id>"),
                    method + ": same message as an unknown id");
        }
    }

    /** The owner lists, reads, cancels and gets the settled result of its running task. */
    private void assertOwnerKeepsSessionAccess(AtmosphereResource owner, String taskId) throws Exception {
        var listed = session(owner, "tasks/list", Map.of()).get("result").get("tasks");
        var found = false;
        for (var task : listed) {
            found |= taskId.equals(task.get("taskId").stringValue());
        }
        assertTrue(found, "the owner lists its task: " + listed);
        assertEquals(taskId, session(owner, "tasks/get", Map.of("taskId", taskId))
                .get("result").get("taskId").stringValue());
        var cancel = session(owner, "tasks/cancel", Map.of("taskId", taskId));
        assertEquals("cancelled", cancel.get("result").get("status").stringValue(), "owner cancels: " + cancel);
        var result = session(owner, "tasks/result", Map.of("taskId", taskId)).get("result");
        assertNotNull(result, "the cancelled task's result settles for its owner");
        assertTrue(result.get("isError").asBoolean());
    }

    // ── Clients and requests ─────────────────────────────────────────────

    private static McpSession initializedSession() {
        var session = new McpSession();
        session.markInitialized();
        return session;
    }

    /**
     * A client request: its MCP session (or none), the container principal
     * ({@code getUserPrincipal()}) and the principal Atmosphere's
     * authentication published ({@link FrameworkConfig#AUTH_PRINCIPAL}).
     */
    private static AtmosphereResource client(McpSession session, String containerPrincipal,
                                             String authPrincipal) {
        var attributes = new HashMap<String, Object>();
        if (session != null) {
            attributes.put(McpSession.ATTRIBUTE_KEY, session);
        }
        if (authPrincipal != null) {
            attributes.put(FrameworkConfig.AUTH_PRINCIPAL, (Principal) () -> authPrincipal);
        }
        var request = mock(AtmosphereRequest.class);
        when(request.getAttribute(anyString())).thenAnswer(inv -> attributes.get(inv.<String>getArgument(0)));
        doAnswer(inv -> attributes.put(inv.getArgument(0), inv.getArgument(1)))
                .when(request).setAttribute(anyString(), any());
        if (containerPrincipal != null) {
            when(request.getUserPrincipal()).thenReturn(() -> containerPrincipal);
        }
        var resource = mock(AtmosphereResource.class);
        when(resource.getRequest()).thenReturn(request);
        when(resource.uuid()).thenReturn(UUID.randomUUID().toString());
        return resource;
    }

    private String createSessionTask(AtmosphereResource caller, String tool) throws Exception {
        var created = session(caller, "tools/call", Map.of("name", tool, "task", Map.of()));
        assertNotNull(created.get("result"), "task created: " + created);
        return created.get("result").get("task").get("taskId").stringValue();
    }

    private String createStatelessTask(AtmosphereResource caller) throws Exception {
        var created = stateless(caller, "tools/call", Map.of("name", "confirm"));
        assertNotNull(created.get("result"), "task created: " + created);
        assertEquals("task", created.get("result").get("resultType").stringValue());
        return created.get("result").get("taskId").stringValue();
    }

    private JsonNode pollStateless(AtmosphereResource caller, String taskId, String status) throws Exception {
        for (int i = 0; i < 250; i++) {
            var node = stateless(caller, "tasks/get", Map.of("taskId", taskId));
            if (node.get("result") != null && status.equals(node.get("result").get("status").stringValue())) {
                return node;
            }
            Thread.sleep(20);
        }
        fail("task " + taskId + " never reached " + status);
        return null;
    }

    private JsonNode session(AtmosphereResource caller, String method, Map<String, Object> params)
            throws Exception {
        var request = Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params);
        return MAPPER.readTree(handler.handleMessage(caller, MAPPER.writeValueAsString(request)));
    }

    private JsonNode stateless(AtmosphereResource caller, String method, Map<String, Object> params)
            throws Exception {
        var withMeta = new HashMap<String, Object>(params);
        withMeta.put("_meta", Map.of(
                "io.modelcontextprotocol/protocolVersion", "2026-07-28",
                "io.modelcontextprotocol/clientInfo", Map.of("name", "c", "version", "1"),
                "io.modelcontextprotocol/clientCapabilities",
                Map.of("extensions", Map.of("io.modelcontextprotocol/tasks", Map.of()))));
        return session(caller, method, withMeta);
    }
}
