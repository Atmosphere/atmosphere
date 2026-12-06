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
package org.atmosphere.coordinator.processor;

import org.atmosphere.a2a.runtime.A2aHandler;
import org.atmosphere.agent.annotation.Agent;
import org.atmosphere.agent.annotation.ProtocolSurface;
import org.atmosphere.agui.runtime.AgUiHandler;
import org.atmosphere.agui.runtime.RunContext;
import org.atmosphere.ai.AiEnvironment;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.llm.ChatCompletionRequest;
import org.atmosphere.ai.llm.LlmClient;
import org.atmosphere.coordinator.annotation.AgentRef;
import org.atmosphere.coordinator.annotation.Coordinator;
import org.atmosphere.coordinator.annotation.Fleet;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code @Coordinator}'s {@code responseAs} reaches its A2A and AG-UI
 * surfaces only when {@code responseAsOn} lists them, as for an
 * {@code @Agent}: a listed surface asks the model for the type and hands its
 * client the parsed object, an unlisted one keeps answering with text. The
 * coordinator serves no OpenAI-compatible surface, so listing it is refused.
 */
class CoordinatorResponseAsSurfacesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PLAN_JSON = "{\"goal\":\"ship\",\"steps\":3}";

    public record Plan(String goal, int steps) {
    }

    @Agent(name = "typed-surfaces-worker")
    public static class Worker {
    }

    @Coordinator(name = "typed-planner", responseAs = Plan.class,
            responseAsOn = {ProtocolSurface.A2A, ProtocolSurface.AG_UI})
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class TypedCoordinator {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.stream(message);
        }
    }

    @Coordinator(name = "text-planner", responseAs = Plan.class)
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class TextCoordinator {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.stream(message);
        }
    }

    @Coordinator(name = "untyped-planner", responseAsOn = ProtocolSurface.AG_UI)
    @Fleet(@AgentRef(type = Worker.class))
    public static class SurfacesWithoutType {
    }

    @Coordinator(name = "openai-planner", responseAs = Plan.class, responseAsOn = ProtocolSurface.OPENAI)
    @Fleet(@AgentRef(type = Worker.class))
    public static class OpenAiSurface {
    }

    private final StructureClient client = new StructureClient();
    private AtmosphereFramework framework;

    @BeforeEach
    void setUp() {
        framework = new AtmosphereFramework();
        framework.init();
        var environment = AiEnvironment.of(framework.getAtmosphereConfig());
        environment.configure("remote", "test-model", "test-key", "http://127.0.0.1:9/v1");
        environment.installClient(client);
    }

    @AfterEach
    void tearDown() {
        framework.destroy();
    }

    @Test
    void aListedA2aSurfaceAnswersWithTheTypeAsADataPart() throws Exception {
        register(TypedCoordinator.class);

        var response = sendA2a("typed-planner");

        assertEquals(1, client.structured.get(), "the A2A turn asks the model for the type");
        var data = MAPPER.readTree(response).get("result").get("task").get("artifacts").findValue("data");
        assertTrue(data != null, () -> "the parsed object is a data part: " + response);
        assertEquals("ship", data.get("goal").stringValue());
        assertEquals(3, data.get("steps").asInt());
    }

    @Test
    void anUnlistedA2aSurfaceKeepsAnsweringWithText() throws Exception {
        register(TextCoordinator.class);

        var response = sendA2a("text-planner");

        assertEquals(0, client.structured.get(), "the A2A turn does not ask for the type");
        assertTrue(response.contains("a plain answer"), response);
        assertNull(MAPPER.readTree(response).get("result").findValue("data"), response);
    }

    @Test
    void aListedAgUiSurfaceEmitsTheParsedObject() throws Exception {
        register(TypedCoordinator.class);

        var session = runAgUi("typed-planner");

        assertNull(session.error, () -> "the AG-UI turn failed: " + session.error);
        assertEquals(1, client.structured.get(), "the AG-UI turn asks the model for the type");
        var entity = session.events.stream()
                .filter(AiEvent.EntityComplete.class::isInstance)
                .map(AiEvent.EntityComplete.class::cast)
                .findFirst().orElseThrow(() -> new AssertionError("no entity: " + session.events));
        assertEquals(new Plan("ship", 3), entity.entity());
    }

    @Test
    void anUnlistedAgUiSurfaceKeepsAnsweringWithText() throws Exception {
        register(TextCoordinator.class);

        var session = runAgUi("text-planner");

        assertNull(session.error, () -> "the AG-UI turn failed: " + session.error);
        assertEquals(0, client.structured.get(), "the AG-UI turn does not ask for the type");
        assertEquals("a plain answer", session.sent.toString());
        assertFalse(session.events.stream().anyMatch(AiEvent.EntityComplete.class::isInstance));
    }

    @Test
    void listingASurfaceWithoutAResponseTypeFailsTheRegistration() {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> register(SurfacesWithoutType.class));
        assertTrue(failure.getMessage().contains("untyped-planner"), failure.getMessage());
        assertTrue(failure.getMessage().contains("responseAs"), failure.getMessage());
    }

    @Test
    void listingTheOpenAiSurfaceACoordinatorDoesNotServeFailsTheRegistration() {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> register(OpenAiSurface.class));
        assertTrue(failure.getMessage().contains("openai-planner"), failure.getMessage());
        assertTrue(failure.getMessage().contains("OPENAI"), failure.getMessage());
    }

    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    private void register(Class<?> coordinator) {
        new CoordinatorProcessor().handle(framework, (Class) coordinator);
    }

    private String sendA2a(String coordinator) throws Exception {
        var a2a = assertInstanceOf(A2aHandler.class, handler("/atmosphere/agent/" + coordinator + "/a2a"));
        return a2a.dispatchLocal("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m\",\"role\":\"ROLE_USER\","
                + "\"parts\":[{\"text\":\"plan the release\"}]}}}");
    }

    private RecordingSession runAgUi(String coordinator) throws Exception {
        var agUi = assertInstanceOf(AgUiHandler.class, handler("/atmosphere/agent/" + coordinator + "/agui"));
        var pipeline = AgUiHandler.class.getDeclaredField("pipeline");
        pipeline.setAccessible(true);
        var context = new RunContext("thread-1", "run-1",
                List.of(Map.<String, Object>of("role", "user", "content", "plan the release")),
                Map.of(), Map.of(), List.of());
        var session = new RecordingSession((AiPipeline) pipeline.get(agUi), context);
        var endpoint = AgUiHandler.class.getDeclaredField("endpoint");
        endpoint.setAccessible(true);
        var action = AgUiHandler.class.getDeclaredField("actionMethod");
        action.setAccessible(true);
        ((Method) action.get(agUi)).invoke(endpoint.get(agUi), context, session);
        return session;
    }

    private AtmosphereHandler handler(String path) {
        var wrapper = framework.getAtmosphereHandlers().get(path);
        assertTrue(wrapper != null, () -> path + " not registered: " + framework.getAtmosphereHandlers().keySet());
        return wrapper.atmosphereHandler();
    }

    /**
     * Answers with the plan's JSON when the request asks for a structure
     * (a JSON mode, a schema, or schema instructions naming its fields), and
     * with prose otherwise; counts both.
     */
    private static final class StructureClient implements LlmClient {
        final AtomicInteger structured = new AtomicInteger();
        final AtomicInteger plain = new AtomicInteger();

        @Override
        public void streamChatCompletion(ChatCompletionRequest request, StreamingSession session) {
            var asksForStructure = request.jsonMode() || request.jsonSchema() != null
                    || request.messages().stream().anyMatch(m -> "system".equals(m.role())
                            && m.content() != null && m.content().contains("\"steps\""));
            if (asksForStructure) {
                structured.incrementAndGet();
                session.send(PLAN_JSON);
            } else {
                plain.incrementAndGet();
                session.send("a plain answer");
            }
            session.complete();
        }
    }

    /** An AG-UI wire session: its {@code stream} runs the turn through the handler's pipeline. */
    private static final class RecordingSession implements StreamingSession {
        private final AiPipeline pipeline;
        private final RunContext context;
        final StringBuilder sent = new StringBuilder();
        final List<AiEvent> events = new CopyOnWriteArrayList<>();
        volatile Throwable error;
        volatile boolean closed;

        RecordingSession(AiPipeline pipeline, RunContext context) {
            this.pipeline = pipeline;
            this.context = context;
        }

        @Override
        public void stream(String message) {
            AgUiHandler.streamThroughPipeline(pipeline, context, message, this, Map.of());
        }

        @Override public String sessionId() { return "thread-1"; }
        @Override public void send(String text) { sent.append(text); }
        @Override public void sendMetadata(String key, Object value) { }
        @Override public void progress(String message) { }
        @Override public void complete() { closed = true; }
        @Override public void complete(String summary) { closed = true; }
        @Override public void error(Throwable t) { error = t; closed = true; }
        @Override public boolean isClosed() { return closed; }

        @Override
        public void emit(AiEvent event) {
            events.add(event);
            StreamingSession.super.emit(event);
        }
    }
}
