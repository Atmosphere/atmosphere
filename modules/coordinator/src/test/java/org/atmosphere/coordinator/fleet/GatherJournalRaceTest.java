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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A branch that has ended while the journaling fleet is still writing its
 * result is finished: cancelling its handle then returns {@code false}, so a
 * gather never lists it as superseded while the journal says it completed.
 */
class GatherJournalRaceTest {

    @Test
    void aCallThatEndedWhileItsResultIsJournaledCannotBeSuperseded() throws Exception {
        var transport = new GatherFixtures.ScriptedTransport(
                Map.of("done", GatherFixtures.Behaviour.SUCCEED));
        var base = GatherFixtures.fleet(transport, 4, "done");
        var journaling = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var journal = new InMemoryCoordinationJournal();
        journal.inspector(event -> {
            if (event instanceof CoordinationEvent.AgentCompleted) {
                journaling.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (event instanceof CoordinationEvent.CoordinationCompleted) {
                // Recorded after the branch's own record.
                closed.countDown();
            }
            return true;
        });
        var fleet = new JournalingAgentFleet(base, journal, "race-coordinator");

        var handle = (AgentExecution.Running) fleet.parallelCancellable(
                new AgentCall("done", "work", Map.of())).get("done");
        assertTrue(journaling.await(5, TimeUnit.SECONDS), "the result is being journaled");

        assertFalse(handle.cancel(), "the call already ended: there is nothing to cancel");
        release.countDown();

        assertTrue(handle.future().get(5, TimeUnit.SECONDS).success(), "the handle keeps the result");
        assertTrue(closed.await(5, TimeUnit.SECONDS), "the coordination is closed in the journal");
        var events = journal.retrieve("race-coordinator");
        assertTrue(events.stream().anyMatch(CoordinationEvent.AgentCompleted.class::isInstance),
                "the journal records the completion");
        assertFalse(events.stream().anyMatch(CoordinationEvent.AgentSuperseded.class::isInstance),
                "and no superseded branch: " + events);
    }
}
