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
package org.atmosphere.ai.processor;

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiCapability;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.ExecutionHandle;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.human.AskHumanTool;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.tool.ToolExecutionHelper;
import org.atmosphere.ai.tool.ToolOutputSafetyScreen;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereResource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@code humanInput = true} offers the model the built-in {@code ask_human}
 * tool, and only then; on an endpoint turn the tool asks through the turn's
 * desk, the person answers over the endpoint's own fast path, the answer is
 * recorded as the run's tool call, and the model turn that asked is not
 * memoized.
 */
class AskHumanEndpointTest {

    @AiEndpoint(path = "/atmosphere/ask-human-on", humanInput = true)
    public static class AskingEndpoint {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.stream(message);
        }
    }

    @AiEndpoint(path = "/atmosphere/ask-human-off")
    public static class QuietEndpoint {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.stream(message);
        }
    }

    /**
     * Registering an endpoint installs the framework's tool-output screen mode
     * in a process-wide static; cleared so a test class run after this one in
     * the same JVM sees the default.
     */
    @AfterEach
    void clearInstalledScreenMode() {
        ToolOutputSafetyScreen.install(null);
    }

    private static AiEndpointHandler handlerAt(AtmosphereFramework framework, String path) {
        return (AiEndpointHandler) framework.getAtmosphereHandlers().get(path).atmosphereHandler();
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void theToolIsOfferedOnlyWhenTheEndpointDeclaresHumanInput() throws Exception {
        var framework = new AtmosphereFramework();
        framework.init();
        try {
            new AiEndpointProcessor().handle(framework, (Class) AskingEndpoint.class);
            new AiEndpointProcessor().handle(framework, (Class) QuietEndpoint.class);

            var asking = handlerAt(framework, "/atmosphere/ask-human-on").toolRegistry();
            assertTrue(asking.getTool(AskHumanTool.TOOL_NAME).map(AskHumanTool::isBuiltIn).orElse(false),
                    "humanInput = true registers the built-in tool");
            var quiet = handlerAt(framework, "/atmosphere/ask-human-off").toolRegistry();
            assertTrue(quiet.getTool(AskHumanTool.TOOL_NAME).isEmpty(), "the default offers no ask_human");
        } finally {
            framework.destroy();
        }
    }

    @Test
    void theServingSurfacesCarryNoDeskSoTheToolAnswersAtOnce() {
        var desk = HumanDesk.of(HumanInputs.create(10));
        Map<Class<?>, Object> injectables = Map.of(HumanDesk.class, desk, String.class, "kept");

        var surface = AiEndpointProcessor.surfacePipeline(mock(AgentRuntime.class), "", null, null,
                null, List.of(), List.of(), List.of(), org.atmosphere.ai.AiMetrics.NOOP, null,
                injectables, null, null);
        assertNull(surface.toolInjectables().get(HumanDesk.class),
                "nobody can answer on the OpenAI-compatible or batch surface");
        assertEquals("kept", surface.toolInjectables().get(String.class));

        var inProcess = AiEndpointProcessor.servingPipeline(mock(AgentRuntime.class), "", null, null,
                null, List.of(), List.of(), List.of(), org.atmosphere.ai.AiMetrics.NOOP, null,
                injectables, null, null);
        assertEquals(desk, inProcess.toolInjectables().get(HumanDesk.class),
                "the in-process surface keeps the desk its caller answers through");
    }

    /** A runtime whose model calls {@code ask_human} with the turn's message and sends what it returned. */
    static final class AskingRuntime implements AgentRuntime {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public String name() {
            return "asking";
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
        public Set<AiCapability> capabilities() {
            return Set.of(AiCapability.TEXT_STREAMING, AiCapability.TOOL_CALLING);
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            calls.incrementAndGet();
            var result = ToolExecutionHelper.executeWithApproval(AskHumanTool.TOOL_NAME,
                    AskHumanTool.definition(), Map.of("question", context.message()), session,
                    context.approvalStrategy());
            session.send("publishing to " + result);
            session.complete();
        }

        @Override
        public ExecutionHandle executeWithHandle(AgentExecutionContext context, StreamingSession session) {
            execute(context, session);
            return ExecutionHandle.completed();
        }
    }

    private static final Pattern REQUEST_ID = Pattern.compile("hin_[0-9a-f]{24}");

    @Test
    void anEndpointTurnAsksThroughItsDeskAndTheAnswerIsTheRunsToolCall() throws Exception {
        var journal = new InMemoryEffectJournal();
        try (var node = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5))) {
            var runtime = new AskingRuntime();
            var handler = node.deploy(QuietEndpoint.class, runtime, null,
                    Map.of(HumanDesk.class, HumanDesk.of(node.config())));
            var alice = node.connection("alice");
            assertTrue(handler.dispatchPrompt(alice, "Which channel?"));

            var found = new String[1];
            DurableEndpointHarness.awaitThat(() -> {
                for (var frame : node.written(alice)) {
                    if (frame.contains("\"human-input-required\"")) {
                        var matcher = REQUEST_ID.matcher(frame);
                        if (matcher.find() && frame.contains("Which channel?")) {
                            found[0] = matcher.group();
                            return true;
                        }
                    }
                }
                return false;
            }, "the connection must have been shown the question");

            assertTrue(handler.dispatchPrompt(alice, "/__approval/" + found[0] + "/respond \"#launch\""));

            node.awaitTerminal(alice);
            assertTrue(node.frames(alice).contains("streaming-text:publishing to #launch"),
                    node.frames(alice).toString());
            assertEquals(0, HumanInputs.of(node.config()).pendingCount());
            var runId = runOf(node, alice);
            DurableEndpointHarness.awaitThat(() -> statuses(journal, runId, EffectKind.TOOL_CALL)
                            .equals(List.of(EffectStatus.COMMITTED)),
                    "the call is recorded as the run's tool call");
            assertEquals(List.of(EffectStatus.COMMITTED), statuses(journal, runId, EffectKind.HUMAN_INPUT));
            // The turn's record settles after the runtime returns, which is after its terminal frame.
            DurableEndpointHarness.awaitThat(() -> statuses(journal, runId, EffectKind.MODEL_TURN)
                            .equals(List.of(EffectStatus.FAILED)),
                    "a model turn that asked a person is not memoized");
        }
    }

    private static List<EffectStatus> statuses(InMemoryEffectJournal journal, String runId, EffectKind kind) {
        return journal.fold(runId).stream().filter(e -> e.kind() == kind).map(e -> e.status()).toList();
    }

    private static String runOf(DurableEndpointHarness node, AtmosphereResource r) {
        for (var frame : node.written(r)) {
            var m = Pattern.compile("X-Atmosphere-Run-Id\",\"value\":\"([^\"]+)\"").matcher(frame);
            if (m.find()) {
                return m.group(1);
            }
        }
        throw new AssertionError("no run id written to " + r.uuid() + ": " + node.written(r));
    }
}
