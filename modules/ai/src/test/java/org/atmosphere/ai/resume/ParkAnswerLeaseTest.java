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
package org.atmosphere.ai.resume;

import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An answer to the question of a run whose drive is still parking it never
 * leaves a lease behind, nor takes one from a drive: the lease is the
 * drive's, which the answer only renews. An answer arriving once the drive
 * let go of the lease, before the run reads as parked, is refused to be sent
 * again (nothing holds the lease afterwards); an answer whose drive gave up
 * waiting for it and went on live leaves that drive its lease.
 */
class ParkAnswerLeaseTest {

    private static final String PATH = "/ai/park";
    private static final String NODE = "node";
    private static final Duration TTL = Duration.ofMinutes(1);

    private EffectJournal journal;
    private DurableRuns runs;
    private DurableRunSpine spine;
    private final CountDownLatch commitEntered = new CountDownLatch(1);
    private volatile CountDownLatch holdCommit;

    @BeforeEach
    void setUp() {
        var memory = new InMemoryEffectJournal();
        journal = new ForwardingJournal(memory) {
            @Override
            public boolean supportsCommitIfPending() {
                return true;
            }

            @Override
            public boolean commitIfPending(String runId, String idempotencyKey, String resultPayload) {
                var hold = holdCommit;
                if (hold != null) {
                    commitEntered.countDown();
                    try {
                        hold.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return memory.commitIfPending(runId, idempotencyKey, resultPayload);
            }

            @Override
            public boolean renewLease(String runId, String owner, Duration ttl) {
                return memory.renewLease(runId, owner, ttl);
            }
        };
        spine = new DurableRunSpine(journal, new DurableRunConfig(true, TTL, true), NODE);
        runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        runs.install(spine);
    }

    @AfterEach
    void tearDown() {
        var hold = holdCommit;
        if (hold != null) {
            hold.countDown();
        }
        runs.uninstall(spine);
        DurableRunSpineHolder.reset();
    }

    /** A run of alice parked on a question; returns the question. */
    private HumanInputs.ParkedQuestion parked(String runId) {
        var prompt = EffectKeys.promptInput(runId);
        journal.appendPending(runId, EffectKind.PROMPT_INPUT, prompt, "prompt");
        journal.commit(runId, prompt, PromptSeeds.serialize(
                new EffectRecord.PromptSeed("order", "conn-1", "conv-1", "alice", PATH, null, null)));
        var step = EffectKeys.humanInput(runId, "confirm", "alice", 0);
        journal.appendPending(runId, EffectKind.HUMAN_INPUT, step, "question");
        var deadline = Instant.now().plus(Duration.ofHours(1));
        var park = EffectKeys.humanInputPark(step);
        journal.appendPending(runId, EffectKind.HUMAN_INPUT, park, "park");
        journal.commit(runId, park, new ParkRecord("hin_000000000000000000000001", deadline).encode());
        return new HumanInputs.ParkedQuestion("hin_000000000000000000000001", runId, step, deadline);
    }

    /** Whether nobody holds the lease of {@code runId}: another node can take it. */
    private boolean leaseFree(String runId) {
        var free = journal.claimLease(runId, "probe", TTL);
        if (free) {
            journal.releaseLease(runId, "probe");
        }
        return free;
    }

    @Test
    void anAnswerAfterTheParkingDriveLetGoOfTheLeaseIsRefusedAndLeavesNoLease() {
        var question = parked("r1");
        // Its drive is parking it and gave its lease back already: the run is
        // not parked yet, and nothing holds its lease.
        assertTrue(runs.parkedRuns().reserve("r1", PATH, null));

        var outcome = runs.parkWakes().settle(question, new HumanAnswer.Given<>("ship", "alice"));

        assertEquals(HumanInputs.AnswerOutcome.BUSY, outcome, "sent again once the run is parked");
        assertTrue(leaseFree("r1"), "the answer left no lease behind");
        assertTrue(journal.lookupCommitted("r1", question.stepKey()).isEmpty(), "nothing recorded");
        assertTrue(runs.parkedRuns().settleParking("r1"), "the answer let go of the park");
    }

    @Test
    void anAnswerWhileItsDriveHoldsTheLeaseIsRecordedAndTheLeaseStaysTheDrives() {
        var question = parked("r2");
        assertTrue(runs.parkedRuns().reserve("r2", PATH, null));
        assertTrue(journal.claimLease("r2", NODE, TTL), "the parking drive's lease");

        var outcome = runs.parkWakes().settle(question, new HumanAnswer.Given<>("ship", "alice"));

        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED, outcome);
        assertFalse(leaseFree("r2"), "the drive still holds its lease; it gives it back as it parks");
        assertTrue(runs.parkedRuns().parked("r2"), "the run wakes once its drive parked it");
    }

    @Test
    void anAnswerWhoseDriveGaveUpWaitingForItLeavesTheLiveDriveItsLease() throws Exception {
        var question = parked("r3");
        assertTrue(runs.parkedRuns().reserve("r3", PATH, null));
        assertTrue(journal.claimLease("r3", NODE, TTL), "the parking drive's lease");
        // Another writer recorded the question's ending first: this answer is not recorded.
        assertTrue(journal.commitIfPending("r3", question.stepKey(),
                HumanInputs.recordedAnswer(new HumanAnswer.Expired<>(question.deadline()))));
        holdCommit = new CountDownLatch(1);
        var outcome = new AtomicReference<HumanInputs.AnswerOutcome>();
        var answering = Thread.startVirtualThread(() -> outcome.set(
                runs.parkWakes().settle(question, new HumanAnswer.Given<>("ship", "alice"))));
        assertTrue(commitEntered.await(10, TimeUnit.SECONDS), "the answer is being recorded");
        assertFalse(runs.parkedRuns().settleParking("r3"), "this answer holds the park's recording");

        // The drive's undo waited too long for this answer: it gave the park up
        // and asks its question live, holding its lease.
        assertTrue(runs.parkedRuns().abandonParking("r3"));
        holdCommit.countDown();
        answering.join(Duration.ofSeconds(10));

        assertEquals(HumanInputs.AnswerOutcome.ALREADY_ANSWERED, outcome.get());
        assertFalse(leaseFree("r3"), "the live drive keeps its lease");
    }
}
