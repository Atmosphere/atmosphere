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
import org.atmosphere.ai.openai.OpenAiServing;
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
 * An {@code @Agent}'s {@code responseAs} reaches its A2A, AG-UI and
 * OpenAI-compatible surfaces only when {@code responseAsOn} lists them: a
 * listed surface asks the model for the type and hands its client the parsed
 * object, an unlisted one keeps answering with text.
 */
class AgentResponseAsSurfacesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CITY_JSON = "{\"city\":\"Montreal\",\"population\":1762949}";

    public record CityInfo(String city, int population) {
    }

    @Agent(name = "typed-cities", description = "Answers with city facts",
            responseAs = CityInfo.class,
            responseAsOn = {ProtocolSurface.A2A, ProtocolSurface.AG_UI, ProtocolSurface.OPENAI})
    @AgentScope(unrestricted = true, justification = "Test agent")
    public static class TypedAgent {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.stream(message);
        }
    }

    @Agent(name = "text-cities", description = "Answers with city facts",
            responseAs = CityInfo.class)
    @AgentScope(unrestricted = true, justification = "Test agent")
    public static class TextAgent {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.stream(message);
        }
    }

    @Agent(name = "untyped-cities", responseAsOn = ProtocolSurface.A2A)
    public static class SurfacesWithoutType {
    }

    @Agent(name = "untyped-headless", headless = true, responseAsOn = ProtocolSurface.A2A)
    public static class HeadlessSurfacesWithoutType {
    }

    private final StructureClient client = new StructureClient();
    private AtmosphereFramework framework;

    @BeforeEach
    void setUp() {
        framework = new AtmosphereFramework();
        framework.addInitParameter(OpenAiServing.ENABLED_PARAM, "true");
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
        register(TypedAgent.class);

        var response = sendA2a("typed-cities");

        assertEquals(1, client.structured.get(), "the A2A turn asks the model for the type");
        var task = MAPPER.readTree(response).get("result").get("task");
        var data = task.get("artifacts").findValue("data");
        assertTrue(data != null, () -> "the parsed object is a data part: " + response);
        assertEquals("Montreal", data.get("city").stringValue());
        assertEquals(1762949, data.get("population").asInt());
        var metadata = task.get("metadata");
        assertTrue(metadata == null || !metadata.has("event.entity-start"),
                () -> "the schema prompt is not task metadata: " + metadata);
    }

    @Test
    void anUnlistedA2aSurfaceKeepsAnsweringWithText() throws Exception {
        register(TextAgent.class);

        var response = sendA2a("text-cities");

        assertEquals(0, client.structured.get(), "the A2A turn does not ask for the type");
        assertEquals(1, client.plain.get());
        assertTrue(response.contains("a plain answer"), response);
        assertNull(MAPPER.readTree(response).get("result").findValue("data"), response);
    }

    @Test
    void aListedAgUiSurfaceEmitsTheParsedObject() throws Exception {
        register(TypedAgent.class);

        var session = runAgUi("typed-cities");

        assertNull(session.error, () -> "the AG-UI turn failed: " + session.error);
        assertEquals(1, client.structured.get(), "the AG-UI turn asks the model for the type");
        var entity = session.events.stream()
                .filter(AiEvent.EntityComplete.class::isInstance)
                .map(AiEvent.EntityComplete.class::cast)
                .findFirst().orElseThrow(() -> new AssertionError("no entity: " + session.events));
        assertEquals(new CityInfo("Montreal", 1762949), entity.entity());
    }

    @Test
    void anUnlistedAgUiSurfaceKeepsAnsweringWithText() throws Exception {
        register(TextAgent.class);

        var session = runAgUi("text-cities");

        assertNull(session.error, () -> "the AG-UI turn failed: " + session.error);
        assertEquals(0, client.structured.get(), "the AG-UI turn does not ask for the type");
        assertEquals("a plain answer", session.sent.toString());
        assertFalse(session.events.stream().anyMatch(AiEvent.EntityComplete.class::isInstance));
    }

    @Test
    void theOpenAiSurfaceIsBoundWithTheTypeOnlyWhenListed() throws Exception {
        register(TypedAgent.class);
        register(TextAgent.class);

        assertEquals(CityInfo.class, openAiResponseType("typed-cities"));
        assertNull(openAiResponseType("text-cities"));
    }

    @Test
    void listingASurfaceWithoutAResponseTypeFailsTheRegistration() {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> register(SurfacesWithoutType.class));
        assertTrue(failure.getMessage().contains("untyped-cities"), failure.getMessage());
        assertTrue(failure.getMessage().contains("responseAs"), failure.getMessage());
    }

    @Test
    void aHeadlessAgentListingASurfaceWithoutAResponseTypeFailsTheRegistrationToo() {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> register(HeadlessSurfacesWithoutType.class));
        assertTrue(failure.getMessage().contains("untyped-headless"), failure.getMessage());
    }

    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    private void register(Class<?> agent) {
        new AgentProcessor().handle(framework, (Class) agent);
    }

    private String sendA2a(String agent) throws Exception {
        var a2a = assertInstanceOf(A2aHandler.class, handler("/atmosphere/agent/" + agent + "/a2a"));
        return a2a.dispatchLocal("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendMessage\","
                + "\"params\":{\"message\":{\"messageId\":\"m\",\"role\":\"ROLE_USER\","
                + "\"parts\":[{\"text\":\"Montreal?\"}]}}}");
    }

    private RecordingSession runAgUi(String agent) throws Exception {
        var agUi = assertInstanceOf(AgUiHandler.class, handler("/atmosphere/agent/" + agent + "/agui"));
        var pipeline = AgUiHandler.class.getDeclaredField("pipeline");
        pipeline.setAccessible(true);
        var context = new RunContext("thread-1", "run-1",
                List.of(Map.<String, Object>of("role", "user", "content", "Montreal?")),
                Map.of(), Map.of(), List.of());
        var session = new RecordingSession((AiPipeline) pipeline.get(agUi), context);
        var endpoint = AgUiHandler.class.getDeclaredField("endpoint");
        endpoint.setAccessible(true);
        var action = AgUiHandler.class.getDeclaredField("actionMethod");
        action.setAccessible(true);
        ((Method) action.get(agUi)).invoke(endpoint.get(agUi), context, session);
        return session;
    }

    /** The response type the OpenAI-compatible endpoint bound for {@code agent}. */
    private Object openAiResponseType(String agent) throws Exception {
        var openAi = handler(OpenAiServing.CHAT_COMPLETIONS_PATH);
        var agents = openAi.getClass().getDeclaredField("agents");
        agents.setAccessible(true);
        var binding = ((Map<?, ?>) agents.get(openAi)).get(agent);
        assertTrue(binding != null, () -> agent + " is not served");
        var responseType = binding.getClass().getDeclaredMethod("responseType");
        responseType.setAccessible(true);
        return responseType.invoke(binding);
    }

    private AtmosphereHandler handler(String path) {
        var wrapper = framework.getAtmosphereHandlers().get(path);
        assertTrue(wrapper != null, () -> path + " not registered: " + framework.getAtmosphereHandlers().keySet());
        return wrapper.atmosphereHandler();
    }

    /**
     * Answers with the city's JSON when the request asks for a structure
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
                            && m.content() != null && m.content().contains("population"));
            if (asksForStructure) {
                structured.incrementAndGet();
                session.send(CITY_JSON);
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
