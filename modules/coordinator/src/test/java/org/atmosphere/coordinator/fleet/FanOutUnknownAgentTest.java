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
package org.atmosphere.coordinator.fleet;

import org.atmosphere.coordinator.journal.CoordinationEvent;
import org.atmosphere.coordinator.journal.InMemoryCoordinationJournal;
import org.atmosphere.coordinator.journal.JournalingAgentFleet;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A cancellable fan-out naming an agent the fleet does not have (a typo, or an
 * interceptor's rewrite) fails before any branch starts: no worker is left
 * running and holding a dispatch slot, and the journal closes every record it
 * opened.
 */
class FanOutUnknownAgentTest {

    @Test
    void anUnknownAgentFailsTheFanOutBeforeAnyBranchStarts() throws Exception {
        var transport = new GatherFixtures.ScriptedTransport(
                Map.of("known", GatherFixtures.Behaviour.BLOCK));
        var journal = new InMemoryCoordinationJournal();
        var fleet = new JournalingAgentFleet(GatherFixtures.fleet(transport, 4, "known"),
                journal, "unknown-coordinator");

        assertThrows(IllegalArgumentException.class, () -> fleet.parallelCancellable(
                new AgentCall("known", "work", Map.of()),
                new AgentCall("missing", "work", Map.of())));

        assertFalse(transport.enteredWithin("known", 500), "no branch was dispatched");
        var events = journal.retrieve("unknown-coordinator");
        assertEquals(2, events.stream().filter(CoordinationEvent.AgentFailed.class::isInstance).count(),
                "each opened dispatch is closed as failed: " + events);
        assertTrue(events.stream().anyMatch(CoordinationEvent.CoordinationCompleted.class::isInstance),
                "the coordination is closed: " + events);
    }
}
