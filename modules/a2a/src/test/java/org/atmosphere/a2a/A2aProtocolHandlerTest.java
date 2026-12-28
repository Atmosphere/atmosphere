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
package org.atmosphere.a2a;

import tools.jackson.databind.ObjectMapper;
import org.atmosphere.a2a.annotation.AgentSkill;
import org.atmosphere.a2a.annotation.AgentSkillHandler;
import org.atmosphere.a2a.annotation.AgentSkillParam;
import org.atmosphere.a2a.registry.A2aRegistry;
import org.atmosphere.a2a.runtime.A2aProtocolHandler;
import org.atmosphere.a2a.runtime.A2aStreamSink;
import org.atmosphere.a2a.runtime.TaskContext;
import org.atmosphere.a2a.runtime.TaskManager;
import org.atmosphere.a2a.types.Artifact;
import org.atmosphere.a2a.types.Task;
import org.atmosphere.a2a.types.TaskState;
import org.atmosphere.protocol.JsonRpc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests for {@link A2aProtocolHandler} dispatch — exercises both v1.0.0
 * PascalCase method names and the pre-1.0 slash-style aliases (which should be
 * canonicalized to the same handlers).
 */
class A2aProtocolHandlerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private A2aProtocolHandler handler;
    private TaskManager taskManager;

    static class TestAgent {
        @AgentSkill(id = "greet", name = "Greet", description = "Greet someone")
        @AgentSkillHandler
        public void greet(TaskContext task, @AgentSkillParam(name = "name") String name) {
            task.updateStatus(TaskState.WORKING, "Greeting...");
            task.addArtifact(Artifact.text("Hello, " + name + "!"));
            task.complete("Greeted " + name);
        }
    }

    @BeforeEach
    void setUp() {
        var registry = new A2aRegistry();
        registry.scan(new TestAgent());
        taskManager = new TaskManager();
        var card = registry.buildAgentCard("test-agent", "Test", "1.0", "/a2a");
        handler = new A2aProtocolHandler(registry, taskManager, card, card);
    }

    @AfterEach
    void tearDown() {
        taskManager.shutdown();
    }

    /** Parameter-shaped skill — fails without a valid structured argument. */
    static class TimeOnlyAgent {
        @AgentSkill(id = "get-time", name = "Get Time", description = "Time for a timezone")
        @AgentSkillHandler
        public void getTime(TaskContext task, @AgentSkillParam(name = "timezone") String timezone) {
            if (timezone == null || !timezone.contains("/")) {
                task.fail("Invalid timezone");
                return;
            }
            task.addArtifact(Artifact.text("12:00 in " + timezone));
            task.complete("done");
        }
    }

    /** Conversational skill — the shape free-text chat binds to. */
    static class AskAgent {
        @AgentSkill(id = "ask", name = "Ask", description = "Ask anything")
        @AgentSkillHandler
        public void ask(TaskContext task, @AgentSkillParam(name = "message") String message) {
            task.addArtifact(Artifact.text("You asked: " + message));
            task.complete("answered");
        }
    }

    /**
     * Emits two artifacts then completes, and records how many tokens the SSE
     * sink had already delivered at the midpoint of execution. With live
     * streaming that count is {@code >= 1} (the first frame was forwarded while
     * the skill was still running); with the old buffer-then-replay it would be
     * {@code 0} (nothing forwarded until after the handler returned).
     */
    static class LiveStreamAgent {
        private final java.util.List<String> tokens;
        int tokensSeenMidSkill = -1;

        LiveStreamAgent(java.util.List<String> tokens) {
            this.tokens = tokens;
        }

        @AgentSkill(id = "live", name = "Live", description = "Streams chunks")
        @AgentSkillHandler
        public void live(TaskContext task, @AgentSkillParam(name = "message") String message) {
            task.addArtifact(Artifact.text("first"));
            tokensSeenMidSkill = tokens.size();
            task.addArtifact(Artifact.text("second"));
            task.complete("done");
        }
    }

    /** Answers with JSON text and the parsed object as a data artifact. */
    static class DataAgent {
        @AgentSkill(id = "data", name = "Data", description = "Answers with a data part")
        @AgentSkillHandler
        public void data(TaskContext task, @AgentSkillParam(name = "message") String message) {
            task.addArtifact(Artifact.named("CityInfo", "Structured response",
                    java.util.List.of(org.atmosphere.a2a.types.Part.data(
                            java.util.Map.of("city", "Montreal")))));
            task.complete("{\"city\":\"Montreal\"}");
        }
    }

    /**
     * A client that resubscribes to a task gets its data artifact whole, as a
     * streaming client of the original call and a unary GetTask do; only text
     * parts used to be replayed.
     */
    @Test
    void resubscribingReplaysADataArtifactWhole() throws Exception {
        var registry = new A2aRegistry();
        registry.scan(new DataAgent());
        var tm = new TaskManager();
        try {
            var card = registry.buildAgentCard("data", "Data", "1.0", "/a2a");
            var h = new A2aProtocolHandler(registry, tm, card);
            var sent = mapper.readTree(h.handleMessage(streamRequest("Montreal?")
                    .replace("SendStreamingMessage", "SendMessage")));
            var taskId = sent.get("result").get("task").get("id").stringValue();

            var artifacts = new ArrayList<org.atmosphere.a2a.types.TaskArtifactUpdateEvent>();
            h.handleStreamingMessage("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"SubscribeToTask\","
                    + "\"params\":{\"id\":\"" + taskId + "\"}}", new A2aStreamSink() {
                        @Override
                        public void token(String text) {
                        }

                        @Override
                        public void artifact(org.atmosphere.a2a.types.TaskArtifactUpdateEvent update) {
                            artifacts.add(update);
                        }
                    });

            assertEquals(1, artifacts.size(), "the data artifact is replayed once: " + artifacts);
            assertEquals(taskId, artifacts.getFirst().taskId());
            assertEquals("Montreal", artifacts.getFirst().artifact().parts().getFirst().data().get("city"));
        } finally {
            tm.shutdown();
        }
    }

    /** Always throws — exercises the streaming error-frame path. */
    static class FailingAgent {
        @AgentSkill(id = "boom", name = "Boom", description = "Always fails")
        @AgentSkillHandler
        public void boom(TaskContext task, @AgentSkillParam(name = "message") String message) {
            throw new IllegalStateException("kaboom");
        }
    }

    /** A skill whose handler asks for a role: invoking the method would not check it. */
    static class GuardedAgent {
        static final java.util.concurrent.atomic.AtomicInteger RUNS = new java.util.concurrent.atomic.AtomicInteger();

        @AgentSkill(id = "purge", name = "Purge", description = "Purge the records")
        @AgentSkillHandler
        @org.atmosphere.ai.annotation.Authorize(roles = "admin")
        public void purge(TaskContext task, @AgentSkillParam(name = "message") String message) {
            RUNS.incrementAndGet();
            task.complete("purged");
        }
    }

    /** The same with an approval nobody can give on an A2A call. */
    static class ApprovedAgent {
        @AgentSkill(id = "wipe", name = "Wipe", description = "Wipe the store")
        @AgentSkillHandler
        @org.atmosphere.ai.annotation.RequiresApproval("Wipe everything?")
        public void wipe(TaskContext task, @AgentSkillParam(name = "message") String message) {
            GuardedAgent.RUNS.incrementAndGet();
            task.complete("wiped");
        }
    }

    /**
     * A skill handler that declares {@code @Authorize} or
     * {@code @RequiresApproval} is not invoked for an A2A call, which applies
     * neither: the task fails, on the unary and the streaming path alike.
     */
    @Test
    void aSkillThatDeclaresARoleOrAnApprovalIsNotRun() throws Exception {
        for (var agent : new Object[] {new GuardedAgent(), new ApprovedAgent()}) {
            GuardedAgent.RUNS.set(0);
            var registry = new A2aRegistry();
            registry.scan(agent);
            var id = registry.skills().keySet().iterator().next();
            assertTrue(registry.refusalOf(id).isPresent(), id);
            var tm = new TaskManager();
            try {
                var card = registry.buildAgentCard("guarded", "Guarded", "1.0", "/a2a");
                var guarded = new A2aProtocolHandler(registry, tm, card, card);

                var task = mapper.readTree(guarded.handleMessage(streamRequest("now")
                        .replace("SendStreamingMessage", "SendMessage"))).get("result").get("task");
                assertEquals("TASK_STATE_FAILED", task.get("status").get("state").stringValue(), id);

                var states = new ArrayList<String>();
                guarded.handleStreamingMessage(streamRequest("now"), new A2aStreamSink() {
                    @Override
                    public void token(String text) {
                    }

                    @Override
                    public void status(org.atmosphere.a2a.types.TaskStatusUpdateEvent update) {
                        states.add(String.valueOf(update.status().state()));
                    }
                });
                assertFalse(states.contains(String.valueOf(TaskState.COMPLETED)),
                        id + " must not complete when streamed: " + states);
                assertEquals(0, GuardedAgent.RUNS.get(), "the handler of " + id + " must not run");
            } finally {
                tm.shutdown();
            }
        }
    }

    /** A skill the application registers in code is its own decision: it runs. */
    @Test
    void aSkillRegisteredInCodeIsNotRefused() throws Exception {
        var registry = new A2aRegistry();
        registry.scan(new GuardedAgent());
        var scanned = registry.skill("purge").orElseThrow();
        registry.registerSkill(scanned.id(), scanned.name(), scanned.description(), scanned.tags(),
                scanned.method(), scanned.instance(), scanned.params());

        assertTrue(registry.refusalOf("purge").isEmpty());
    }

    /** A message that names no skill goes to one that can run, not to a refused one registered first. */
    @Test
    void aMessageThatNamesNoSkillSkipsARefusedOne() throws Exception {
        var registry = new A2aRegistry();
        registry.scan(new GuardedAgent());
        registry.scan(new AskAgent());
        var tm = new TaskManager();
        try {
            var card = registry.buildAgentCard("mixed", "Mixed", "1.0", "/a2a");
            var mixed = new A2aProtocolHandler(registry, tm, card, card);
            var task = mapper.readTree(mixed.handleMessage(streamRequest("hello")
                    .replace("SendStreamingMessage", "SendMessage"))).get("result").get("task");
            assertEquals("TASK_STATE_COMPLETED", task.get("status").get("state").stringValue());
        } finally {
            tm.shutdown();
        }
    }

    /**
     * Regression: a no-skillId request (free-text chat from the Atmosphere
     * Console or any generic A2A client) must route to the conversational
     * skill (single String "message" param), not whatever skill happens to
     * register first. Pre-fix, the fallback took the first registry entry —
     * here the parameter-shaped get-time, which fails on free text (the
     * exact empty-reply the a2a-agent sample produced in the Console).
     */
    @Test
    void noSkillIdRoutesToConversationalSkillNotFirstRegistered() throws Exception {
        var registry = new A2aRegistry();
        registry.scan(new TimeOnlyAgent()); // adversarial order: param skill first
        registry.scan(new AskAgent());
        var tm = new TaskManager();
        try {
            var card = registry.buildAgentCard("multi", "Multi", "1.0", "/a2a");
            var multiHandler = new A2aProtocolHandler(registry, tm, card, card);

            // Unary path
            var request = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m1\",\"role\":\"ROLE_USER\","
                    + "\"parts\":[{\"text\":\"weather in Paris?\"}]},"
                    + "\"arguments\":{\"message\":\"weather in Paris?\"}}}";
            var task = mapper.readTree(multiHandler.handleMessage(request))
                    .get("result").get("task");
            assertEquals("TASK_STATE_COMPLETED", task.get("status").get("state").stringValue());
            assertEquals("You asked: weather in Paris?",
                    task.get("artifacts").get(0).get("parts").get(0).get("text").stringValue());

            // Streaming path (Mode Parity: same routing as unary)
            var tokens = new ArrayList<String>();
            var streamReq = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"message/stream\","
                    + "\"params\":{\"message\":{\"messageId\":\"m2\",\"role\":\"user\","
                    + "\"parts\":[{\"type\":\"text\",\"text\":\"weather in Paris?\"}]},"
                    + "\"arguments\":{\"message\":\"weather in Paris?\"}}}";
            multiHandler.handleStreamingMessage(streamReq, tokens::add, () -> { });
            assertEquals(1, tokens.size());
            assertEquals("You asked: weather in Paris?", tokens.get(0));
        } finally {
            tm.shutdown();
        }
    }

    @Test
    void sendMessageReturnsTaskWrappedInResponse() throws Exception {
        var request = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"role\":\"ROLE_USER\","
                + "\"parts\":[{\"text\":\"hello\"}]},\"arguments\":{\"name\":\"World\"}}}";
        var response = handler.handleMessage(request);
        var node = mapper.readTree(response);
        assertEquals("2.0", node.get("jsonrpc").stringValue());
        // SendMessageResponse oneof: result.task
        var task = node.get("result").get("task");
        assertNotNull(task);
        assertEquals("TASK_STATE_COMPLETED",
                task.get("status").get("state").stringValue());
    }

    @Test
    void legacyMessageSendStillWorksViaAlias() throws Exception {
        var request = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"message/send\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"role\":\"user\","
                + "\"parts\":[{\"type\":\"text\",\"text\":\"hello\"}]},"
                + "\"arguments\":{\"name\":\"World\"}}}";
        var response = handler.handleMessage(request);
        var node = mapper.readTree(response);
        assertNotNull(node.get("result").get("task"));
    }

    @Test
    void getTaskHonorsHistoryLength() throws Exception {
        var sendReq = sendRequest(1, "SendMessage", "World");
        var sendResp = handler.handleMessage(sendReq);
        var taskId = mapper.readTree(sendResp).get("result").get("task")
                .get("id").stringValue();

        var getReq = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"GetTask\","
                + "\"params\":{\"id\":\"" + taskId + "\",\"historyLength\":0}}";
        var node = mapper.readTree(handler.handleMessage(getReq));
        assertEquals(taskId, node.get("result").get("id").stringValue());
        assertEquals(0, node.get("result").get("history").size());
    }

    @Test
    void listTasksReturnsPaginatedResponse() throws Exception {
        handler.handleMessage(sendRequestCtx(1, "SendMessage", "Alice", "ctx-list"));
        handler.handleMessage(sendRequestCtx(2, "SendMessage", "Bob", "ctx-list"));

        var req = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ListTasks\","
                + "\"params\":{\"contextId\":\"ctx-list\",\"pageSize\":10}}";
        var node = mapper.readTree(handler.handleMessage(req));
        var result = node.get("result");
        assertTrue(result.get("tasks").isArray());
        assertEquals(2, result.get("totalSize").asInt());
        assertEquals(10, result.get("pageSize").asInt());
    }

    /**
     * A protobuf-based client (the official A2A Java SDK) sends every unset field
     * at its default, so a listing with no status filter arrives with
     * {@code TASK_STATE_UNSPECIFIED}, which means no filter.
     */
    @Test
    void listTasksTreatsAnUnspecifiedStatusAsNoFilter() throws Exception {
        handler.handleMessage(sendRequestCtx(1, "SendMessage", "Alice", "ctx-unspecified"));

        var req = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ListTasks\","
                + "\"params\":{\"tenant\":\"\",\"contextId\":\"ctx-unspecified\","
                + "\"status\":\"TASK_STATE_UNSPECIFIED\",\"pageToken\":\"\","
                + "\"statusTimestampAfter\":\"1970-01-01T00:00:00Z\"}}";
        var result = mapper.readTree(handler.handleMessage(req)).get("result");
        assertEquals(1, result.get("totalSize").asInt(), result.toString());
    }

    /** {@code statusTimestampAfter} keeps only tasks whose status changed after it. */
    @Test
    void listTasksFiltersOnStatusTimestampAfter() throws Exception {
        handler.handleMessage(sendRequestCtx(1, "SendMessage", "Alice", "ctx-after"));

        assertEquals(1, listAfter("1970-01-01T00:00:00Z").get("result").get("totalSize").asInt());
        var future = java.time.Instant.now().plus(java.time.Duration.ofHours(1)).toString();
        assertEquals(0, listAfter(future).get("result").get("totalSize").asInt());

        var invalid = listAfter("yesterday");
        assertEquals(JsonRpc.INVALID_PARAMS, invalid.get("error").get("code").asInt(), invalid.toString());
    }

    private tools.jackson.databind.JsonNode listAfter(String after) throws Exception {
        var req = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ListTasks\","
                + "\"params\":{\"contextId\":\"ctx-after\",\"statusTimestampAfter\":\"" + after + "\"}}";
        return mapper.readTree(handler.handleMessage(req));
    }

    @Test
    void listTasksRespectsPageSize() throws Exception {
        handler.handleMessage(sendRequestCtx(1, "SendMessage", "A", "ctx-page"));
        handler.handleMessage(sendRequestCtx(2, "SendMessage", "B", "ctx-page"));
        handler.handleMessage(sendRequestCtx(3, "SendMessage", "C", "ctx-page"));

        var req = "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ListTasks\","
                + "\"params\":{\"contextId\":\"ctx-page\",\"pageSize\":2}}";
        var node = mapper.readTree(handler.handleMessage(req));
        assertEquals(2, node.get("result").get("tasks").size());
        assertFalse(node.get("result").get("nextPageToken").stringValue().isEmpty());
    }

    @Test
    void listTasksWithoutContextIdIsRejected() throws Exception {
        // IDOR guard: listing across all contexts would leak other callers'
        // request messages and artifact text. A contextId is required.
        handler.handleMessage(sendRequestCtx(1, "SendMessage", "Alice", "ctx-A"));

        var req = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ListTasks\","
                + "\"params\":{\"pageSize\":10}}";
        var node = mapper.readTree(handler.handleMessage(req));
        assertEquals(JsonRpc.INVALID_PARAMS, node.get("error").get("code").asInt(),
                "ListTasks without a contextId must be rejected, not return all tasks");
    }

    @Test
    void listTasksScopedToOwnContextDoesNotLeakOthers() throws Exception {
        handler.handleMessage(sendRequestCtx(1, "SendMessage", "Alice", "ctx-A"));
        handler.handleMessage(sendRequestCtx(2, "SendMessage", "Bob", "ctx-B"));
        handler.handleMessage(sendRequestCtx(3, "SendMessage", "Carol", "ctx-B"));

        var req = "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ListTasks\","
                + "\"params\":{\"contextId\":\"ctx-A\",\"pageSize\":10}}";
        var node = mapper.readTree(handler.handleMessage(req));
        assertEquals(1, node.get("result").get("totalSize").asInt(),
                "ListTasks must return only the requested context's tasks");
    }

    @Test
    void cancelTaskOnUnknownReturnsTaskNotFoundError() throws Exception {
        var req = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"CancelTask\","
                + "\"params\":{\"id\":\"nosuch\"}}";
        var node = mapper.readTree(handler.handleMessage(req));
        assertEquals(A2aProtocolHandler.ERROR_TASK_NOT_FOUND,
                node.get("error").get("code").asInt());
    }

    @Test
    void subscribeToTaskOnTerminalReturnsUnsupportedOperation() throws Exception {
        var sendResp = handler.handleMessage(sendRequest(1, "SendMessage", "X"));
        var taskId = mapper.readTree(sendResp).get("result").get("task")
                .get("id").stringValue();
        // greet skill completes the task; SubscribeToTask on a terminal task → -32004
        var req = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"SubscribeToTask\","
                + "\"params\":{\"id\":\"" + taskId + "\"}}";
        var node = mapper.readTree(handler.handleMessage(req));
        assertEquals(A2aProtocolHandler.ERROR_UNSUPPORTED_OPERATION,
                node.get("error").get("code").asInt());
    }

    @Test
    void getExtendedAgentCardReturnsConfiguredCard() throws Exception {
        var req = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"GetExtendedAgentCard\"}";
        var node = mapper.readTree(handler.handleMessage(req));
        assertEquals("test-agent", node.get("result").get("name").stringValue());
    }

    @Test
    void getExtendedAgentCardFallsBackToPublicCard() throws Exception {
        var registry = new A2aRegistry();
        registry.scan(new TestAgent());
        var bare = new A2aProtocolHandler(registry, new TaskManager(),
                registry.buildAgentCard("a", "b", "1.0", "/a2a"));
        var req = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"GetExtendedAgentCard\"}";
        var node = mapper.readTree(bare.handleMessage(req));
        assertEquals("a", node.get("result").get("name").stringValue());
    }

    @Test
    void pushNotificationMethodsReturnNotSupported() throws Exception {
        var req = "{\"jsonrpc\":\"2.0\",\"id\":1,"
                + "\"method\":\"CreateTaskPushNotificationConfig\","
                + "\"params\":{\"taskId\":\"t1\",\"url\":\"https://hook\"}}";
        var node = mapper.readTree(handler.handleMessage(req));
        assertEquals(A2aProtocolHandler.ERROR_PUSH_NOT_SUPPORTED,
                node.get("error").get("code").asInt());
    }

    @Test
    void unknownMethodReturnsMethodNotFound() throws Exception {
        var req = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"UnknownMethod\"}";
        var node = mapper.readTree(handler.handleMessage(req));
        assertEquals(JsonRpc.METHOD_NOT_FOUND, node.get("error").get("code").asInt());
    }

    @Test
    void invalidJsonReturnsParseError() throws Exception {
        var node = mapper.readTree(handler.handleMessage("{not json"));
        assertEquals(JsonRpc.PARSE_ERROR, node.get("error").get("code").asInt());
    }

    @Test
    void streamingMessageProducesTokens() {
        var tokens = new ArrayList<String>();
        var completed = new boolean[]{false};
        handler.handleStreamingMessage(sendRequest(1, "SendStreamingMessage", "Bob"),
                tokens::add, () -> completed[0] = true);
        assertFalse(tokens.isEmpty());
        assertTrue(completed[0]);
    }

    @Test
    void streamingMessageWithNoParamsCompletesExactlyOnce() {
        var count = new int[]{0};
        handler.handleStreamingMessage(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendStreamingMessage\"}",
                t -> {}, () -> count[0]++);
        assertEquals(1, count[0]);
    }

    /**
     * Regression: streaming must forward tokens live as the skill produces them,
     * not buffer everything and replay after completion. The skill records how
     * many frames were already delivered at its midpoint — {@code >= 1} proves
     * live streaming.
     */
    @Test
    void streamingForwardsTokensLiveDuringExecutionNotBufferedReplay() {
        var tokens = new ArrayList<String>();
        var agent = new LiveStreamAgent(tokens);
        var registry = new A2aRegistry();
        registry.scan(agent);
        var tm = new TaskManager();
        try {
            var card = registry.buildAgentCard("live", "Live", "1.0", "/a2a");
            var h = new A2aProtocolHandler(registry, tm, card);
            var completed = new boolean[]{false};
            h.handleStreamingMessage(streamRequest("hi"), tokens::add, () -> completed[0] = true);

            assertTrue(agent.tokensSeenMidSkill >= 1,
                    "expected >=1 frame forwarded live before the skill completed, got "
                            + agent.tokensSeenMidSkill);
            assertEquals(java.util.List.of("first", "second"), tokens);
            assertTrue(completed[0]);
        } finally {
            tm.shutdown();
        }
    }

    /**
     * Regression: a failing skill must emit a proper error frame (via the
     * {@code onError} sink the SSE writer turns into a JSON-RPC error envelope),
     * not a silent completion. The terminal path still runs {@code onComplete}.
     */
    @Test
    void failingSkillEmitsErrorFrameNotSilentDone() {
        var registry = new A2aRegistry();
        registry.scan(new FailingAgent());
        var tm = new TaskManager();
        try {
            var card = registry.buildAgentCard("boom", "Boom", "1.0", "/a2a");
            var h = new A2aProtocolHandler(registry, tm, card);
            var tokens = new ArrayList<String>();
            var errors = new ArrayList<String>();
            var completed = new boolean[]{false};

            h.handleStreamingMessage(streamRequest("hi"), tokens::add, errors::add,
                    () -> completed[0] = true);

            assertEquals(1, errors.size(), "a failing skill must emit exactly one error frame");
            assertTrue(errors.get(0).contains("kaboom"),
                    "error frame must carry the failure cause, got: " + errors.get(0));
            assertTrue(tokens.isEmpty(), "a failing skill must not emit a content frame");
            assertTrue(completed[0], "terminal path must still complete after an error");
        } finally {
            tm.shutdown();
        }
    }

    /**
     * Regression: resubscribe (SubscribeToTask over SSE) must replay the task's
     * recorded artifact events, not spawn a new task with an empty message.
     */
    @Test
    void resubscribeReplaysRecordedArtifactEvents() throws Exception {
        // greet adds one artifact "Hello, Ada!" and completes the task.
        var sendResp = handler.handleMessage(sendRequest(1, "SendMessage", "Ada"));
        var taskId = mapper.readTree(sendResp).get("result").get("task")
                .get("id").stringValue();

        var replayed = new ArrayList<String>();
        var completed = new boolean[]{false};
        var req = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"SubscribeToTask\","
                + "\"params\":{\"id\":\"" + taskId + "\"}}";
        handler.handleStreamingMessage(req, replayed::add, () -> completed[0] = true);

        assertFalse(replayed.isEmpty(), "resubscribe must replay >=1 recorded event");
        assertEquals("Hello, Ada!", replayed.get(0));
        assertTrue(completed[0]);
    }

    /** Resubscribe to an unknown task surfaces an error frame, not a new task. */
    @Test
    void resubscribeUnknownTaskEmitsErrorFrame() {
        var errors = new ArrayList<String>();
        var completed = new boolean[]{false};
        var req = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"SubscribeToTask\","
                + "\"params\":{\"id\":\"nosuch\"}}";
        handler.handleStreamingMessage(req, t -> {}, errors::add, () -> completed[0] = true);

        assertEquals(1, errors.size());
        assertTrue(errors.get(0).contains("nosuch"));
        assertTrue(completed[0]);
    }

    /**
     * A2A v1.0 encodes an unset {@code contextId} as an empty string, which a
     * protobuf-based client (the official A2A Java SDK) reads back as absent; a
     * task must always carry a context, so a blank one is generated like a
     * missing one.
     */
    @Test
    void aBlankContextIdIsGeneratedNotEchoed() throws Exception {
        var request = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"contextId\":\"\","
                + "\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"hi\"}]},"
                + "\"arguments\":{\"name\":\"World\"}}}";
        var task = mapper.readTree(handler.handleMessage(request)).get("result").get("task");
        assertFalse(task.get("contextId").stringValue().isBlank(), task.toString());
    }

    /** The streaming send keeps the message's context exactly as the unary send does. */
    @Test
    void aStreamingSendKeepsTheMessageContextId() {
        var request = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendStreamingMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"contextId\":\"ctx-stream\","
                + "\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"hi\"}]},"
                + "\"arguments\":{\"name\":\"World\"}}}";
        assertEquals("ctx-stream", streamedTask(request).contextId());
    }

    @Test
    void aStreamingSendWithABlankContextIdGeneratesOne() {
        var request = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendStreamingMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m1\",\"contextId\":\"\","
                + "\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"hi\"}]},"
                + "\"arguments\":{\"name\":\"World\"}}}";
        var contextId = streamedTask(request).contextId();
        assertNotNull(contextId);
        assertFalse(contextId.isBlank());
    }

    private Task streamedTask(String request) {
        var first = new AtomicReference<Task>();
        handler.handleStreamingMessage(request, new A2aStreamSink() {
            @Override
            public void task(Task task) {
                first.compareAndSet(null, task);
            }

            @Override
            public void token(String text) {
            }
        });
        assertNotNull(first.get(), "the stream must begin with the task");
        return first.get();
    }

    private String streamRequest(String text) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendStreamingMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m\",\"role\":\"user\","
                + "\"parts\":[{\"text\":\"" + text + "\"}]}}}";
    }

    private String sendRequest(int id, String method, String name) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\","
                + "\"params\":{\"message\":{\"messageId\":\"m\",\"role\":\"ROLE_USER\","
                + "\"parts\":[{\"text\":\"hi\"}]},\"arguments\":{\"name\":\"" + name + "\"}}}";
    }

    private String sendRequestCtx(int id, String method, String name, String contextId) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\","
                + "\"params\":{\"contextId\":\"" + contextId + "\","
                + "\"message\":{\"messageId\":\"m\",\"role\":\"ROLE_USER\","
                + "\"parts\":[{\"text\":\"hi\"}]},\"arguments\":{\"name\":\"" + name + "\"}}}";
    }
}
