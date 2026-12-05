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
import org.atmosphere.ai.bridge.ProtocolBridgeRegistry;
import org.atmosphere.ai.state.AgentState;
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
 * The registries an {@code @Agent} publishes in its application's property
 * bag (the agents' state, the protocol bridges) are removed by the
 * application's own shutdown hooks, not left for whoever reads the
 * configuration until the bag is cleared, and the next application gets its
 * own.
 */
class AgentProcessorApplicationRegistriesTest {

    private static final String STATES = "org.atmosphere.agent.states";

    @Agent(name = "registries-agent", description = "Answers")
    @AgentScope(unrestricted = true, justification = "Test agent")
    public static class RegistriesAgent {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.complete();
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void theApplicationsShutdownRemovesItsRegistriesAndTheNextApplicationGetsItsOwn() throws Exception {
        var first = new AtmosphereFramework();
        first.init();
        new AgentProcessor().handle(first, (Class) RegistriesAgent.class);
        var properties = first.getAtmosphereConfig().properties();
        var states = assertInstanceOf(Map.class, properties.get(STATES));
        assertInstanceOf(AgentState.class, states.get("registries-agent"));
        var bridges = properties.get(ProtocolBridgeRegistry.PROPERTY);
        assertNotNull(bridges, "the agent's protocols published their bridges");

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
        assertFalse(afterHooks.get().contains(STATES), "the shutdown removes the agents' state");
        assertFalse(afterHooks.get().contains(ProtocolBridgeRegistry.PROPERTY),
                "the shutdown removes the protocol bridges");

        var second = new AtmosphereFramework();
        second.init();
        try {
            new AgentProcessor().handle(second, (Class) RegistriesAgent.class);
            var secondProperties = second.getAtmosphereConfig().properties();
            assertTrue(secondProperties.containsKey(STATES));
            assertNotSame(states, secondProperties.get(STATES), "the next application gets its own state registry");
            assertNotSame(bridges, secondProperties.get(ProtocolBridgeRegistry.PROPERTY),
                    "the next application gets its own bridge registry");
        } finally {
            second.destroy();
        }
    }
}
