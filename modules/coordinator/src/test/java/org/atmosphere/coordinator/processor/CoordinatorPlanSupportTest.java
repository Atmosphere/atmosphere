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
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.policy.ControlFlowMode;
import org.atmosphere.verifier.policy.Policy;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The fleet a {@code @Coordinator} publishes carries what its application gives
 * {@code AgentFleet.execute}: the coordinator's name as coordination id, the
 * plan policy the application published, and the application's desk, which a
 * turn binds.
 */
class CoordinatorPlanSupportTest {

    @Agent(name = "plan-worker")
    public static class Worker {
    }

    @Coordinator(name = "plan-coordinator")
    @Fleet({@AgentRef(type = Worker.class), @AgentRef(value = "maybe-worker", required = false)})
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class PlanCoordinator {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentFleet fleet) {
            session.complete();
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void theCoordinatorsFleetVerifiesAgainstItsRosterAndTheApplicationPolicy() {
        var framework = new AtmosphereFramework();
        framework.init();
        try {
            var policy = Policy.allowlist("application", "maybe-worker.help")
                    .withControlFlow(ControlFlowMode.BRANCHING);
            framework.getAtmosphereConfig().properties().put(CoordinatorProcessor.PLAN_POLICY_PROPERTY, policy);
            new CoordinatorProcessor().handle(framework, (Class) PlanCoordinator.class);
            var fleets = assertInstanceOf(Map.class,
                    framework.getAtmosphereConfig().properties().get("org.atmosphere.coordinator.fleets"));
            var fleet = assertInstanceOf(AgentFleet.class, fleets.get("plan-coordinator"));

            var support = fleet.planSupport();
            assertEquals("plan-coordinator", support.coordinationId());
            assertSame(policy, support.applicationPolicy());
            assertNull(support.desk(), "the application's desk is bound to no turn");
            var session = mock(StreamingSession.class);
            when(session.injectables()).thenReturn(Map.of());
            assertNotNull(fleet.forPromptTurn(session).planSupport().desk(), "a turn binds the application's desk");

            var conditional = Workflow.of("Maybe")
                    .when("input.go == yes", then -> then.delegate("maybe-worker", "help", Map.of(), "helped"))
                    .build();
            var outcome = fleet.execute(conditional, Map.of("go", "yes"), null);
            assertFalse(outcome.completed());
            assertEquals("step-1/then/helped", outcome.failedStep(),
                    "the branching policy allowing the skill and the optional agent on the roster admit the plan");
            assertEquals("agent maybe-worker unavailable", outcome.reason());

            var offRoster = Workflow.of("Ghost").delegate("ghost", "haunt", Map.of(), "boo").build();
            var refused = fleet.execute(offRoster, Map.of(), null);
            assertNull(refused.failedStep());
            assertTrue(refused.reason().contains("ghost"), refused.reason());
        } finally {
            framework.destroy();
        }
    }
}
