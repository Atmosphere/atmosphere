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
import org.atmosphere.ai.bridge.ProtocolBridgeRegistry;
import org.atmosphere.coordinator.annotation.AgentRef;
import org.atmosphere.coordinator.annotation.Coordinator;
import org.atmosphere.coordinator.annotation.Fleet;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereFrameworkListenerAdapter;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The registries a {@code @Coordinator} publishes in its application's
 * property bag (the coordinators' fleets, the protocol bridges) are removed by
 * the application's own shutdown hooks, and the next application gets its own.
 */
class CoordinatorApplicationRegistriesTest {

    private static final String FLEETS = "org.atmosphere.coordinator.fleets";

    @Agent(name = "registries-worker")
    public static class Worker {
    }

    @Coordinator(name = "registries-coordinator")
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class RegistriesCoordinator {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentFleet fleet) {
            session.complete();
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void theApplicationsShutdownRemovesItsRegistriesAndTheNextApplicationGetsItsOwn() throws Exception {
        var first = new AtmosphereFramework();
        first.init();
        new CoordinatorProcessor().handle(first, (Class) RegistriesCoordinator.class);
        var properties = first.getAtmosphereConfig().properties();
        var fleets = assertInstanceOf(Map.class, properties.get(FLEETS));
        assertInstanceOf(AgentFleet.class, fleets.get("registries-coordinator"));
        var bridges = properties.get(ProtocolBridgeRegistry.PROPERTY);
        assertNotNull(bridges, "the coordinator published its bridges");

        // What the application still holds once its shutdown hooks ran,
        // before the framework clears the whole bag.
        var afterHooks = new AtomicReference<Set<String>>();
        first.frameworkListener(new AtmosphereFrameworkListenerAdapter() {
            @Override
            public void onPostDestroy(AtmosphereFramework f) {
                afterHooks.set(Set.copyOf(f.getAtmosphereConfig().properties().keySet()));
            }
        });
        first.destroy();

        assertNotNull(afterHooks.get());
        assertFalse(afterHooks.get().contains(FLEETS), "the shutdown removes the coordinators' fleets");
        assertFalse(afterHooks.get().contains(ProtocolBridgeRegistry.PROPERTY),
                "the shutdown removes the protocol bridges");

        var second = new AtmosphereFramework();
        second.init();
        try {
            new CoordinatorProcessor().handle(second, (Class) RegistriesCoordinator.class);
            var secondProperties = second.getAtmosphereConfig().properties();
            assertTrue(secondProperties.containsKey(FLEETS));
            assertNotSame(fleets, secondProperties.get(FLEETS), "the next application gets its own fleets");
            assertNotSame(bridges, secondProperties.get(ProtocolBridgeRegistry.PROPERTY),
                    "the next application gets its own bridge registry");
        } finally {
            second.destroy();
        }
    }
}
