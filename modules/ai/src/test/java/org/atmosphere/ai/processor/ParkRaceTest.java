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
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.ParkWakes;
import org.atmosphere.ai.resume.ParkedRuns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What ends a parked question races, a hundred times over: two answers sent at
 * once with the question's timer firing and a reconcile pass, then an answer
 * against an operator's cancel. Exactly one wins each race; the others are told the question was
 * answered already (or is not parked, or not known any more), or, racing the
 * winner's commit, to try again; the run is
 * driven on once and ends once, and it holds no place afterwards.
 */
class ParkRaceTest {

    private static final int ROUNDS = 100;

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

    private String[] park(int round) throws InterruptedException {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order " + round));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        return new String[] {runId, id};
    }

    private static Thread racer(CountDownLatch go, Runnable work) {
        return Thread.ofPlatform().start(() -> {
            try {
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            work.run();
        });
    }

    private void ended(String runId, EffectStatus terminal) throws InterruptedException {
        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId).isEmpty(),
                "run " + runId + " holds no place");
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:" + terminal) >= 1, journal.log.toString());
    }

    @Test
    void twoAnswersAFiringTimerAndAReconcileOneAnswerWinsAndTheRunGoesOnOnce() throws Exception {
        var inputs = HumanInputs.of(node.config());
        // A loser racing the winner's commit is told to try again (BUSY); one
        // arriving after it is told the question ended, or finds it gone.
        var losing = EnumSet.of(HumanInputs.AnswerOutcome.ALREADY_ANSWERED, HumanInputs.AnswerOutcome.UNKNOWN,
                HumanInputs.AnswerOutcome.BUSY);
        for (int round = 0; round < ROUNDS; round++) {
            var parked = park(round);
            var runId = parked[0];
            var id = parked[1];
            var prompts = ParkTestSupport.ParkingEndpoint.PROMPTS.get();
            var go = new CountDownLatch(1);
            var first = new AtomicReference<HumanInputs.AnswerOutcome>();
            var second = new AtomicReference<HumanInputs.AnswerOutcome>();
            var threads = List.of(
                    racer(go, () -> first.set(inputs.answer("/__approval/" + id + "/respond \"a\"",
                            new HumanInputs.Answerer("alice", "c1", Set.of())))),
                    racer(go, () -> second.set(inputs.answer("/__approval/" + id + "/respond \"b\"",
                            new HumanInputs.Answerer("alice", "c2", Set.of())))),
                    racer(go, () -> timers.fire(runId)),
                    racer(go, () -> DurableRuns.of(node.config()).parkWakes().reconcile()));
            go.countDown();
            for (var t : threads) {
                t.join(10_000);
            }
            var outcomes = List.of(first.get(), second.get());
            assertEquals(1, outcomes.stream().filter(o -> o == HumanInputs.AnswerOutcome.ACCEPTED).count(),
                    "round " + round + ": " + outcomes);
            assertTrue(outcomes.stream().allMatch(o -> o == HumanInputs.AnswerOutcome.ACCEPTED || losing.contains(o)),
                    "round " + round + ": " + outcomes);
            ended(runId, EffectStatus.COMMITTED);
            assertEquals(prompts + 1, ParkTestSupport.ParkingEndpoint.PROMPTS.get(),
                    "round " + round + ": the body was driven on once");
        }
        assertEquals(ROUNDS, journal.count("markTerminal:COMMITTED"));
        assertEquals(0, DurableRuns.of(node.config()).parkedRuns().count());
    }

    @Test
    void anAnswerAgainstACancelOneWinsAndTheRunEndsOnce() throws Exception {
        var inputs = HumanInputs.of(node.config());
        var wakes = DurableRuns.of(node.config()).parkWakes();
        var won = new ArrayList<String>();
        for (int round = 0; round < ROUNDS; round++) {
            var parked = park(round);
            var runId = parked[0];
            var id = parked[1];
            var go = new CountDownLatch(1);
            var answered = new AtomicReference<HumanInputs.AnswerOutcome>();
            var cancelled = new AtomicReference<ParkWakes.CancelOutcome>();
            var threads = List.of(
                    racer(go, () -> answered.set(inputs.answer("/__approval/" + id + "/respond \"a\"",
                            new HumanInputs.Answerer("alice", "c1", Set.of())))),
                    racer(go, () -> cancelled.set(wakes.cancel(runId))));
            go.countDown();
            for (var t : threads) {
                t.join(10_000);
            }
            var answerWon = answered.get() == HumanInputs.AnswerOutcome.ACCEPTED;
            var cancelWon = cancelled.get() == ParkWakes.CancelOutcome.CANCELLED;
            assertTrue(answerWon ^ cancelWon, "round " + round + ": exactly one wins: " + answered.get()
                    + " / " + cancelled.get());
            ended(runId, answerWon ? EffectStatus.COMMITTED : EffectStatus.FAILED);
            won.add(answerWon ? "answer" : "cancel");
        }
        assertEquals(ROUNDS, journal.count("markTerminal:"), "each run ended once: " + won);
        assertEquals(0, DurableRuns.of(node.config()).parkedRuns().count());
    }
}
