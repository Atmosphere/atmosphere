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
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.coordinator.annotation.AgentRef;
import org.atmosphere.coordinator.annotation.Coordinator;
import org.atmosphere.coordinator.annotation.Fleet;
import org.atmosphere.coordinator.annotation.Orchestration;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.coordinator.plan.Orchestrations;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereFrameworkListenerAdapter;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.policy.ControlFlowMode;
import org.atmosphere.verifier.policy.Policy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A {@code @Coordinator}'s {@code @Orchestration} plans are verified when it
 * registers, against its roster and in the mode each declares: a method of
 * another shape, a refused plan or two plans of one name fail the
 * registration before anything is registered; a verified plan is listed for
 * the application and the {@code @Prompt} fleet runs it by name.
 */
class CoordinatorOrchestrationTest {

    private static final String FLEETS = "org.atmosphere.coordinator.fleets";

    private AtmosphereFramework framework;

    @BeforeEach
    void setUp() {
        framework = new AtmosphereFramework();
        framework.init();
    }

    @AfterEach
    void tearDown() {
        if (!framework.isDestroyed()) {
            framework.destroy();
        }
    }

    @Agent(name = "orchestrated-worker")
    public static class Worker {
    }

    @Coordinator(name = "orchestrated")
    @Fleet({@AgentRef(type = Worker.class), @AgentRef(value = "maybe-worker", required = false)})
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class Orchestrated {

        static int calls;

        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentFleet fleet) {
            session.complete();
        }

        @Orchestration
        Workflow research() {
            calls++;
            return Workflow.of("Research")
                    .delegate("orchestrated-worker", "search", Map.of("q", Workflow.ref("input.q")), "found")
                    .fanOut("views", FanOutNode.Rule.all(),
                            Workflow.branch("orchestrated-worker", "pro", Map.of("on", Workflow.ref("found")), "pro"),
                            Workflow.branch("orchestrated-worker", "con", Map.of("on", Workflow.ref("found")), "con"))
                    .build();
        }

