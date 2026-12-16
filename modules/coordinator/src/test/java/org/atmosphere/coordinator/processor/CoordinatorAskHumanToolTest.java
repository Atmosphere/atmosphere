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

import org.atmosphere.agent.annotation.Agent;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiMetrics;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.human.AskHumanTool;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.tool.ToolDefinition;
import org.atmosphere.coordinator.annotation.AgentRef;
import org.atmosphere.coordinator.annotation.Coordinator;
import org.atmosphere.coordinator.annotation.Fleet;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@code @Coordinator(humanInput = true)} offers the model the built-in
 * {@code ask_human} tool on the coordinator's endpoint; a coordinator that
 * does not declare it offers no such tool.
 */
class CoordinatorAskHumanToolTest {

    @Agent(name = "ask-human-worker")
    public static class Worker {
    }

    @Coordinator(name = "asking-coordinator", humanInput = true)
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class AskingCoordinator {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.complete();
        }
    }

    @Coordinator(name = "quiet-coordinator")
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class QuietCoordinator {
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
    void theToolIsOfferedOnlyWhenTheCoordinatorDeclaresHumanInput() {
        var framework = new AtmosphereFramework();
        framework.init();
        try {
            new CoordinatorProcessor().handle(framework, (Class) AskingCoordinator.class);
            new CoordinatorProcessor().handle(framework, (Class) QuietCoordinator.class);

            assertTrue(tools(framework, "/atmosphere/agent/asking-coordinator").stream()
                            .anyMatch(AskHumanTool::isBuiltIn),
                    "humanInput = true registers the built-in ask_human tool");
            assertFalse(tools(framework, "/atmosphere/agent/quiet-coordinator").stream()
                            .anyMatch(t -> AskHumanTool.TOOL_NAME.equals(t.name())),
                    "a coordinator that does not declare humanInput offers no ask_human tool");
        } finally {
            framework.destroy();
        }
    }

    /** The channel bridge, which no answer reaches, runs on a pipeline without the desk. */
    @Test
    void theChannelPipelineCarriesNoDesk() {
        var desk = HumanDesk.of(HumanInputs.create(10));
        var shared = new AiPipeline(mock(AgentRuntime.class), "", null, null, null, List.of(), List.of(),
                AiMetrics.NOOP);
        shared.setToolInjectables(Map.of(HumanDesk.class, desk, String.class, "kept"));
        var channel = CoordinatorProcessor.answerlessPipeline(shared,
                new AiPipeline(mock(AgentRuntime.class), "", null, null, null, List.of(), List.of(), AiMetrics.NOOP));

        assertNull(channel.toolInjectables().get(HumanDesk.class), "nobody can answer on a channel");
        assertEquals("kept", channel.toolInjectables().get(String.class));
        assertSame(desk, shared.toolInjectables().get(HumanDesk.class));
    }
}
