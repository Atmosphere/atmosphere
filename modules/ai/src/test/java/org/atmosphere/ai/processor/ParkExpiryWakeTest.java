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

import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.ParkTimers;
import org.atmosphere.ai.resume.ParkedRuns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A parked question whose deadline passed is expired by its timer: off the
 * timer service's thread, the expiry is recorded as the question's answer,
 * {@code Expired} at the question's own deadline, and the run wakes on and
 * ends. A timer that fires early is armed again for the deadline; one that
 * fires when nothing can wake the run is armed again with a backoff.
 */
class ParkExpiryWakeTest {

    private DurableEndpointHarness node;
    private ParkTestSupport.LoggingJournal journal;
    private ParkTestSupport.ManualParkTimers timers;
    private AiEndpointHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new ParkTestSupport.LoggingJournal();
        node = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5), true, Map.of());
        timers = ParkTestSupport.installTimers(node);
        // A turn of 3 s: a question of 1.5 s outlives it (less the margin) and parks.
        handler = ParkTestSupport.deployParking(node, 3_000L);
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    private String parked(String prompt) throws InterruptedException {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, prompt));
        ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        return runId;
    }

    @Test
    void aDeadlinePassedExpiresTheQuestionOffTheTimerThreadAndTheRunEnds() throws Exception {
        ParkTestSupport.ParkingEndpoint.timeout = Duration.ofMillis(1_500);
        var runId = parked("order 1");
        var deadline = DurableRuns.of(node.config()).parkedRuns().lookup(runId).orElseThrow().deadline();
        var id = DurableRuns.of(node.config()).parkedRuns().lookup(runId).orElseThrow().requestId();
        var step = ParkTestSupport.stepKey(journal, runId);
        var committedOn = new AtomicReference<Thread>();
        journal.beforeCommitIfPending = key -> {
            if (key.equals(step)) {
                committedOn.set(Thread.currentThread());
            }
        };
        DurableEndpointHarness.awaitThat(() -> Instant.now().isAfter(deadline), "the deadline passes");

        var firing = Thread.currentThread();
        timers.fire(runId);

        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        assertNotEquals(firing, committedOn.get(), "the expiry is recorded off the timer service's thread");
        var expired = assertInstanceOf(HumanAnswer.Expired.class, ParkTestSupport.ParkingEndpoint.OUTCOMES.get(0));
        assertEquals(deadline, expired.deadline(), "expired at the question's own deadline");
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get());
        assertFalse(HumanInputs.of(node.config()).isParked(id));
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().count() == 0, "freed");
    }

    @Test
    void aTimerFiringBeforeTheDeadlineIsArmedAgainForIt() throws Exception {
        var runId = parked("order 2");
        var deadline = DurableRuns.of(node.config()).parkedRuns().lookup(runId).orElseThrow().deadline();

        timers.fire(runId);

        DurableEndpointHarness.awaitThat(() -> timers.armed.containsKey(runId), "armed again");
        assertEquals(deadline, timers.armed.get(runId).fireAt(), "for the question's deadline");
        assertEquals(ParkedRuns.State.PARKED, DurableRuns.of(node.config()).parkedRuns().state(runId).orElseThrow());
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "nothing woke the run");
        assertTrue(journal.lookupCommitted(runId, ParkTestSupport.stepKey(journal, runId)).isEmpty());
    }

    @Test
    void aTimerFiringWhenNoEndpointDrivesTheRunIsArmedAgainWithABackoff() throws Exception {
        ParkTestSupport.ParkingEndpoint.timeout = Duration.ofMillis(1_500);
        var runId = parked("order 3");
        var armedFor = new AtomicReference<ParkTimers.Armed>();
        handler.destroy();
        Thread.sleep(1_600);

        timers.fire(runId);

        DurableEndpointHarness.awaitThat(() -> timers.armed.containsKey(runId), "the timer is not lost");
        armedFor.set(timers.armed.get(runId));
        assertEquals(1, armedFor.get().attempt(), "armed again with its attempt counted");
        assertTrue(armedFor.get().fireAt().isAfter(Instant.now().plusSeconds(3)), "after a backoff");
        assertTrue(journal.lookupCommitted(runId, ParkTestSupport.stepKey(journal, runId)).isEmpty(),
                "nothing could go on with the run: its question is not expired yet");
    }
}
