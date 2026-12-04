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
import org.atmosphere.ai.invoke.AgentDirectory;
import org.atmosphere.coordinator.annotation.AgentRef;
import org.atmosphere.coordinator.annotation.Coordinator;
import org.atmosphere.coordinator.annotation.Fleet;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code @Coordinator} is reachable in-process by name through its
 * application's {@link AgentDirectory}: the turn runs its {@code @Prompt}
 * method with its fleet bound to the turn, as on the web path.
 */
class CoordinatorDirectoryTest {

    static final List<Object> SEEN = new CopyOnWriteArrayList<>();

    @Agent(name = "directory-worker")
    public static class Worker {
    }

    @Coordinator(name = "directory-coordinator")
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class DirectoryCoordinator {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentFleet fleet, AgentDirectory directory) {
            SEEN.add(fleet);
            SEEN.add(directory);
            session.send("coordinated: " + message);
            session.complete();
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void aCoordinatorAnswersInProcessWithItsFleetBoundToTheTurn() throws Exception {
        SEEN.clear();
        var framework = new AtmosphereFramework();
        framework.init();
        AgentDirectory directory;
        try {
            new CoordinatorProcessor().handle(framework, (Class) DirectoryCoordinator.class);
            directory = AgentDirectory.of(framework.getAtmosphereConfig());

            assertTrue(directory.names().contains("directory-coordinator"), directory.names().toString());
            assertEquals("coordinated: plan it", directory.agent("directory-coordinator").ask("plan it"));
            assertNotNull(SEEN.get(0), "the coordinator's fleet reaches an in-process turn");
            assertSame(directory, SEEN.get(1));
        } finally {
            framework.destroy();
        }
        assertTrue(directory.names().isEmpty(), "the application's shutdown removes its coordinator");
    }
}
