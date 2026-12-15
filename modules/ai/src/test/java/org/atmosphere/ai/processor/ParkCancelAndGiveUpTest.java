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
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.ParkRecord;
import org.atmosphere.ai.resume.ParkTimers;
import org.atmosphere.ai.resume.ParkWakes;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.ai.resume.RunRegistries;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A parked run ended without its question's answer: by an operator's cancel,
 * which fails the question and the run, ends the run with a {@code cancelled}
 * frame and frees its place and timer; and by the give-up, a run whose timer
 * fired in vain for a day with nothing here to wake it, a day past its
 * question's deadline, which ends it failed with an {@code error} frame rather
 * than keeping it forever. A first fire that finds it that late (the node was
 * down) gives nothing up: nothing was tried meanwhile.
 */
class ParkCancelAndGiveUpTest {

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
        handler = ParkTestSupport.deployParking(node, 30_000L);
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    private String[] parked() throws InterruptedException {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        return new String[] {runId, id};
    }

    private void endedFailed(String runId, String id, String frameType) throws InterruptedException {
        var buffer = RunRegistries.of(node.config()).lookupReplayable(runId).orElseThrow().replayBuffer();
        var step = ParkTestSupport.stepKey(journal, runId);
        assertTrue(journal.log.contains("markFailed:" + step), journal.log.toString());
        assertEquals(1, journal.count("markTerminal:FAILED"), journal.log.toString());
        assertEquals(0, journal.count("markTerminal:COMMITTED"), journal.log.toString());
        assertFalse(timers.armed.containsKey(runId), "its timer is cancelled");
        assertTrue(DurableRuns.of(node.config()).parkedRuns().state(runId).isEmpty(), "its place is free");
        assertFalse(HumanInputs.of(node.config()).isParked(id), "its question is gone");
        node.awaitRunEnd(runId);
        var events = buffer.snapshot();
        assertEquals(frameType, events.get(events.size() - 1).type(), events.toString());
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "its body was not driven on");
        assertTrue(journal.claimLease(runId, "probe", Duration.ofMinutes(1)), "its lease was given back");
        journal.releaseLease(runId, "probe");
    }

    @Test
    void anOperatorsCancelEndsTheParkedRunCancelledOnce() throws Exception {
        var parked = parked();
        var runId = parked[0];
        var id = parked[1];
        var wakes = DurableRuns.of(node.config()).parkWakes();

        assertEquals(ParkWakes.CancelOutcome.CANCELLED, wakes.cancel(runId));

        endedFailed(runId, id, "cancelled");
        assertEquals(ParkWakes.CancelOutcome.NOT_PARKED, wakes.cancel(runId), "ended once");
        assertEquals(HumanInputs.AnswerOutcome.UNKNOWN, HumanInputs.of(node.config()).answer(
                "/__approval/" + id + "/respond \"late\"", new HumanInputs.Answerer("alice", "c1", Set.of())),
                "a late answer finds no question");
        assertEquals(ParkWakes.CancelOutcome.NOT_PARKED, wakes.cancel("no-such-run"));
    }

    @Test
    void aRunNothingCouldWakeUntilADayPastItsDeadlineIsEndedFailed() throws Exception {
        var parked = parked();
        var runId = parked[0];
        var id = parked[1];
        var step = ParkTestSupport.stepKey(journal, runId);
        handler.destroy();
        // Its question's deadline, as the journal holds it, passed more than a day ago.
        var parkKey = EffectKeys.humanInputPark(step);
        var longAgo = Instant.now().minus(ParkWakes.GIVE_UP_AFTER).minus(Duration.ofHours(1));
        journal.onFold = r -> r.idempotencyKey().equals(parkKey)
                ? new EffectRecord(r.runId(), r.seq(), r.kind(), r.idempotencyKey(), r.status(), r.requestDigest(),
                        new ParkRecord(id, longAgo).encode(), r.recordedAt())
                : r;
        // A first fire this late only backs off: nothing tried to wake it meanwhile.
        timers.fire(runId);
        DurableEndpointHarness.awaitThat(() -> timers.armed.containsKey(runId), "armed again: " + timers.calls);
        assertEquals(1, timers.armed.get(runId).attempt(), timers.calls.toString());
        assertEquals(0, journal.count("markTerminal:"), journal.log.toString());
        assertTrue(DurableRuns.of(node.config()).parkedRuns().state(runId).isPresent(), "still held");

        // Its timer fired in vain for a day since: 160 re-arms of at most 10 minutes each.
        timers.armed.put(runId, new ParkTimers.Armed(runId, DurableEndpointHarness.PATH, Instant.now(), 160));
        timers.fire(runId);

        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:FAILED") == 1, journal.log.toString());
        endedFailed(runId, id, "error");
    }
}
