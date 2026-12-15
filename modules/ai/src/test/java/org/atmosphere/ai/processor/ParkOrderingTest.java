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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A park is made durable in order, holding the run's lease: the timer is
 * armed, then the question registered parked, then the park record committed,
 * and only then is the lease given back. A step that fails undoes the ones
 * before it, and the question waits live.
 */
class ParkOrderingTest {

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

    @Test
    void theTimerTheQuestionAndTheRecordComeBeforeTheLeaseIsGivenBack() throws Exception {
        var inputs = HumanInputs.of(node.config());
        var seen = new CopyOnWriteArrayList<String>();
        timers.onArm = runId -> {
            seen.add("arm, questions pending: " + inputs.pendingCount());
            // Another owner's claim fails while the run's drive holds its lease.
            seen.add("arm, lease free: " + journal.delegate.claimLease(runId, "probe", Duration.ofMinutes(1)));
        };
        journal.beforeCommitIfPending = key -> {
            if (journal.log.stream().anyMatch(e -> e.startsWith("append:HUMAN_INPUT:")
                    && e.endsWith(key)) && journal.count("append:HUMAN_INPUT:") == 2) {
                seen.add("record, question parked: " + (inputs.pendingCount() == 1));
            }
        };
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 42"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> journal.count("releaseLease:") == 1, "the lease is given back");

        assertEquals(List.of("arm, questions pending: 0", "arm, lease free: false", "record, question parked: true"),
                seen, "armed before the question was registered, the lease held; registered before the record");
        var stepKey = ParkTestSupport.stepKey(journal, runId);
        var parkKey = EffectKeys.humanInputPark(stepKey);
        var afterSeed = journal.log.subList(journal.log.indexOf("append:HUMAN_INPUT:" + stepKey), journal.log.size());
        assertEquals(List.of("append:HUMAN_INPUT:" + stepKey, "append:HUMAN_INPUT:" + parkKey,
                "commitIfPending:" + parkKey, "releaseLease:node-a"), afterSeed,
                "the step pending, the park record committed, then the lease given back; nothing ends the run");
        assertTrue(HumanInputs.of(node.config()).isParked(id));
    }

    @Test
    void aTimerThatCannotBeArmedLeavesTheQuestionLive() throws Exception {
        timers.failArm = new IllegalStateException("timer store full");
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);

        var inputs = HumanInputs.of(node.config());
        assertTrue(inputs.isPending(id) && !inputs.isParked(id), "the question waits live");
        assertEquals(0, DurableRuns.of(node.config()).parkedRuns().count(), "the slot is given back");
        assertFalse(journal.lookupCommitted(runId, EffectKeys.humanInputPark(ParkTestSupport.stepKey(journal, runId)))
                .isPresent(), "no park record");
        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"yes\""));
        node.awaitTerminal(alice);
        assertTrue(node.frames(alice).contains("streaming-text:ended Given[answer=yes, answeredBy=alice]"),
                node.frames(alice).toString());
        assertTrue(journal.lookupCommitted(runId, ParkTestSupport.stepKey(journal, runId)).isPresent(),
                "the live answer is recorded on the step the park recorded");
    }

    @Test
    void aQuestionThatCannotBeRegisteredParkedCancelsItsTimer() throws Exception {
        // The application shuts its question registry while the run arms its timer.
        timers.onArm = runId -> HumanInputs.of(node.config()).close();
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 2"));
        node.awaitTerminal(alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);

        assertTrue(timers.calls.equals(List.of("arm:" + runId, "cancel:" + runId)), timers.calls.toString());
        assertTrue(timers.armed.isEmpty());
        assertEquals(0, DurableRuns.of(node.config()).parkedRuns().count());
        assertTrue(node.frames(alice).contains("streaming-text:ended Withdrawn[reason=OPERATOR]"),
                node.frames(alice).toString());
        var stepKey = ParkTestSupport.stepKey(journal, runId);
        assertFalse(journal.lookupCommitted(runId, EffectKeys.humanInputPark(stepKey)).isPresent(), "no park record");
        assertTrue(journal.fold(runId).stream().anyMatch(e -> e.idempotencyKey().equals(stepKey)
                && e.status() == EffectStatus.FAILED), "the withdrawn step is marked failed, so a resume asks it");
    }

    @Test
    void aParkRecordThatCannotBeCommittedUndoesThePark() throws Exception {
        journal.failAppend = key -> journal.count("append:HUMAN_INPUT:") >= 2;
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 3"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);

        var inputs = HumanInputs.of(node.config());
        assertTrue(inputs.isPending(id) && !inputs.isParked(id), "the question waits live");
        assertEquals(List.of("arm:" + runId, "cancel:" + runId), timers.calls);
        assertTrue(DurableRuns.of(node.config()).parkedRuns().state(runId).isEmpty());
        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"yes\""));
        node.awaitTerminal(alice);
        assertTrue(node.frames(alice).contains("streaming-text:ended Given[answer=yes, answeredBy=alice]"),
                node.frames(alice).toString());
        assertFalse(node.written(alice).stream().anyMatch(f -> f.contains("ai.run.parked")));
        assertEquals(ParkedRuns.DEFAULT_MAX_PARKED_RUNS, DurableRuns.of(node.config()).parkedRuns().capacity());
    }
}
