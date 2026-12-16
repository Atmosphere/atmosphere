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

import org.atmosphere.agent.annotation.Agent;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiMetrics;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.human.AskHumanTool;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.tool.ToolDefinition;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@code @Agent(humanInput = true)} offers the model the built-in
 * {@code ask_human} tool on the agent's endpoint, which then reports the
 * person's answers among the steps its durable runs record; an agent that
 * does not declare it offers no such tool. Its OpenAI-compatible, batch and
 * channel surfaces, which no answer reaches, run without the desk.
 */
class AgentAskHumanToolTest {

    @Agent(name = "asking-agent", humanInput = true)
    public static class AskingAgent {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.complete();
        }
    }

    @Agent(name = "quiet-agent")
    public static class QuietAgent {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.complete();
        }
    }

    private static List<ToolDefinition> tools(AtmosphereFramework framework, String path) {
        return DurableRuns.of(framework.getAtmosphereConfig()).endpoint(path).orElseThrow().tools().get();
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void theToolIsOfferedOnlyWhenTheAgentDeclaresHumanInput() {
        var framework = new AtmosphereFramework();
        framework.init();
        try {
            new AgentProcessor().handle(framework, (Class) AskingAgent.class);
            new AgentProcessor().handle(framework, (Class) QuietAgent.class);

            assertTrue(tools(framework, "/atmosphere/agent/asking-agent").stream().anyMatch(AskHumanTool::isBuiltIn),
                    "humanInput = true registers the built-in ask_human tool");
            assertTrue(DurableRuns.of(framework.getAtmosphereConfig()).steps()
                            .get("/atmosphere/agent/asking-agent").contains(EffectKind.HUMAN_INPUT),
                    "the agent's durable runs can record the person's answers");
            assertFalse(tools(framework, "/atmosphere/agent/quiet-agent").stream()
                            .anyMatch(t -> AskHumanTool.TOOL_NAME.equals(t.name())),
                    "an agent that does not declare humanInput offers no ask_human tool");
        } finally {
            framework.destroy();
        }
    }

    private static AiPipeline pipeline() {
        return new AiPipeline(mock(AgentRuntime.class), "", null, null, null, List.of(), List.of(), AiMetrics.NOOP);
    }

    /**
     * The surfaces no answer reaches get a pipeline without the desk, so the
     * tool answers there at once that nobody can be asked, as on an
     * {@code @AiEndpoint}'s; the A2A, AG-UI and in-process pipeline keeps it.
     */
    @Test
    void theAnswerlessSurfacesRunOnAPipelineWithoutTheDesk() {
        var desk = HumanDesk.of(HumanInputs.create(10));
        var shared = pipeline();
        shared.setToolInjectables(Map.of(HumanDesk.class, desk, String.class, "kept"));

        var answerless = AgentProcessor.answerlessPipeline(AskingAgent.class.getAnnotation(Agent.class), shared,
                AgentAskHumanToolTest::pipeline);
        assertNotSame(shared, answerless);
        assertNull(answerless.toolInjectables().get(HumanDesk.class),
                "nobody can answer on the OpenAI-compatible, batch or channel surface");
        assertEquals("kept", answerless.toolInjectables().get(String.class));
        assertSame(desk, shared.toolInjectables().get(HumanDesk.class),
                "the A2A, AG-UI and in-process pipeline keeps the desk its callers answer through");

        assertSame(shared, AgentProcessor.answerlessPipeline(QuietAgent.class.getAnnotation(Agent.class), shared,
                        () -> {
                            throw new AssertionError("an agent without ask_human builds no second pipeline");
                        }),
                "an agent that offers no ask_human keeps one pipeline");
    }
}
