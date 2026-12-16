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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EffectJournal#commitIfPending} on the {@link InMemoryEffectJournal}:
 * a committed step is never overwritten, a pending or failed one is committed,
 * an unknown run or key is refused, and of racing writers exactly one commits.
 * A journal that does not implement it refuses to emulate it.
 */
class CommitIfPendingTest {

    private final InMemoryEffectJournal journal = new InMemoryEffectJournal();

    @Test
    void theInMemoryJournalCommitsConditionally() {
        assertTrue(journal.supportsCommitIfPending());
    }

    @Test
    void aCommittedStepIsNotOverwritten() {
        journal.appendPending("r1", EffectKind.HUMAN_INPUT, "k", "d");
        journal.commit("r1", "k", "first");

        assertFalse(journal.commitIfPending("r1", "k", "second"));
        assertEquals("first", journal.lookupCommitted("r1", "k").orElseThrow().resultPayload());
    }

    @Test
    void aPendingStepIsCommitted() {
        journal.appendPending("r1", EffectKind.HUMAN_INPUT, "k", "d");

        assertTrue(journal.commitIfPending("r1", "k", "answer"));
        var record = journal.lookupCommitted("r1", "k").orElseThrow();
        assertEquals(EffectStatus.COMMITTED, record.status());
        assertEquals("answer", record.resultPayload());
        assertEquals("d", record.requestDigest(), "the digest is kept");
        assertFalse(journal.commitIfPending("r1", "k", "again"), "a second commit is refused");
    }

    @Test
    void aFailedStepIsCommitted() {
        journal.appendPending("r1", EffectKind.HUMAN_INPUT, "k", "d");
        journal.markFailed("r1", "k", "withdrawn: disconnected");

        assertTrue(journal.commitIfPending("r1", "k", "answer"));
        assertEquals("answer", journal.lookupCommitted("r1", "k").orElseThrow().resultPayload());
    }

    @Test
    void anUnknownRunOrKeyIsRefusedWithoutAnEffect() {
        assertFalse(journal.commitIfPending("nope", "k", "x"));
        journal.appendPending("r1", EffectKind.HUMAN_INPUT, "k", "d");
        assertFalse(journal.commitIfPending("r1", "other", "x"));
        assertEquals(1, journal.fold("r1").size(), "nothing was appended");
        assertTrue(journal.lookupCommitted("r1", "other").isEmpty());
    }

    @Test
    void ofRacingWritersExactlyOneCommits() throws Exception {
        int writers = 16;
        for (int round = 0; round < 50; round++) {
            var key = "k" + round;
            journal.appendPending("race", EffectKind.HUMAN_INPUT, key, "d");
            var start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(writers)) {
                var results = new ArrayList<Future<Boolean>>();
                for (int w = 0; w < writers; w++) {
                    var payload = "writer-" + w;
                    Callable<Boolean> task = () -> {
                        start.await();
                        return journal.commitIfPending("race", key, payload);
                    };
                    results.add(pool.submit(task));
                }
                start.countDown();
                int wins = 0;
                String winner = null;
                for (int w = 0; w < writers; w++) {
                    if (results.get(w).get(10, TimeUnit.SECONDS)) {
                        wins++;
                        winner = "writer-" + w;
                    }
                }
                assertEquals(1, wins, "exactly one writer commits in round " + round);
                assertEquals(winner, journal.lookupCommitted("race", key).orElseThrow().resultPayload(),
                        "the record is the winner's");
            }
        }
    }

    @Test
    void aJournalThatDoesNotImplementItRefusesRatherThanEmulate() {
        var plain = new ForwardingJournal(journal);
        journal.appendPending("r1", EffectKind.HUMAN_INPUT, "k", "d");

        assertFalse(plain.supportsCommitIfPending());
        assertThrows(UnsupportedOperationException.class, () -> plain.commitIfPending("r1", "k", "x"));
        assertTrue(journal.lookupCommitted("r1", "k").isEmpty(), "nothing was committed");
        assertFalse(EffectJournal.NOOP.supportsCommitIfPending());
    }
}
