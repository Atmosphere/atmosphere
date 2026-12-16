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
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.ParkTimers;
import org.atmosphere.ai.resume.ParkWakes;
import org.atmosphere.ai.resume.ParkedRuns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a parked run's end holds against what races it: a timer firing after
 * the run finished, an answer recorded while the park is undone, an operator
 * cancel on a read the run outdated, an answer while a cancel is recorded, a
 * question asked after its turn timed out, a timer that could not be armed,
 * an answer whose commit another writer won, and a restart with parking
 * turned off.
 */
class ParkEndRacesTest {

    private ParkTestSupport.LoggingJournal journal;
    private DurableEndpointHarness node;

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

    private static HumanInputs.Answerer alice() {
        return new HumanInputs.Answerer("alice", "c1", Set.of());
    }

    /** Park a run of alice on {@code on}; returns its run id and question id. */
    private static String[] park(DurableEndpointHarness on, AiEndpointHandler handler) throws Exception {
        var alice = on.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(on, alice);
        var runId = ParkTestSupport.runIdShownTo(on, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(on.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        return new String[] {runId, id};
    }

    @Test
    void aTimerFiringAfterTheRunFinishedDrivesNothingAndLeavesItCommitted() throws Exception {
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var parked = park(node, handler);
        var runId = parked[0];
        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED, HumanInputs.of(node.config())
                .answer("/__approval/" + parked[1] + "/respond \"ship\"", alice()));
        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, "ends");
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().count() == 0, "freed");
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get());

        // A fire whose re-arm raced the run's end, or that a crash kept armed.
        for (int fire = 0; fire < 3; fire++) {
            timers.handler.accept(new ParkTimers.Armed(runId, DurableEndpointHarness.PATH, Instant.now(), fire));
            Thread.sleep(300);
        }

        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "the finished body is not driven again");
        assertEquals(0, journal.count("markTerminal:FAILED"), "the committed run is not turned failed: "
                + journal.log);
        assertEquals(1, journal.count("markTerminal:COMMITTED"));
        assertFalse(timers.armed.containsKey(runId), "nothing is armed again for a finished run");
        assertFalse(DurableRuns.of(node.config()).parkedRuns().holds(runId));
    }

    @Test
    void anAnswerRecordedWhileTheParkIsUndoneIsTheOneTheBodyGoesOnWith() throws Exception {
        answerRecordedWhileTheParkIsUndone(false);
    }

    @Test
    void anAnswerRecordedWhileTheParkIsUndoneWinsOverAnInterruptOfThePromptThread() throws Exception {
        answerRecordedWhileTheParkIsUndone(true);
    }

    private void answerRecordedWhileTheParkIsUndone(boolean interrupt) throws Exception {
        ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 4_000L);
        var inputs = HumanInputs.of(node.config());
        var alice = node.connection("alice");
        var settleEntered = new CountDownLatch(1);
        var settleGo = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        var stepKey = new AtomicReference<String>();
        var outcome = new AtomicReference<HumanInputs.AnswerOutcome>();
        journal.beforeCommitIfPending = key -> {
            if (first.compareAndSet(true, false)) {
                // The park record, on the prompt thread: an answer arrives, then the record fails.
                var step = journal.log.stream().filter(l -> l.startsWith("append:HUMAN_INPUT:")).findFirst()
                        .orElseThrow().substring("append:HUMAN_INPUT:".length());
                stepKey.set(step);
                var id = "hin_" + step.substring(0, 24);
                Thread.ofVirtual().start(() -> outcome.set(inputs.answer("/__approval/" + id + "/respond \"ship\"",
                        alice())));
                try {
                    settleEntered.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (interrupt) {
                    // As a cancel of the run does to its prompt thread.
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("injected: the park record could not be committed");
            }
            if (key.equals(stepKey.get())) {
                settleEntered.countDown();
                try {
                    settleGo.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        assertTrue(settleEntered.await(5, TimeUnit.SECONDS), "the answer is being recorded");
        var id = "hin_" + stepKey.get().substring(0, 24);
        // Give an undo that does not wait for the answer the time to ask live.
        var until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (!(inputs.isPending(id) && !inputs.isParked(id)) && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        settleGo.countDown();

        var runId = ParkTestSupport.runIdShownTo(node, alice);
        node.awaitRunEnd(runId);
        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED, outcome.get());
        var outcomes = ParkTestSupport.ParkingEndpoint.OUTCOMES;
        assertEquals("ship", assertInstanceOf(HumanAnswer.Given.class, outcomes.get(0)).answer(),
                "the acknowledged answer is the one the body goes on with: " + outcomes);
        assertTrue(journal.lookupCommitted(runId, stepKey.get()).orElseThrow().resultPayload().contains("ship"));
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get());
    }

    @Test
    void aCancelOnAReadTheRunOutdatedChangesNothing() throws Exception {
        ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var parked = park(node, handler);
        var runId = parked[0];
        var step = ParkTestSupport.stepKey(journal, runId);
        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED, HumanInputs.of(node.config())
                .answer("/__approval/" + parked[1] + "/respond \"ship\"", alice()));
        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, "ends");
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().count() == 0, "freed");

        // The cancel's first read is from before the answer: the question open, the park not closed.
        var closedKey = EffectKeys.humanInputParkClosed(step);
        var staleReads = new AtomicInteger(1);
        var stale = new AtomicBoolean();
        journal.onFold = r -> {
            if (r.idempotencyKey().equals(step)) {
                stale.set(staleReads.getAndDecrement() > 0);
                return stale.get() ? withStatus(r, EffectStatus.PENDING) : r;
            }
            return stale.get() && r.idempotencyKey().equals(closedKey) ? withStatus(r, EffectStatus.FAILED) : r;
        };

        assertEquals(ParkWakes.CancelOutcome.NOT_PARKED, DurableRuns.of(node.config()).parkWakes().cancel(runId));
        assertEquals(0, journal.count("markTerminal:FAILED"), "the finished run stays committed: " + journal.log);
        assertEquals(0, journal.count("markFailed:"));
        assertFalse(DurableRuns.of(node.config()).parkedRuns().holds(runId));
    }

    @Test
    void aGiveUpOnAReadTheRunOutdatedChangesNothing() throws Exception {
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var parked = park(node, handler);
        var runId = parked[0];
        var step = ParkTestSupport.stepKey(journal, runId);
        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED, HumanInputs.of(node.config())
                .answer("/__approval/" + parked[1] + "/respond \"ship\"", alice()));
        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, "ends");
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().count() == 0, "freed");
        handler.destroy();

        // The fire's first read is from before the answer, its deadline a day and more ago.
        var parkKey = EffectKeys.humanInputPark(step);
        var closedKey = EffectKeys.humanInputParkClosed(step);
        var longAgo = Instant.now().minus(ParkWakes.GIVE_UP_AFTER).minus(Duration.ofHours(1));
        var staleReads = new AtomicInteger(1);
        var stale = new AtomicBoolean();
        journal.onFold = r -> {
            if (r.idempotencyKey().equals(step)) {
                stale.set(staleReads.getAndDecrement() > 0);
                return stale.get() ? withStatus(r, EffectStatus.PENDING) : r;
            }
            if (stale.get() && r.idempotencyKey().equals(parkKey)) {
                return new EffectRecord(r.runId(), r.seq(), r.kind(), r.idempotencyKey(), r.status(),
                        r.requestDigest(), new org.atmosphere.ai.resume.ParkRecord(parked[1], longAgo).encode(),
                        r.recordedAt());
            }
            return stale.get() && r.idempotencyKey().equals(closedKey) ? withStatus(r, EffectStatus.FAILED) : r;
        };
        var claims = journal.count("claimLease:");

        // Its timer has fired in vain for a day: 160 re-arms of at most 10 minutes each.
        timers.handler.accept(new ParkTimers.Armed(runId, DurableEndpointHarness.PATH, Instant.now(), 160));

        DurableEndpointHarness.awaitThat(() -> journal.count("claimLease:") > claims, "the give-up takes the lease");
        Thread.sleep(200);
        assertEquals(0, journal.count("markTerminal:FAILED"), "the finished run stays committed: " + journal.log);
        assertEquals(0, journal.count("markFailed:"));
    }

    private static EffectRecord withStatus(EffectRecord r, EffectStatus status) {
        return new EffectRecord(r.runId(), r.seq(), r.kind(), r.idempotencyKey(), status, r.requestDigest(),
                r.resultPayload(), r.recordedAt());
    }

    @Test
    void anAnswerWhileACancelIsRecordedIsToldToTryAgain() throws Exception {
        ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var parked = park(node, handler);
        var runId = parked[0];
        var inCancel = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        var hold = new AtomicBoolean(true);
        journal.beforeClaimLease = id -> {
            if (id.equals(runId) && hold.compareAndSet(true, false)) {
                inCancel.countDown();
                try {
                    go.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        var cancelled = new AtomicReference<ParkWakes.CancelOutcome>();
        var canceller = Thread.ofVirtual().start(() -> cancelled.set(
                DurableRuns.of(node.config()).parkWakes().cancel(runId)));
        assertTrue(inCancel.await(5, TimeUnit.SECONDS));

        assertEquals(HumanInputs.AnswerOutcome.BUSY, HumanInputs.of(node.config())
                .answer("/__approval/" + parked[1] + "/respond \"ship\"", alice()),
                "the cancel may still fail: the answer is not refused for good");

        go.countDown();
        canceller.join(10_000);
        assertEquals(ParkWakes.CancelOutcome.CANCELLED, cancelled.get());
    }

    @Test
    void aQuestionAskedOnceItsTurnsDeadlinePassedDoesNotPark() throws Exception {
        // The watchdog has not ended the turn yet: its session is open, its deadline gone.
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.PAST_DEADLINE_ASK;
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));

        var runs = DurableRuns.of(node.config());
        DurableEndpointHarness.awaitThat(() -> runs.parkedRuns().count() > 0
                || !ParkTestSupport.ParkingEndpoint.OUTCOMES.isEmpty(), "the late question ends or parks");
        assertEquals(0, runs.parkedRuns().count(), "no park for a turn past its deadline");
        assertTrue(timers.armed.isEmpty(), "no timer for it: " + timers.calls);
        assertInstanceOf(HumanAnswer.Expired.class, ParkTestSupport.ParkingEndpoint.OUTCOMES.get(0),
                "no time was left to ask it");
    }

    @Test
    void aHeldRunWhoseTimerCouldNotBeArmedIsArmedByTheReconcilePass() throws Exception {
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var runId = park(node, handler)[0];
        var arms = timers.calls.stream().filter(("arm:" + runId)::equals).count();

        timers.failArm = new IllegalStateException("the timer store is full");
        timers.fire(runId);
        DurableEndpointHarness.awaitThat(() -> timers.calls.stream().filter(("arm:" + runId)::equals).count()
                > arms, "its early fire tries to arm it at its deadline");
        assertFalse(timers.armed.containsKey(runId), "no timer left");

        timers.failArm = null;
        var wakes = DurableRuns.of(node.config()).parkWakes();
        DurableEndpointHarness.awaitThat(() -> {
            wakes.reconcile();
            return timers.armed.containsKey(runId);
        }, "the reconcile pass arms it again");
        assertEquals(ParkedRuns.State.PARKED, DurableRuns.of(node.config()).parkedRuns().state(runId).orElseThrow());
    }

    @Test
    void anAnswerWhoseCommitAnotherWriterWonIsReportedAnsweredAndWakesNothing() throws Exception {
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var parked = park(node, handler);
        var runId = parked[0];
        var step = ParkTestSupport.stepKey(journal, runId);
        var expired = HumanInputs.recordedAnswer(new HumanAnswer.Expired<>(Instant.now()));
        journal.beforeCommitIfPending = key -> {
            if (key.equals(step)) {
                // Another node's expiry is committed first.
                journal.delegate.commit(runId, step, expired);
            }
        };
        var arms = timers.calls.size();

        assertEquals(HumanInputs.AnswerOutcome.ALREADY_ANSWERED, HumanInputs.of(node.config())
                .answer("/__approval/" + parked[1] + "/respond \"ship\"", alice()));
        assertEquals(expired, journal.lookupCommitted(runId, step).orElseThrow().resultPayload(),
                "the answer did not overwrite what won");
        assertEquals(ParkedRuns.State.PARKED, DurableRuns.of(node.config()).parkedRuns().state(runId).orElseThrow());
        Thread.sleep(200);
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "nothing woke the run");
        assertEquals(arms, timers.calls.size(), "nothing armed it to wake: " + timers.calls);
    }

    @Test
    void aRunParkedBeforeARestartWithParkingTurnedOffParksAgain() throws Exception {
        ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var parked = park(node, handler);
        var runId = parked[0];
        node.close();

        var restarted = new DurableEndpointHarness(journal, "node-b", Duration.ofMinutes(5), true,
                Map.of(ParkedRuns.MAX_PARKED_RUNS_PROPERTY, "0"));
        try {
            ParkTestSupport.installTimers(restarted);
            ParkTestSupport.deployParking(restarted, 2_000L);
            var runs = DurableRuns.of(restarted.config());
            DurableEndpointHarness.awaitThat(() -> runs.parkedRuns().state(runId).orElse(null)
                    == ParkedRuns.State.PARKED, "the restored run parks again");
            Thread.sleep(2_500);
            assertTrue(HumanInputs.of(restarted.config()).isParked(parked[1]), "its question still waits, parked");
            assertTrue(ParkTestSupport.ParkingEndpoint.OUTCOMES.isEmpty(),
                    "its question did not expire with the turn: " + ParkTestSupport.ParkingEndpoint.OUTCOMES);
            assertFalse(DurableRuns.of(restarted.config()).parkingAvailable(), "no new question parks");
        } finally {
            restarted.close();
        }
    }
}
