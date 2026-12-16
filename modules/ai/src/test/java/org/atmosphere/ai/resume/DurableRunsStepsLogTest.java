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
package org.atmosphere.ai.resume;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiInterceptor;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.TurnScoped;
import org.atmosphere.ai.llm.BuiltInAgentRuntime;
import org.atmosphere.ai.processor.AiEndpointHandler;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An application logs, once it started, the steps its durable runs can record,
 * per endpoint, as its endpoints wired them (Correctness Invariant #5): LLM rounds
 * only on a BuiltIn endpoint, agent calls only where the {@code @Prompt}
 * method receives a turn-scoped injectable that records them, and nothing when
 * durable runs are off.
 */
class DurableRunsStepsLogTest {

    private final ch.qos.logback.classic.Logger logger =
            (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DurableRuns.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final List<AtmosphereFramework> frameworks = new java.util.ArrayList<>();

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
        frameworks.forEach(AtmosphereFramework::destroy);
    }

    @Test
    void aStartedApplicationLogsTheStepsEachEndpointRecordsOnce() throws Exception {
        var config = startedApplication();
        deploy(config, "/builtin", new BuiltInAgentRuntime(), Map.of(), "onPrompt");
        deploy(config, "/stub", new StubRuntime(), Map.of(), "onPrompt");
        deploy(config, "/fleet", new StubRuntime(), Map.of(Fleet.class, new Fleet()), "onFleetPrompt");
        deploy(config, "/tools-only", new StubRuntime(), Map.of(Fleet.class, new Fleet()), "onPrompt");
        deploy(config, "/scoped", new StubRuntime(), Map.of(Fleet.class, new Fleet()), "onScopedPrompt");
        deploy(config, "/memory", new StubRuntime(), Map.of(), "onPrompt",
                new org.atmosphere.ai.InMemoryConversationMemory());

        DurableRuns.of(config).install(enabledSpine());
        DurableRuns.of(config).install(enabledSpine());

        var lines = lines();
        assertEquals(1, lines.size(), "logged once: " + lines);
        var line = lines.get(0);
        assertTrue(line.contains("journal in-memory, in-memory, not crash-durable"), line);
        assertTrue(line.contains("steps each endpoint can record {"),
                "the steps listed are those an endpoint can record, not those it did: " + line);
        assertTrue(line.contains("/builtin=[RUN_INPUT, PROMPT_INPUT, LLM_ROUND, TOOL_CALL, APPROVAL, MODEL_TURN]"),
                line);
        assertTrue(line.contains("/stub=[PROMPT_INPUT, TOOL_CALL, APPROVAL, MODEL_TURN]"), line);
        assertTrue(line.contains("/fleet=[PROMPT_INPUT, TOOL_CALL, APPROVAL, AGENT_CALL, MODEL_TURN]"), line);
        assertTrue(line.contains("/tools-only=[PROMPT_INPUT, TOOL_CALL, APPROVAL, MODEL_TURN]"),
                "a fleet the @Prompt method does not receive records nothing: " + line);
        assertTrue(line.contains("/scoped=[PROMPT_INPUT, TOOL_CALL, APPROVAL, AGENT_CALL, MODEL_TURN]"),
                "a fleet received under a supertype records its calls: " + line);
        assertTrue(line.contains("/memory=[PROMPT_INPUT, TOOL_CALL, APPROVAL, MODEL_TURN, MEMORY_WRITE]"),
                "an endpoint with a conversation memory records its writes: " + line);
    }

    @Test
    void anEndpointDeployedAfterTheStartupLineIsLoggedOnItsOwn() throws Exception {
        var config = startedApplication();
        DurableRuns.of(config).install(enabledSpine());
        assertEquals(1, lines().size());

        deploy(config, "/late", new StubRuntime(), Map.of(), "onPrompt");

        var late = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("Durable runs: endpoint")).toList();
        assertEquals(List.of("Durable runs: endpoint /late can record [PROMPT_INPUT, TOOL_CALL, APPROVAL, MODEL_TURN]"),
                late);
        assertEquals(1, lines().size(), "the startup line is not repeated");
    }

    @Test
    void nothingIsLoggedWhileDurableRunsAreOff() throws Exception {
        var config = startedApplication();
        deploy(config, "/stub", new StubRuntime(), Map.of(), "onPrompt");

        DurableRuns.of(config).install(new DurableRunSpine(new InMemoryEffectJournal(),
                DurableRunConfig.disabled(), "node"));

        assertTrue(lines().isEmpty(), lines().toString());
    }

    @Test
    void aSpineInstalledBeforeTheApplicationStartedIsReportedWhenItStarts() throws Exception {
        var framework = new StartableFramework();
        frameworks.add(framework);
        var config = framework.getAtmosphereConfig();
        DurableRuns.of(config).install(enabledSpine());
        deploy(config, "/stub", new StubRuntime(), Map.of(), "onPrompt");
        assertTrue(lines().isEmpty(), "not before the application started");

        framework.started();

        assertEquals(1, lines().size(), lines().toString());
        assertTrue(lines().get(0).contains("/stub=[PROMPT_INPUT, TOOL_CALL, APPROVAL, MODEL_TURN]"), lines().get(0));
    }

    private List<String> lines() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("Durable runs on")).toList();
    }

    private org.atmosphere.cpr.AtmosphereConfig startedApplication() {
        var framework = new StartableFramework();
        framework.started();
        frameworks.add(framework);
        return framework.getAtmosphereConfig();
    }

    private static DurableRunSpine enabledSpine() {
        return new DurableRunSpine(new InMemoryEffectJournal(),
                new DurableRunConfig(true, Duration.ofMinutes(5), false), "node", null, (tick, period) -> () -> { });
    }

    private static void deploy(org.atmosphere.cpr.AtmosphereConfig config, String path, AgentRuntime runtime,
                               Map<Class<?>, Object> injectables, String method) throws Exception {
        deploy(config, path, runtime, injectables, method, null);
    }

    private static void deploy(org.atmosphere.cpr.AtmosphereConfig config, String path, AgentRuntime runtime,
                               Map<Class<?>, Object> injectables, String method,
                               org.atmosphere.ai.AiConversationMemory memory) throws Exception {
        var handler = new AiEndpointHandler(new Endpoint(),
                switch (method) {
                    case "onFleetPrompt" -> Endpoint.class.getDeclaredMethod(method, String.class,
                            StreamingSession.class, Fleet.class);
                    case "onScopedPrompt" -> Endpoint.class.getDeclaredMethod(method, String.class,
                            StreamingSession.class, TurnScoped.class);
                    default -> Endpoint.class.getDeclaredMethod(method, String.class, StreamingSession.class);
                },
                30_000L, "", path, runtime, List.<AiInterceptor>of(), memory,
                org.atmosphere.config.managed.AnnotatedLifecycle.scan(Endpoint.class),
                new org.atmosphere.ai.tool.DefaultToolRegistry(), List.of(), List.of(),
                org.atmosphere.ai.AiMetrics.NOOP, List.of(), null, injectables);
        handler.init(config);
    }

    /** A framework this test says has started, as its servlet's init would. */
    private static final class StartableFramework extends AtmosphereFramework {
        void started() {
            isInit.set(true);
            runStartupHooks(getAtmosphereConfig());
        }
    }

    private static void runStartupHooks(org.atmosphere.cpr.AtmosphereConfig config) {
        // Hooks registered before the framework started are queued; it runs them as its init completes.
        try {
            var method = org.atmosphere.cpr.AtmosphereConfig.class.getDeclaredMethod("initComplete");
            method.setAccessible(true);
            method.invoke(config);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** A turn-scoped injectable whose turns record agent calls, as a coordinator's fleet does. */
    static final class Fleet implements TurnScoped {
        @Override
        public Object forTurn(StreamingSession session) {
            return this;
        }

        @Override
        public Set<EffectKind> durableSteps() {
            return Set.of(EffectKind.AGENT_CALL);
        }
    }

    /** The endpoints deployed here. */
    public static final class Endpoint {
        public void onPrompt(String message, StreamingSession session) {
        }

        public void onFleetPrompt(String message, StreamingSession session, Fleet fleet) {
        }

        public void onScopedPrompt(String message, StreamingSession session, TurnScoped scoped) {
        }
    }

    /** A runtime other than BuiltIn. */
    private static final class StubRuntime implements AgentRuntime {
        @Override
        public String name() {
            return "stub";
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public void configure(AiConfig.LlmSettings settings) {
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
        }
    }
}
