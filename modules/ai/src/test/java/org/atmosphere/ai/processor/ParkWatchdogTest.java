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

import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.ParkedRuns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The endpoint's timeout does not end a run that parks: a parked run outlives
 * it with no error frame, a body that ignores the park and its interrupt has
 * its drive ended by the watchdog all the same, and a park still being
 * recorded when the timeout hits completes.
 */
class ParkWatchdogTest {

    private static final long TURN_MILLIS = 500;

    private DurableEndpointHarness node;
    private ParkTestSupport.LoggingJournal journal;
    private ParkTestSupport.ManualParkTimers timers;

    @BeforeEach
    void setUp() {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new ParkTestSupport.LoggingJournal();
        node = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5), true, Map.of());
        timers = ParkTestSupport.installTimers(node);
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    private ParkedRuns parkedRuns() {
        return DurableRuns.of(node.config()).parkedRuns();
    }

    @Test
    void aParkedRunOutlivesTheEndpointTimeoutWithNoErrorFrame() throws Exception {
        var handler = ParkTestSupport.deployParking(node, TURN_MILLIS);
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> parkedRuns().state(runId).orElse(null) == ParkedRuns.State.PARKED,
                "the run parks");

        Thread.sleep(TURN_MILLIS * 3);
        assertEquals(List.of("streaming-text:before "), node.frames(alice), "no timeout frame: the run is not over");
        assertEquals(ParkedRuns.State.PARKED, parkedRuns().state(runId).orElseThrow());
        assertEquals(1, journal.count("releaseLease:"));
    }

    @Test
    void aBodyThatIgnoresTheParkStillHasItsLeaseGivenBack() throws Exception {
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.LOOP;
        var handler = ParkTestSupport.deployParking(node, TURN_MILLIS);
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 2"));
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        ParkTestSupport.questionShownTo(node, alice);
        assertEquals(ParkedRuns.State.PARKING, parkedRuns().state(runId).orElseThrow(),
                "the body still holds its thread, so its drive has not ended");

        // The watchdog waits for the unwind, interrupts, waits again, then ends the drive itself.
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        while (journal.count("releaseLease:") == 0 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(1, journal.count("releaseLease:"), journal.log.toString());
        assertEquals(ParkedRuns.State.PARKED, parkedRuns().state(runId).orElseThrow());
        assertTrue(ParkTestSupport.ParkingEndpoint.promptThread.isAlive(), "the zombie still runs");
        assertTrue(ParkTestSupport.ParkingEndpoint.OUTCOMES.stream()
                .anyMatch(o -> o instanceof InterruptedException), "it was interrupted first");

        ParkTestSupport.ParkingEndpoint.stopLoop.countDown();
        DurableEndpointHarness.awaitEnd(ParkTestSupport.ParkingEndpoint.promptThread);
        Thread.sleep(100);
        assertEquals(1, journal.count("releaseLease:"), "its own unwind ends nothing more: " + journal.log);
        assertEquals(0, journal.count("markTerminal:"));
        assertEquals(List.of("streaming-text:before "), node.frames(alice));
    }

    @Test
    void aParkStillBeingRecordedWhenTheTimeoutHitsCompletes() throws Exception {
        var hold = new CountDownLatch(1);
        timers.holdArm = hold;
        var handler = ParkTestSupport.deployParking(node, TURN_MILLIS);
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 3"));
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        assertTrue(timers.armEntered.await(10, TimeUnit.SECONDS));

        // The timeout passes while the park arms its timer.
        Thread.sleep(TURN_MILLIS * 2);
        assertEquals(ParkedRuns.State.PARKING, parkedRuns().state(runId).orElseThrow());
        hold.countDown();

        DurableEndpointHarness.awaitThat(() -> parkedRuns().state(runId).orElse(null) == ParkedRuns.State.PARKED,
                "the park completes");
        DurableEndpointHarness.awaitEnd(ParkTestSupport.ParkingEndpoint.promptThread);
        Thread.sleep(TURN_MILLIS);
        assertEquals(1, journal.count("releaseLease:"), journal.log.toString());
        assertTrue(node.frames(alice).stream().noneMatch(f -> f.startsWith("error")),
                "the timeout wrote no frame into a run that parked: " + node.frames(alice));
        assertTrue(node.written(alice).stream().anyMatch(f -> f.contains("ai.run.parked")));
    }
}