        // Only the optional agent, which is absent: still on the roster.
        @Orchestration(name = "maybe", controlFlow = ControlFlowMode.BRANCHING)
        static Workflow branching() {
            return Workflow.of("Maybe")
                    .when("input.go == yes", then -> then.delegate("maybe-worker", "help", Map.of(), "helped"))
                    .build();
        }
    }

    @Test
    void verifiedPlansAreListedAndTheFleetRunsThemByName() {
        Orchestrated.calls = 0;
        register(Orchestrated.class);
        assertEquals(1, Orchestrated.calls, "each @Orchestration method is called once, at registration");

        var orchestrations = Orchestrations.of(framework.getAtmosphereConfig());
        assertEquals(Set.of("orchestrated"), orchestrations.plans().keySet());
        assertEquals(List.of("maybe", "research"), List.copyOf(orchestrations.plans().get("orchestrated").keySet()));
        var research = orchestrations.plan("orchestrated", "research").orElseThrow();
        assertEquals("Research", research.goal());
        assertTrue(orchestrations.plan("orchestrated", "ghost").isEmpty());
        assertTrue(orchestrations.plan("someone-else", "research").isEmpty());

        // The fleet the @Prompt method receives carries the plans.
        var fleet = fleet("orchestrated");
        var session = mock(StreamingSession.class);
        when(session.injectables()).thenReturn(Map.of());
        var turnFleet = fleet.forPromptTurn(session);
        assertEquals(Set.of("research", "maybe"), turnFleet.planSupport().planNames());

        // Verified in its BRANCHING mode though the application published no policy (LINEAR_ONLY):
        // the plan runs, takes the arm and stops at the absent optional agent.
        var maybe = turnFleet.execute("maybe", Map.of("go", "yes"), session);
        assertFalse(maybe.completed());
        assertEquals("step-1/then/helped", maybe.failedStep());
        assertEquals("agent maybe-worker unavailable", maybe.reason());

        var linear = turnFleet.execute("research", Map.of("q", "atmosphere"), session);
        assertEquals("found", linear.failedStep(), "the named plan ran up to its first dispatch");
        assertEquals("agent orchestrated-worker unavailable", linear.reason());

        var unknown = turnFleet.execute("ghost", Map.of(), session);
        assertFalse(unknown.completed());
        assertNull(unknown.failedStep(), "an unknown name dispatches nothing");
        assertTrue(unknown.reason().contains("no plan named 'ghost'"), unknown.reason());
        assertTrue(unknown.bindings().isEmpty());
    }

    @Test
    void theApplicationsShutdownEmptiesAndRemovesTheRegistry() {
        register(Orchestrated.class);
        var orchestrations = Orchestrations.of(framework.getAtmosphereConfig());
        assertFalse(orchestrations.plans().isEmpty());
        var afterHooks = new AtomicReference<Set<String>>();
        framework.frameworkListener(new AtmosphereFrameworkListenerAdapter() {
            @Override
            public void onPostDestroy(AtmosphereFramework f) {
                afterHooks.set(Set.copyOf(f.getAtmosphereConfig().properties().keySet()));
            }
        });
        framework.destroy();

        assertNotNull(afterHooks.get());
        assertFalse(afterHooks.get().contains(Orchestrations.class.getName()), "the shutdown removes the registry");
        assertTrue(orchestrations.plans().isEmpty(), "the shutdown empties the registry");
        var afterDestroy = Orchestrations.of(framework.getAtmosphereConfig());
        assertTrue(afterDestroy.plans().isEmpty());
        assertNull(framework.getAtmosphereConfig().properties().get(Orchestrations.class.getName()),
                "a destroyed application gets no registry published");
    }

    @Coordinator(name = "off-roster")
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class OffRoster {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentFleet fleet) {
            session.complete();
        }

        @Orchestration
        Workflow haunted() {
            return Workflow.of("Haunt")
                    .delegate("ghost", "haunt", Map.of(), "boo")
                    .when("boo == loud", then -> then.delegate("orchestrated-worker", "calm", Map.of(), "calmed"))
                    .build();
        }
    }

    @Test
    void aRefusedPlanFailsTheRegistrationWithEveryReasonAndRegistersNothing() {
        var failure = assertThrows(IllegalStateException.class, () -> register(OffRoster.class));
        var message = failure.getMessage();
        assertTrue(message.contains("@Orchestration 'haunted'"), message);
        assertTrue(message.contains("delegates to 'ghost', which is not an agent of this fleet"), message);
        assertTrue(message.contains("not permitted under a LINEAR_ONLY policy"),
                "every violation is listed, the conditional the default mode refuses too: " + message);
        assertNothingRegistered("off-roster");
    }

    @Coordinator(name = "bad-signature")
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class BadSignature {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentFleet fleet) {
            session.complete();
        }

        @Orchestration
        Workflow withInput(String topic) {
            return Workflow.of(topic).build();
        }
    }

    @Coordinator(name = "bad-return")
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class BadReturn {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentFleet fleet) {
            session.complete();
        }

        @Orchestration
        Object notAWorkflow() {
            return Workflow.of("Nope").build();
        }
    }

    @Test
    void aMethodOfAnotherShapeFailsTheRegistration() {
        var withParameter = assertThrows(IllegalStateException.class, () -> register(BadSignature.class));
        assertTrue(withParameter.getMessage().contains(BadSignature.class.getName() + ".withInput"),
                withParameter.getMessage());
        assertTrue(withParameter.getMessage().contains("must take no parameter and return"),
                withParameter.getMessage());
        assertNothingRegistered("bad-signature");

        var wrongReturn = assertThrows(IllegalStateException.class, () -> register(BadReturn.class));
        assertTrue(wrongReturn.getMessage().contains(BadReturn.class.getName() + ".notAWorkflow"),
                wrongReturn.getMessage());
        assertNothingRegistered("bad-return");
    }

    @Coordinator(name = "duplicates")
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class Duplicates {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentFleet fleet) {
            session.complete();
        }

        @Orchestration
        Workflow search() {
            return Workflow.of("Search").delegate("orchestrated-worker", "search", Map.of(), "a").build();
        }

        @Orchestration(name = "search")
        Workflow other() {
            return Workflow.of("Other").delegate("orchestrated-worker", "search", Map.of(), "b").build();
        }
    }

    @Test
    void twoPlansOfOneNameFailTheRegistration() {
        var failure = assertThrows(IllegalStateException.class, () -> register(Duplicates.class));
        assertTrue(failure.getMessage().contains("@Orchestration 'search' is declared by both"), failure.getMessage());
        assertNothingRegistered("duplicates");
    }

    @Coordinator(name = "throwing")
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class Throwing {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentFleet fleet) {
            session.complete();
        }

        @Orchestration
        Workflow broken() {
            throw new IllegalArgumentException("no plan today");
        }
    }

    @Test
    void aMethodThatThrowsFailsTheRegistrationWithItsCause() {
        var failure = assertThrows(IllegalStateException.class, () -> register(Throwing.class));
        assertInstanceOf(IllegalArgumentException.class, failure.getCause());
        assertTrue(failure.getMessage().contains(Throwing.class.getName() + ".broken()"), failure.getMessage());
        assertNothingRegistered("throwing");
    }

    @Coordinator(name = "narrowed")
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class Narrowed {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentFleet fleet) {
            session.complete();
        }

        @Orchestration
        Workflow purge() {
            return Workflow.of("Purge").delegate("orchestrated-worker", "delete", Map.of(), "gone").build();
        }
    }

    @Test
    void theApplicationPolicyNarrowsWhatAnOrchestrationMayDelegate() {
        framework.getAtmosphereConfig().properties().put(CoordinatorProcessor.PLAN_POLICY_PROPERTY,
                Policy.allowlist("application", "orchestrated-worker.search"));

        var failure = assertThrows(IllegalStateException.class, () -> register(Narrowed.class));

        assertTrue(failure.getMessage().contains("orchestrated-worker.delete"), failure.getMessage());
        assertNothingRegistered("narrowed");
    }

    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    private void register(Class<?> coordinator) {
        new CoordinatorProcessor().handle(framework, (Class) coordinator);
    }

    private AgentFleet fleet(String coordinator) {
        var fleets = assertInstanceOf(Map.class, framework.getAtmosphereConfig().properties().get(FLEETS));
        return assertInstanceOf(AgentFleet.class, fleets.get(coordinator));
    }

    private void assertNothingRegistered(String coordinator) {
        var fleets = framework.getAtmosphereConfig().properties().get(FLEETS);
        assertTrue(fleets == null || !((Map<?, ?>) fleets).containsKey(coordinator), "no fleet is published");
        assertFalse(framework.getAtmosphereHandlers().containsKey("/atmosphere/agent/" + coordinator),
                "no handler is registered");
        var orchestrations = framework.getAtmosphereConfig().properties().get(Orchestrations.class.getName());
        assertTrue(orchestrations == null || ((Orchestrations) orchestrations).plans().get(coordinator) == null,
                "no plan is listed");
    }
}
