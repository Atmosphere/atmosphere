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
package org.atmosphere.ai.processor;

import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.ParkedRuns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The application shutting down drops its parked questions without ending
 * them: no {@code Withdrawn}, no failed step; the journal keeps the park and
 * the timer stays armed, so the run is found again after a restart.
 */
class ParkShutdownTest {

    private DurableEndpointHarness node;
    private ParkTestSupport.LoggingJournal journal;

    @BeforeEach
    void setUp() {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new ParkTestSupport.LoggingJournal();
        node = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5), true, Map.of());
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    @Test
    void shuttingDownDropsTheParkedQuestionWithoutEndingIt() throws Exception {
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");

        handler.destroy();
        HumanInputs.of(node.config()).close();

        assertFalse(HumanInputs.of(node.config()).isPending(id), "the parked question is dropped");
        assertTrue(ParkTestSupport.ParkingEndpoint.OUTCOMES.isEmpty(), "nobody was told it was withdrawn");
        assertEquals(0, journal.count("markFailed:"), journal.log.toString());
        assertEquals(0, journal.count("markTerminal:"), journal.log.toString());
        var step = ParkTestSupport.stepKey(journal, runId);
        assertTrue(journal.fold(runId).stream().anyMatch(e -> e.idempotencyKey().equals(step)
                && e.status() == EffectStatus.PENDING), "the question's step stays pending");
        assertTrue(journal.lookupCommitted(runId, EffectKeys.humanInputPark(step)).isPresent(),
                "the park record stays");
        assertTrue(timers.armed.containsKey(runId), "the timer stays armed");
        assertFalse(timers.calls.contains("cancel:" + runId), timers.calls.toString());
    }
}
