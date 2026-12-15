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

import org.atmosphere.ai.InMemoryConversationMemory;
import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.ParkTimers;
import org.atmosphere.ai.resume.ParkedRuns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * A run parked on one node is restored by another over the same journal once
 * the first is gone: the second finds it among the journal's pending steps,
 * arms its timer again (a timer lost with the first node is not needed), and
 * drives its body until it parks again on the same question, which its owner
 * answers there. A timer firing before the node's endpoint is deployed is
 * armed again; a deadline that passed while no node held the run expires it;
 * an answer recorded before the first node could wake the run, its timer lost,
 * is found by the reconcile pass, or by a resume it refuses, and the run
 * driven on to its end; a run parked on a later question is not driven on for
 * an earlier one's answer.
 */
class ParkRestoreTest {

    private ParkTestSupport.LoggingJournal journal;
    private DurableEndpointHarness first;
    private DurableEndpointHarness second;
    private Instant firstDeadline;

    @BeforeEach
    void setUp() {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new ParkTestSupport.LoggingJournal();
        first = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5), true, Map.of());
        second = new DurableEndpointHarness(journal, "node-b", Duration.ofMinutes(5), true, Map.of());
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        second.close();
        first.close();
    }

    /** Park a run of alice on the first node, then take that node down. */
    private String[] parkThenLoseTheFirstNode(long turnMillis) throws Exception {
        ParkTestSupport.installTimers(first);
        var handler = ParkTestSupport.deployParking(first, turnMillis);
        var alice = first.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order"));
        var id = ParkTestSupport.questionShownTo(first, alice);
        var runId = ParkTestSupport.runIdShownTo(first, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(first.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        firstDeadline = DurableRuns.of(first.config()).parkedRuns().lookup(runId).orElseThrow().deadline();
        first.close();
        return new String[] {runId, id};
    }

    private void awaitParkedOnSecond(String runId) throws InterruptedException {
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(second.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks again on the second node");
    }

    @Test
    void aRunParkedOnALostNodeIsRestoredParkedAgainAndAnsweredOnAnother() throws Exception {
        var parked = parkThenLoseTheFirstNode(30_000L);
        var runId = parked[0];
        var id = parked[1];
        var deadline = firstDeadline;
        var timers = ParkTestSupport.installTimers(second);
        var handler = ParkTestSupport.deployParking(second, 30_000L);

        awaitParkedOnSecond(runId);
        var again = DurableRuns.of(second.config()).parkedRuns().lookup(runId).orElseThrow();
        assertEquals(id, again.requestId(), "the same question id");
        assertEquals(deadline, again.deadline(), "its first deadline, not one counted from the restore");
        assertEquals(deadline, timers.armed.get(runId).fireAt());
        assertTrue(timers.armed.containsKey(runId), "its timer is armed on the node that holds it");
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "restored by driving its body to the question");
        assertTrue(HumanInputs.of(second.config()).isParked(id), "the same question, parked here");
        assertTrue(ParkTestSupport.ParkingEndpoint.OUTCOMES.isEmpty(), "nothing answered it");

        var alice = second.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"ship\""));

        second.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        assertEquals("ship", assertInstanceOf(HumanAnswer.Given.class,
                ParkTestSupport.ParkingEndpoint.OUTCOMES.get(0)).answer());
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(second.config()).parkedRuns().count() == 0, "freed");
    }

    @Test
    void aTimerFiringBeforeTheEndpointIsDeployedIsArmedAgainAndTheRunRestoredOnceItIs() throws Exception {
        var parked = parkThenLoseTheFirstNode(30_000L);
        var runId = parked[0];
        var timers = ParkTestSupport.installTimers(second);

        timers.handler.accept(new ParkTimers.Armed(runId, DurableEndpointHarness.PATH, Instant.now(), 0));

        DurableEndpointHarness.awaitThat(() -> timers.armed.containsKey(runId), "armed again, not lost");
        assertEquals(1, timers.armed.get(runId).attempt());
        assertTrue(DurableRuns.of(second.config()).parkedRuns().state(runId).isEmpty(), "nothing holds it yet");
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get());

        ParkTestSupport.deployParking(second, 30_000L);
        awaitParkedOnSecond(runId);
    }

    @Test
    void aDeadlineThatPassedWhileNoNodeHeldTheRunExpiresItsQuestion() throws Exception {
        ParkTestSupport.ParkingEndpoint.timeout = Duration.ofMillis(1_500);
        var parked = parkThenLoseTheFirstNode(3_000L);
        var runId = parked[0];
        Thread.sleep(1_600);
        var timers = ParkTestSupport.installTimers(second);
        ParkTestSupport.deployParking(second, 3_000L);

        DurableEndpointHarness.awaitThat(() -> timers.armed.containsKey(runId), "its timer is armed again");
        assertTrue(DurableRuns.of(second.config()).parkedRuns().state(runId).isEmpty(),
                "a question past its deadline is not asked again");
        timers.fire(runId);

        second.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        assertInstanceOf(HumanAnswer.Expired.class, ParkTestSupport.ParkingEndpoint.OUTCOMES.get(0));
    }

    @Test
    void anAnswerRecordedBeforeTheFirstNodeCouldWakeTheRunIsReadBackByTheRestore() throws Exception {
        var parked = parkThenLoseTheFirstNode(30_000L);
        var runId = parked[0];
        var step = ParkTestSupport.stepKey(journal, runId);
        // The first node recorded the answer, then was lost before it woke the
        // run, and its timer with it: nothing fires for the run.
        assertTrue(journal.commitIfPending(runId, step,
                HumanInputs.recordedAnswer(new HumanAnswer.Given<>("ship", "alice"))));
        var timers = ParkTestSupport.installTimers(second);
        ParkTestSupport.deployParking(second, 30_000L);

        // The reconcile pass finds it among the committed questions of runs not
        // finished, and drives it on, with no timer fire.
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:" + EffectStatus.COMMITTED) == 1,
                journal.log.toString());
        assertEquals("ship", assertInstanceOf(HumanAnswer.Given.class,
                ParkTestSupport.ParkingEndpoint.OUTCOMES.get(0)).answer());
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "driven on once");
        assertTrue(timers.calls.contains("arm:" + runId), "its lost timer is armed again: " + timers.calls);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(second.config()).parkedRuns().count() == 0, "freed");
        DurableEndpointHarness.awaitThat(() -> !timers.armed.containsKey(runId), "its timer goes with the run");

        // A later pass finds nothing: the run's park is closed and the run finished.
        assertEquals(0, DurableRuns.of(second.config()).parkWakes().reconcile());
        Thread.sleep(200);
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "not driven again");
    }

    @Test
    void aResumeRefusedForARunWhoseQuestionEndedDrivesItOnWhenItsTimerWasLost() throws Exception {
        // A journal that cannot list committed steps: only the refused resume
        // can find the run (no reconcile pass does).
        var blind = new ParkTestSupport.ParkableJournal(journal.delegate) {
            @Override
            public boolean listsCommittedSteps() {
                return false;
            }
        };
        var third = new DurableEndpointHarness(blind, "node-c", Duration.ofMinutes(5), true, Map.of());
        try {
            var parked = parkThenLoseTheFirstNode(30_000L);
            var runId = parked[0];
            assertTrue(journal.commitIfPending(runId, ParkTestSupport.stepKey(journal, runId),
                    HumanInputs.recordedAnswer(new HumanAnswer.Given<>("ship", "alice"))));
            var timers = ParkTestSupport.installTimers(third);
            ParkTestSupport.deployParking(third, 30_000L);
            Thread.sleep(200);
            assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "nothing found it yet");
            assertTrue(timers.armed.isEmpty(), "no timer: " + timers.calls);

            var resumed = DurableRuns.of(third.config()).resumer()
                    .resumeAsAdmin(runId, new org.atmosphere.ai.resume.CapturingRunSession(runId));

            assertEquals(org.atmosphere.ai.resume.DurableRunResumer.Status.NOT_FOUND, resumed,
                    "a run its park holds is not resumed");
            DurableEndpointHarness.awaitThat(() -> ParkTestSupport.ParkingEndpoint.OUTCOMES.size() == 1,
                    "driven on by its park");
            assertEquals("ship", assertInstanceOf(HumanAnswer.Given.class,
                    ParkTestSupport.ParkingEndpoint.OUTCOMES.get(0)).answer());
            assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "driven on once");
            assertTrue(timers.calls.contains("arm:" + runId), "its timer is armed again: " + timers.calls);
            DurableEndpointHarness.awaitThat(() -> DurableRuns.of(third.config()).parkedRuns().count() == 0,
                    "freed");
        } finally {
            third.close();
        }
    }

    @Test
    void aRestoredRunEndingKeepsTheMemoryAnotherRestoredRunOfTheConnectionGoesOnWithThenClearsIt()
            throws Exception {
        ParkTestSupport.installTimers(first);
        var handler = ParkTestSupport.deployParking(first, 30_000L);
        var alice = first.connection("alice");
        var parkedFirst = DurableRuns.of(first.config()).parkedRuns();
        assertTrue(handler.dispatchPrompt(alice, "order A"));
        DurableEndpointHarness.awaitThat(() -> parkedFirst.count() == 1
                && parkedFirst.list().get(0).state() == ParkedRuns.State.PARKED, "the first run parks");
        var runA = parkedFirst.list().get(0).runId();
        assertTrue(handler.dispatchPrompt(alice, "order B"));
        DurableEndpointHarness.awaitThat(() -> parkedFirst.count() == 2
                && parkedFirst.list().stream().allMatch(p -> p.state() == ParkedRuns.State.PARKED),
                "the second parks");
        var runB = parkedFirst.list().stream().filter(p -> !p.runId().equals(runA)).findFirst().orElseThrow()
                .runId();
        // The first run's answer is recorded, then its node is lost before it wakes the run.
        assertTrue(journal.commitIfPending(runA, ParkTestSupport.stepKey(journal, runA),
                HumanInputs.recordedAnswer(new HumanAnswer.Given<>("ship", "alice"))));
        first.close();

        var memory = spy(new InMemoryConversationMemory());
        ParkTestSupport.installTimers(second);
        var restored = second.deploy(ParkTestSupport.ParkingEndpoint.class, ParkTestSupport.PARAMETERS,
                new DurableEndpointHarness.StubRuntime(), memory,
                Map.of(HumanDesk.class, HumanDesk.of(second.config())), 30_000L);
        var parked = DurableRuns.of(second.config()).parkedRuns();
        second.awaitRunEnd(runA);
        DurableEndpointHarness.awaitThat(() -> !parked.holds(runA), "the first run is driven on to its end");
        awaitParkedOnSecond(runB);
        var b = parked.lookup(runB).orElseThrow();
        assertEquals(alice.uuid(), b.memoryKey(), "the second goes on with the same conversation");
        Thread.sleep(200);
        verify(memory, never()).clear(alice.uuid());

        // The second run ends too: the conversation nothing goes on with any more goes.
        var back = second.connection("alice");
        assertTrue(restored.dispatchPrompt(back, "/__approval/" + b.requestId() + "/respond \"ship\""));
        second.awaitRunEnd(runB);
        verify(memory, timeout(5_000)).clear(alice.uuid());
    }

    @Test
    void aRunParkedOnItsSecondQuestionIsNotDrivenOnForItsFirstAnswer() throws Exception {
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.TWO_QUESTIONS;
        ParkTestSupport.installTimers(first);
        var handler = ParkTestSupport.deployParking(first, 30_000L);
        var alice = first.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order"));
        var firstId = ParkTestSupport.questionShownTo(first, alice);
        var runId = ParkTestSupport.runIdShownTo(first, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(first.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "parks on its first question");
        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + firstId + "/respond \"ship\""));
        DurableEndpointHarness.awaitThat(() -> ParkTestSupport.ParkingEndpoint.PROMPTS.get() == 2
                && DurableRuns.of(first.config()).parkedRuns().state(runId).orElse(null)
                == ParkedRuns.State.PARKED, "parks again, on its second question");
        first.close();

        var timers = ParkTestSupport.installTimers(second);
        ParkTestSupport.deployParking(second, 30_000L);
        awaitParkedOnSecond(runId);
        Thread.sleep(300);

        // Restored once, to its second question; its first question's answer
        // does not drive it on to the end.
        assertEquals(3, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "restored once");
        assertEquals(0, journal.count("markTerminal"), "not finished: " + journal.log);
        var again = DurableRuns.of(second.config()).parkedRuns().lookup(runId).orElseThrow();
        assertTrue(HumanInputs.of(second.config()).isParked(again.requestId()), "waits on its second question");
        assertFalse(firstId.equals(again.requestId()), "not its first question");
        assertTrue(timers.armed.containsKey(runId));
    }

    @Test
    void aRunWhoseLaterQuestionPassedItsDeadlineIsExpiredByItsTimerNotDrivenOnForAnEarlierAnswer()
            throws Exception {
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.TWO_QUESTIONS;
        ParkTestSupport.ParkingEndpoint.timeout = Duration.ofMillis(1_500);
        ParkTestSupport.installTimers(first);
        var handler = ParkTestSupport.deployParking(first, 3_000L);
        var alice = first.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order"));
        var firstId = ParkTestSupport.questionShownTo(first, alice);
        var runId = ParkTestSupport.runIdShownTo(first, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(first.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "parks on its first question");
        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + firstId + "/respond \"ship\""));
        DurableEndpointHarness.awaitThat(() -> ParkTestSupport.ParkingEndpoint.PROMPTS.get() == 2
                && DurableRuns.of(first.config()).parkedRuns().state(runId).orElse(null)
                == ParkedRuns.State.PARKED, "parks again, on its second question");
        first.close();
        Thread.sleep(1_600);

        var timers = ParkTestSupport.installTimers(second);
        ParkTestSupport.deployParking(second, 3_000L);
        DurableEndpointHarness.awaitThat(() -> timers.armed.containsKey(runId), "its timer is armed again");
        Thread.sleep(300);

        // Its first question is committed, the run not finished: still, its last
        // park waits on the second question, so nothing drives it on.
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "not driven on for its first answer");
        assertTrue(DurableRuns.of(second.config()).parkedRuns().state(runId).isEmpty(), "nothing holds it");

        timers.fire(runId);

        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        // Each drive replays the first answer; the last one expires the second question.
        var outcomes = ParkTestSupport.ParkingEndpoint.OUTCOMES;
        assertEquals(3, outcomes.size(), outcomes.toString());
        assertInstanceOf(HumanAnswer.Expired.class, outcomes.get(2));
        assertEquals(3, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "driven once more, by its timer");
    }
}
