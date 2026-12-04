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
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.invoke.AgentDirectory;
import org.atmosphere.ai.invoke.TurnStatus;
import org.atmosphere.ai.state.AgentState;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code @Agent} the processor registers is reachable from Java code in the
 * same JVM through its application's {@link AgentDirectory}: the turn runs the
 * agent's own {@code @Prompt} method with the injectables its web path gets,
 * and the agent declares the type it answers with.
 */
class AgentProcessorDirectoryTest {

    record Ticket(String category, int priority) { }

    static final List<Object> SEEN = new CopyOnWriteArrayList<>();

    @Agent(name = "directory-support", description = "Answers support tickets", responseAs = Ticket.class)
    @AgentScope(unrestricted = true, justification = "Test agent")
    public static class SupportAgent {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentState state, AgentDirectory directory) {
            SEEN.add(state);
            SEEN.add(directory);
            session.send("{\"category\":\"billing\",\"priority\":2}");
            session.complete();
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void aRegisteredAgentAnswersInProcessWithItsInjectablesAndDeclaredType() throws Exception {
        SEEN.clear();
        var framework = new AtmosphereFramework();
        framework.init();
        try {
            new AgentProcessor().handle(framework, (Class) SupportAgent.class);
            var directory = AgentDirectory.of(framework.getAtmosphereConfig());

            assertTrue(directory.names().contains("directory-support"), directory.names().toString());
            var agent = directory.agent("directory-support");
            assertEquals(Ticket.class, agent.declaredResponseType().orElseThrow());

            var outcome = agent.turn("my invoice is wrong").principal("alice").call();

            assertEquals(TurnStatus.COMPLETED, outcome.status(), String.valueOf(outcome.failure()));
            assertEquals("{\"category\":\"billing\",\"priority\":2}", outcome.text());
            assertEquals(2, SEEN.size(), "the @Prompt method ran once, with its injectables");
            assertTrue(SEEN.get(0) instanceof AgentState, "the agent's state reaches an in-process turn");
            assertSame(directory, SEEN.get(1), "a @Prompt method can declare its application's directory");
        } finally {
            framework.destroy();
        }
        assertTrue(AgentDirectory.of(framework.getAtmosphereConfig()).names().isEmpty(),
                "the application's shutdown removes its agents");
    }
}
