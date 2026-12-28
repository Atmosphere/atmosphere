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
package org.atmosphere.ai.invoke;

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.processor.PromptMethodInvoker;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An application's {@link AgentDirectory} belongs to it alone, and agents
 * registered there run their {@code @Prompt} method over the agent's pipeline.
 */
class AgentDirectoryTest {

    record Ticket(String category, int priority) { }

    /** What a {@code @Prompt} method may declare besides its message and session. */
    record Tenant(String id) { }

    static final class Support {
        final List<String> tenants = new ArrayList<>();

        @Prompt
        public void onPrompt(String message, StreamingSession session, Tenant tenant) {
            tenants.add(tenant.id());
            session.stream(message);
        }
    }

    static final class Background {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            // Returns at once and answers from another thread, as an async agent does.
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                session.send("later");
                session.complete();
            });
        }
    }

    private final List<AtmosphereFramework> frameworks = new ArrayList<>();

    @AfterEach
    void destroy() {
        frameworks.forEach(AtmosphereFramework::destroy);
    }

    private AtmosphereFramework framework() {
        var framework = new AtmosphereFramework();
        frameworks.add(framework);
        return framework;
    }

    private static InProcessAgent support(String name, Support target, ScriptedRuntime runtime) throws Exception {
        var method = Support.class.getMethod("onPrompt", String.class, StreamingSession.class, Tenant.class);
        return InProcessAgent.forPrompt(name, runtime.pipeline(), PromptMethodInvoker.forMethod(target, method),
                Map.of(Tenant.class, new Tenant("acme")), Ticket.class);
    }

    @Test
    void eachApplicationHasItsOwnDirectory() throws Exception {
        var a = framework();
        var b = framework();

        var directoryA = AgentDirectory.of(a.getAtmosphereConfig());
        assertSame(directoryA, AgentDirectory.of(a.getAtmosphereConfig()));
        assertNotSame(directoryA, AgentDirectory.of(b.getAtmosphereConfig()));

        assertTrue(directoryA.register(support("support", new Support(), ScriptedRuntime.answering("ok"))));
        assertEquals(Set.of("support"), directoryA.names());
        assertTrue(AgentDirectory.of(b.getAtmosphereConfig()).names().isEmpty(),
                "another application must not see this one's agents");
    }

    @Test
    void theApplicationsShutdownEmptiesAndRemovesItsDirectory() throws Exception {
        var framework = framework();
        var directory = AgentDirectory.of(framework.getAtmosphereConfig());
        directory.register(support("support", new Support(), ScriptedRuntime.answering("ok")));

        framework.destroy();

        assertTrue(directory.isClosed());
        assertTrue(directory.names().isEmpty());
        assertFalse(framework.getAtmosphereConfig().properties().containsKey(AgentDirectory.PROPERTY));
        assertFalse(directory.register(support("late", new Support(), ScriptedRuntime.answering("ok"))),
                "a closed directory takes no new agent");
        assertTrue(AgentDirectory.of(framework.getAtmosphereConfig()).isClosed(),
                "a destroyed application gets an empty, closed directory");
    }

    @Test
    void aSecondAgentWithTheSameNameIsRefusedAndAnUnknownNameNamesTheRegisteredOnes() throws Exception {
        var directory = AgentDirectory.of(framework().getAtmosphereConfig());
        var first = support("support", new Support(), ScriptedRuntime.answering("one"));

        assertTrue(directory.register(first));
        assertFalse(directory.register(support("support", new Support(), ScriptedRuntime.answering("two"))));
        assertSame(first, directory.agent("support"));
        var missing = assertThrows(NoSuchElementException.class, () -> directory.agent("billing"));
        assertTrue(missing.getMessage().contains("support"), missing.getMessage());
        assertTrue(directory.unregister("support"));
        assertTrue(directory.find("support").isEmpty());
    }

    @Test
    void aRegisteredAgentRunsItsPromptWithItsInjectablesAndAnswersWithItsType() throws Exception {
        var target = new Support();
        var agent = support("support", target, ScriptedRuntime.answering("{\"category\":\"billing\",\"priority\":2}"));

        assertEquals(Ticket.class, agent.declaredResponseType().orElseThrow());
        assertEquals(new Ticket("billing", 2), agent.ask("invoice wrong", Ticket.class));
        assertEquals(List.of("acme"), target.tenants, "the @Prompt method ran with the agent's injectable");
        assertThrows(IllegalArgumentException.class, () -> agent.turn("x").as(Integer.class));
    }

    @Test
    void aPromptThatAnswersFromAnotherThreadIsWaitedFor() throws Exception {
        var method = Background.class.getMethod("onPrompt", String.class, StreamingSession.class);
        var agent = InProcessAgent.forPrompt("background", ScriptedRuntime.answering("unused").pipeline(),
                PromptMethodInvoker.forMethod(new Background(), method), Map.of(), null);

        var outcome = agent.turn("x").call();

        assertEquals(TurnStatus.COMPLETED, outcome.status());
        assertEquals("later", outcome.text());
    }

    @Test
    void anApprovalIdThisPipelineDoesNotHoldIsNotRunAsAPrompt() throws Exception {
        var target = new Support();
        var agent = support("support", target, ScriptedRuntime.answering("ok"));

        try (var cursor = agent.turn("/__approval/apr_unknown/approve").open()) {
            var events = ScriptedRuntime.drain(cursor);
            assertTrue(events.getLast() instanceof AiEvent.Complete || events.getLast() instanceof AiEvent.Error);
        }
        // Nothing waits for it, and it is an answer to a tool approval, not a question for the model.
        assertEquals(List.of(), target.tenants);
    }
}
