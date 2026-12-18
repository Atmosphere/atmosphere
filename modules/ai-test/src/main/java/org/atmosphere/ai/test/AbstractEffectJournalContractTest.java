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
package org.atmosphere.ai.test;

import org.atmosphere.ai.resume.DurableRunConfig;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The contract every crash-durable {@link EffectJournal} keeps, run against
 * each store by a subclass: two-phase append and commit, fold order by
 * {@code seq}, idempotent appends, a committed step never demoted or
 * overwritten, bounded per-run effects, terminal-only retention, the
 * single-writer lease and its renewal, the listing of pending and committed
 * steps, and what a durable run's spine relies on. Every race is run between
 * two journals over the same store, so a store shared by several processes or
 * nodes is held to it as well as one instance.
 *
 * <p>A subclass gives each test a store of its own: {@link #open} called again
 * in the same test opens another journal over that same store, as a second
 * node, or as the same node after a restart once the first is closed.</p>
 */
public abstract class AbstractEffectJournalContractTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private final List<EffectJournal> opened = new ArrayList<>();

    /**
     * Open a journal over this test's store.
     *
     * @param maxRuns          retention cap on runs
     * @param maxEffectsPerRun per-run effect cap
     * @param clock            the clock of leases and retention order
     */
    protected abstract EffectJournal createJournal(int maxRuns, int maxEffectsPerRun, Clock clock);

    /**
     * Whether the journal keeps the presence of the nodes that share it
     * ({@link EffectJournal#tracksNodes()}): {@code false} for a journal of
     * one node, which keeps the SPI's defaults.
     */
    protected boolean expectsNodePresence() {
        return false;
    }

    /** The {@link EffectJournal#name()} the store reports. */
    protected abstract String expectedName();

    /** How many runs the store retains. */
    protected abstract int runCount(EffectJournal journal);

    /** Opens a journal over this test's store, closed after the test. */
    protected final EffectJournal open(int maxRuns, int maxEffectsPerRun, Clock clock) {
        var journal = createJournal(maxRuns, maxEffectsPerRun, clock);
        opened.add(journal);
        return journal;
    }

    private EffectJournal open() {
        return open(100, 100, Clock.systemUTC());
    }

    private EffectJournal open(Clock clock) {
        return open(100, 100, clock);
    }

    /** Closes a journal that holds resources: before a reopen in a test, and after each test. */
    protected final void close(EffectJournal journal) throws Exception {
        opened.remove(journal);
        if (journal instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }

    @AfterEach
    protected void closeOpenedJournals() throws Exception {
        for (var journal : List.copyOf(opened)) {
            close(journal);
        }
    }

    private static List<String> keys(EffectJournal.PendingPage page) {
        return page.steps().stream().map(e -> e.runId() + "/" + e.idempotencyKey()).toList();
    }

    // --- records ------------------------------------------------------------------

    @Test
    protected void reportsRuntimeTruth() {
        var journal = open();
        assertTrue(journal.durable(), "a store that survives a restart reports durable()");
        assertEquals(expectedName(), journal.name());
        assertEquals(100, journal.maxEffectsPerRun());
        assertTrue(journal.supportsCommitIfPending());
        assertTrue(journal.renewsLeaseAtomically());
        assertTrue(journal.listsPendingSteps());
        assertTrue(journal.listsCommittedSteps());
        assertEquals(expectsNodePresence(), journal.tracksNodes());
    }

    @Test
    protected void committedEffectsSurviveAReopen() throws Exception {
        var journal = open();
        journal.appendPending("r1", EffectKind.RUN_INPUT, "seed", "d");
        journal.commit("r1", "seed", "seed-payload");
        journal.appendPending("r1", EffectKind.LLM_ROUND, "round0", "d");
        journal.commit("r1", "round0", "round-payload");
        // Deliberately not marked terminal: an in-flight run must survive a restart.
        close(journal);

        var reopened = open();
        var folded = reopened.fold("r1");
        assertEquals(2, folded.size(), "committed effects survive a reopen");
        assertEquals(0L, folded.get(0).seq());
        assertEquals(1L, folded.get(1).seq());
        assertEquals("seed-payload", reopened.lookupCommitted("r1", "seed").orElseThrow().resultPayload());
    }

    @Test
    protected void foldOrdersBySeqAndTwoPhaseGatesReplayHit() {
        var journal = open();
        journal.appendPending("r1", EffectKind.RUN_INPUT, "k0", "d");
        journal.appendPending("r1", EffectKind.LLM_ROUND, "k1", "d");
        assertTrue(journal.lookupCommitted("r1", "k1").isEmpty(), "a PENDING effect is not a replay hit");
        journal.commit("r1", "k1", "payload");

        var folded = journal.fold("r1");
        assertEquals(2, folded.size());
        assertEquals(0L, folded.get(0).seq());
        assertEquals(EffectKind.RUN_INPUT, folded.get(0).kind());
        assertEquals("d", folded.get(0).requestDigest());
        assertEquals(1L, folded.get(1).seq());
        var hit = journal.lookupCommitted("r1", "k1").orElseThrow();
        assertEquals(EffectStatus.COMMITTED, hit.status());
        assertEquals("payload", hit.resultPayload());
    }

    @Test
    protected void appendIsIdempotentReturningSameSeq() {
        var journal = open();
        long first = journal.appendPending("r1", EffectKind.TOOL_CALL, "k", "d");
        long again = journal.appendPending("r1", EffectKind.TOOL_CALL, "k", "d");
        assertEquals(first, again);
        assertEquals(1, journal.fold("r1").size(), "no duplicate row for the same key");
    }

    @Test
    protected void commitWithoutAppendThrows() {
        var journal = open();
        assertThrows(IllegalStateException.class, () -> journal.commit("r1", "missing", "x"));
    }

    @Test
    protected void markFailedIsNotAReplayHitAndStaysLenient() {
        var journal = open();
        journal.appendPending("r1", EffectKind.TOOL_CALL, "k1", "d");
        journal.markFailed("r1", "k1", "boom");
        assertTrue(journal.lookupCommitted("r1", "k1").isEmpty(), "a FAILED effect is not a replay hit");
        var failed = journal.fold("r1").get(0);
        assertEquals(EffectStatus.FAILED, failed.status());
        assertEquals("boom", failed.resultPayload(), "the reason is kept for audit");
        // Lenient: marking an unknown run or key failed must not mask the original error.
        journal.markFailed("ghost", "k", "ignored");
        journal.markFailed("r1", "unknown-key", "ignored");
    }

    @Test
    protected void markFailedRefusesToDemoteACommittedEffect() {
        var journal = open();
        journal.appendPending("r1", EffectKind.APPROVAL, "k1", "d1");
        journal.commit("r1", "k1", "{\"outcome\":\"APPROVED\"}");

        journal.markFailed("r1", "k1", "late expiry");

        assertEquals("{\"outcome\":\"APPROVED\"}",
                journal.lookupCommitted("r1", "k1").orElseThrow().resultPayload(),
                "the committed decision must survive a late markFailed");
    }

    @Test
    protected void maxEffectsPerRunOverflowFailsRatherThanDrops() {
        var journal = open(100, 3, Clock.systemUTC());
        journal.appendPending("r1", EffectKind.TOOL_CALL, "k0", "d");
        journal.appendPending("r1", EffectKind.TOOL_CALL, "k1", "d");
        journal.appendPending("r1", EffectKind.TOOL_CALL, "k2", "d");
        assertThrows(RejectedExecutionException.class,
                () -> journal.appendPending("r1", EffectKind.TOOL_CALL, "k3", "d"));
        assertEquals(3, journal.fold("r1").size(), "recorded effects are retained, not dropped to make room");
        assertEquals(2L, journal.appendPending("r1", EffectKind.TOOL_CALL, "k2", "d"),
                "a recorded key still re-appends at the cap");
    }

    @Test
    protected void retentionEvictsOldestTerminalButNeverNonTerminal() {
        var clock = new TestClock(START);
        var journal = open(2, 100, clock);
        journal.appendPending("a", EffectKind.RUN_INPUT, "ka", "d");
        clock.advance(Duration.ofSeconds(1));
        journal.appendPending("b", EffectKind.RUN_INPUT, "kb", "d");
        clock.advance(Duration.ofSeconds(1));
        journal.markTerminal("a", EffectStatus.COMMITTED);
        clock.advance(Duration.ofSeconds(1));
        journal.appendPending("c", EffectKind.RUN_INPUT, "kc", "d");

        assertEquals(2, runCount(journal), "run count bounded at the cap");
        assertTrue(journal.fold("a").isEmpty(), "the oldest terminal run was evicted");
        assertFalse(journal.fold("b").isEmpty(), "non-terminal run 'b' survives over the cap");
        assertFalse(journal.fold("c").isEmpty(), "non-terminal run 'c' survives over the cap");
        assertThrows(IllegalArgumentException.class, () -> journal.markTerminal("b", EffectStatus.PENDING));
    }

    @Test
    protected void removeRunDropsItsEffectsAndLease() {
        var journal = open();
        journal.appendPending("r1", EffectKind.RUN_INPUT, "k", "d");
        assertTrue(journal.claimLease("r1", "ownerA", Duration.ofMinutes(1)));
        journal.removeRun("r1");
        assertTrue(journal.fold("r1").isEmpty());
        assertTrue(journal.claimLease("r1", "ownerB", Duration.ofMinutes(1)), "its lease went with it");
        assertEquals(0L, journal.appendPending("r1", EffectKind.RUN_INPUT, "k", "d"), "a new run starts at 0");
    }

    // --- commitIfPending ------------------------------------------------------------

    @Test
    protected void aCommittedStepIsNotOverwrittenAndPendingOrFailedOnesAreCommitted() {
        var journal = open();
        journal.appendPending("r1", EffectKind.HUMAN_INPUT, "committed", "d");
        journal.commit("r1", "committed", "first");
        journal.appendPending("r1", EffectKind.HUMAN_INPUT, "pending", "d");
        journal.appendPending("r1", EffectKind.HUMAN_INPUT, "failed", "d");
        journal.markFailed("r1", "failed", "withdrawn");

        assertFalse(journal.commitIfPending("r1", "committed", "second"));
        assertEquals("first", journal.lookupCommitted("r1", "committed").orElseThrow().resultPayload());

        assertTrue(journal.commitIfPending("r1", "pending", "p"));
        assertEquals("p", journal.lookupCommitted("r1", "pending").orElseThrow().resultPayload());
        assertFalse(journal.commitIfPending("r1", "pending", "p2"), "a second commit is refused");

        assertTrue(journal.commitIfPending("r1", "failed", "f"));
        var failed = journal.lookupCommitted("r1", "failed").orElseThrow();
        assertEquals(EffectStatus.COMMITTED, failed.status());
        assertEquals("f", failed.resultPayload());
    }

    @Test
    protected void anUnknownRunOrKeyIsRefusedWithoutAnEffect() {
        var journal = open();
        assertFalse(journal.commitIfPending("nope", "k", "x"));
        journal.appendPending("r1", EffectKind.HUMAN_INPUT, "k", "d");
        assertFalse(journal.commitIfPending("r1", "other", "x"));
        assertEquals(1, journal.fold("r1").size());
        assertTrue(journal.lookupCommitted("r1", "other").isEmpty());
    }

    @Test
    protected void twoNodesNeverOverwriteEachOthersCommit() {
        var a = open();
        var b = open();
        a.appendPending("r1", EffectKind.HUMAN_INPUT, "k", "d");

        assertTrue(a.commitIfPending("r1", "k", "from-a"));
        assertFalse(b.commitIfPending("r1", "k", "from-b"), "the guard is in the store, not in one instance");
        assertEquals("from-a", b.lookupCommitted("r1", "k").orElseThrow().resultPayload());
    }

    @Test
    protected void ofRacingWritersOnTwoNodesExactlyOneCommits() throws Exception {
        var a = open();
        var b = open();
        var journals = new EffectJournal[]{a, b};
        int writers = 8;
        for (int round = 0; round < 20; round++) {
            var key = "k" + round;
            a.appendPending("race", EffectKind.HUMAN_INPUT, key, "d");
            var start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(writers)) {
                var results = new ArrayList<Future<Boolean>>();
                for (int w = 0; w < writers; w++) {
                    var journal = journals[w % 2];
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
                    if (results.get(w).get(30, TimeUnit.SECONDS)) {
                        wins++;
                        winner = "writer-" + w;
                    }
                }
                assertEquals(1, wins, "exactly one writer commits in round " + round);
                assertEquals(winner, b.lookupCommitted("race", key).orElseThrow().resultPayload());
            }
        }
    }

    // --- lease ------------------------------------------------------------------

    @Test
    protected void leaseIsSingleWriterAndExpires() {
        var clock = new TestClock(START);
        var journal = open(clock);
        assertTrue(journal.claimLease("r1", "ownerA", Duration.ofMinutes(1)));
        assertFalse(journal.claimLease("r1", "ownerB", Duration.ofMinutes(1)),
                "a second owner cannot claim a live lease");
        assertTrue(journal.claimLease("r1", "ownerA", Duration.ofMinutes(1)), "the holder may renew its own lease");

        journal.releaseLease("r1", "ownerB"); // wrong owner: no-op
        assertFalse(journal.claimLease("r1", "ownerB", Duration.ofMinutes(1)),
                "release by a non-owner must not free the lease");

        clock.advance(Duration.ofMinutes(2)); // ownerA's lease expires
        assertTrue(journal.claimLease("r1", "ownerB", Duration.ofMinutes(1)),
                "an expired lease is reclaimable by a new owner");
        journal.releaseLease("r1", "ownerB");
        assertTrue(journal.claimLease("r1", "ownerC", Duration.ofMinutes(1)), "a released lease is free");
    }

    // --- node presence ---------------------------------------------------------

    @Test
    protected void aNodeIsAliveFromItsAnnouncementUntilItExpiresOrIsWithdrawn() {
        var clock = new TestClock(START);
        var nodeA = open(clock);
        var nodeB = open(clock);
        nodeA.announceNode("ownerA", Duration.ofMinutes(1));
        if (!expectsNodePresence()) {
            // One node's journal: no other node to tell apart, every owner reads as gone.
            assertFalse(nodeA.isNodeAlive("ownerA"));
            assertFalse(nodeB.isNodeAlive("ownerA"));
            nodeA.withdrawNode("ownerA");
            assertFalse(nodeA.isNodeAlive("ownerA"));
            return;
        }
        assertTrue(nodeB.isNodeAlive("ownerA"), "another node sees the announced node alive");
        assertFalse(nodeB.isNodeAlive("ownerB"), "a node that never announced itself is not alive");

        clock.advance(Duration.ofSeconds(50));
        nodeA.announceNode("ownerA", Duration.ofMinutes(1));
        clock.advance(Duration.ofSeconds(50));
        assertTrue(nodeB.isNodeAlive("ownerA"), "a renewal extends the presence from the time it was made");

        clock.advance(Duration.ofSeconds(11));
        assertFalse(nodeB.isNodeAlive("ownerA"), "a presence not renewed for its time to live expires");

        nodeA.announceNode("ownerA", Duration.ofMinutes(1));
        assertTrue(nodeB.isNodeAlive("ownerA"), "an expired node that announces itself again is alive");
        nodeB.withdrawNode("ownerB"); // another owner's: no-op
        assertTrue(nodeB.isNodeAlive("ownerA"));
        nodeA.withdrawNode("ownerA");
        assertFalse(nodeB.isNodeAlive("ownerA"), "a withdrawn node is gone at once");
    }

    @Test
    protected void renewExtendsOnlyTheOwnersOwnLease() {
        var clock = new TestClock(START);
        var journal = open(clock);
        assertFalse(journal.renewLease("r1", "ownerA", Duration.ofMinutes(1)), "a renew never takes a free lease");
        assertTrue(journal.claimLease("r1", "ownerA", Duration.ofMinutes(1)));

        clock.advance(Duration.ofSeconds(50));
        assertTrue(journal.renewLease("r1", "ownerA", Duration.ofMinutes(1)));
        clock.advance(Duration.ofSeconds(50));
        assertFalse(journal.claimLease("r1", "ownerB", Duration.ofMinutes(1)), "the renewal extended it");

        clock.advance(Duration.ofMinutes(2));
        assertTrue(journal.renewLease("r1", "ownerA", Duration.ofMinutes(1)),
                "an expired lease no one claimed since is still the owner's");

        clock.advance(Duration.ofMinutes(2));
        assertTrue(journal.claimLease("r1", "ownerB", Duration.ofMinutes(1)), "ownerB takes the run over");
        assertFalse(journal.renewLease("r1", "ownerA", Duration.ofMinutes(1)));
        journal.releaseLease("r1", "ownerB");
        assertFalse(journal.renewLease("r1", "ownerA", Duration.ofMinutes(1)),
                "a lease taken over and released is not ownerA's again");
    }

    @Test
    protected void ofNodesRacingForAFreeOrExpiredLeaseExactlyOneWins() throws Exception {
        var clock = new TestClock(START);
        var a = open(clock);
        var b = open(clock);
        var journals = new EffectJournal[]{a, b};
        int claimers = 8;
        for (int round = 0; round < 20; round++) {
            var runId = "lease-" + round;
            if (round % 2 == 1) {
                // An expired lease of a node that died: up for grabs again.
                assertTrue(a.claimLease(runId, "dead-node", Duration.ofSeconds(1)));
                clock.advance(Duration.ofSeconds(2));
            }
            var start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(claimers)) {
                var results = new ArrayList<Future<Boolean>>();
                for (int c = 0; c < claimers; c++) {
                    var journal = journals[c % 2];
                    var owner = "node-" + c;
                    Callable<Boolean> task = () -> {
                        start.await();
                        return journal.claimLease(runId, owner, Duration.ofMinutes(5));
                    };
                    results.add(pool.submit(task));
                }
                start.countDown();
                int wins = 0;
                String winner = null;
                for (int c = 0; c < claimers; c++) {
                    if (results.get(c).get(30, TimeUnit.SECONDS)) {
                        wins++;
                        winner = "node-" + c;
                    }
                }
                assertEquals(1, wins, "exactly one node takes the lease in round " + round);
                assertTrue(b.renewLease(runId, winner, Duration.ofMinutes(5)), "the winner holds it");
                assertFalse(a.claimLease(runId, "late-node", Duration.ofMinutes(5)), "and no one else");
            }
        }
    }

    // --- pending and committed steps ----------------------------------------------------

    @Test
    protected void listsOnlyPendingStepsOfTheKindInRunsNotTerminalAcrossAReopen() throws Exception {
        var journal = open();
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q1", "d");
        journal.appendPending("b", EffectKind.TOOL_CALL, "t1", "d");
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q2", "d");
        journal.commit("b", "q2", "answer");
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q3", "d");
        journal.markFailed("b", "q3", "withdrawn");
        journal.appendPending("a", EffectKind.HUMAN_INPUT, "q1", "d");
        journal.appendPending("done", EffectKind.HUMAN_INPUT, "q1", "d");
        journal.markTerminal("done", EffectStatus.COMMITTED);
        close(journal);

        var reopened = open();
        var page = reopened.pendingSteps(EffectKind.HUMAN_INPUT, 10);
        assertEquals(List.of("a/q1", "b/q1"), keys(page));
        assertFalse(page.hasNext());
        page.steps().forEach(e -> assertEquals(EffectStatus.PENDING, e.status()));
        assertEquals(List.of("b/t1"), keys(reopened.pendingSteps(EffectKind.TOOL_CALL, 10)));
    }

    @Test
    protected void pagingVisitsEveryStepOnceAcrossAndWithinRuns() {
        var journal = open();
        var expected = new ArrayList<String>();
        for (var run : List.of("r1", "r2", "r3")) {
            for (int i = 0; i < 3; i++) {
                journal.appendPending(run, EffectKind.HUMAN_INPUT, "q" + i, "d");
                expected.add(run + "/q" + i);
            }
        }
        var seen = new ArrayList<String>();
        var page = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2);
        assertEquals(List.of("r1/q0", "r1/q1"), keys(page), "the first boundary falls inside a run");
        seen.addAll(keys(page));
        int pages = 1;
        while (page.hasNext()) {
            page = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2, page.next());
            seen.addAll(keys(page));
            pages++;
            if (pages == 2) {
                assertEquals(List.of("r1/q2", "r2/q0"), keys(page), "a page spans the end of a run");
            }
        }
        assertEquals(expected, seen);
        assertEquals(5, pages);
    }

    @Test
    protected void aStepCommittedWhilePagingIsNotListedAgain() {
        var journal = open();
        for (int i = 0; i < 4; i++) {
            journal.appendPending("r", EffectKind.HUMAN_INPUT, "q" + i, "d");
        }
        var first = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2);
        journal.commit("r", "q2", "answer");
        var second = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2, first.next());
        assertEquals(List.of("r/q3"), keys(second));
    }

    @Test
    protected void thePageSizeIsBounded() {
        var journal = open();
        assertThrows(IllegalArgumentException.class, () -> journal.pendingSteps(EffectKind.HUMAN_INPUT, 0));
        assertThrows(IllegalArgumentException.class,
                () -> journal.pendingSteps(EffectKind.HUMAN_INPUT, EffectJournal.MAX_PENDING_PAGE + 1));
        for (int i = 0; i < EffectJournal.MAX_PENDING_PAGE + 10; i++) {
            journal.appendPending("r" + i, EffectKind.HUMAN_INPUT, "q", "d");
        }
        var page = journal.pendingSteps(EffectKind.HUMAN_INPUT, EffectJournal.MAX_PENDING_PAGE);
        assertEquals(EffectJournal.MAX_PENDING_PAGE, page.steps().size());
        assertEquals(10, journal.pendingSteps(EffectKind.HUMAN_INPUT, 500, page.next()).steps().size());
    }

    @Test
    protected void committedStepsListsOnlyCommittedStepsOfTheKindInRunsNotTerminalAcrossAReopen() throws Exception {
        var journal = open();
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q1", "d");
        journal.appendPending("b", EffectKind.TOOL_CALL, "t1", "d");
        journal.commit("b", "t1", "r");
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q2", "d");
        journal.commit("b", "q2", "answer");
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q3", "d");
        journal.markFailed("b", "q3", "withdrawn");
        journal.appendPending("a", EffectKind.HUMAN_INPUT, "q1", "d");
        journal.commit("a", "q1", "answer");
        journal.appendPending("done", EffectKind.HUMAN_INPUT, "q1", "d");
        journal.commit("done", "q1", "x");
        journal.markTerminal("done", EffectStatus.FAILED);
        close(journal);

        var reopened = open();
        var page = reopened.committedSteps(EffectKind.HUMAN_INPUT, 10, null);
        assertEquals(List.of("a/q1", "b/q2"), keys(page));
        assertFalse(page.hasNext());
        page.steps().forEach(e -> assertEquals(EffectStatus.COMMITTED, e.status()));
        assertEquals("answer", page.steps().get(0).resultPayload(), "the payload is read back");
        assertEquals(List.of("b/t1"), keys(reopened.committedSteps(EffectKind.TOOL_CALL, 10, null)));
        assertThrows(IllegalArgumentException.class,
                () -> reopened.committedSteps(EffectKind.HUMAN_INPUT, EffectJournal.MAX_PENDING_PAGE + 1, null));
    }

    @Test
    protected void committedStepsPageEveryStepOnce() {
        var journal = open();
        var expected = new ArrayList<String>();
        for (var run : List.of("r1", "r2", "r3")) {
            for (int i = 0; i < 3; i++) {
                journal.appendPending(run, EffectKind.HUMAN_INPUT, "q" + i, "d");
                journal.commit(run, "q" + i, "a");
                expected.add(run + "/q" + i);
            }
        }
        var seen = new ArrayList<String>();
        var page = journal.committedSteps(EffectKind.HUMAN_INPUT, 2, null);
        seen.addAll(keys(page));
        while (page.hasNext()) {
            page = journal.committedSteps(EffectKind.HUMAN_INPUT, 2, page.next());
            seen.addAll(keys(page));
        }
        assertEquals(expected, seen);
    }

    // --- the durable run's lease, through its spine ----------------------------------------

    private static final String RUN = "run-lease";
    private static final String USER = "alice";
    private static final Duration TTL = Duration.ofSeconds(30);

    private static DurableRunSpine spine(EffectJournal journal, String owner, boolean retainOnSuccess,
                                         List<BooleanSupplier> ticks) {
        return new DurableRunSpine(journal, new DurableRunConfig(true, TTL, retainOnSuccess), owner, null,
                (tick, period) -> {
                    ticks.add(tick);
                    return () -> { };
                });
    }

    private static DurableRunContext drive(DurableRunSpine spine) {
        var context = spine.beginDrive(RUN, USER, "/chat").orElseThrow();
        assertTrue(spine.recordPromptInput(context,
                new EffectRecord.PromptSeed("hi", "m", "c", USER, "/chat", null, null)));
        return context;
    }

    @Test
    protected void aLiveDriveRenewedPastItsLeaseTimeIsNotResumedByAnotherNode() {
        var clock = new TestClock(START);
        var ticks = new CopyOnWriteArrayList<BooleanSupplier>();
        var nodeA = spine(open(clock), "node-a", true, ticks);
        drive(nodeA);
        clock.advance(TTL.dividedBy(2));
        assertTrue(ticks.get(0).getAsBoolean(), "the drive's renewal extends its lease");
        clock.advance(TTL.dividedBy(2).plusSeconds(1)); // past the lease the drive began with

        assertInstanceOf(DurableRunSpine.ResumeOutcome.None.class,
                spine(open(clock), "node-b", true, ticks).beginResume(RUN, USER));
    }

    @Test
    protected void aDriveThatLostItsLeaseLeavesTheRunToTheNodeThatTookItOver() {
        var clock = new TestClock(START);
        var ticks = new CopyOnWriteArrayList<BooleanSupplier>();
        var journalA = open(clock);
        var journalB = open(clock);
        var nodeA = spine(journalA, "node-a", false, ticks);
        var context = drive(nodeA);
        clock.advance(TTL.plusSeconds(1));
        assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                spine(journalB, "node-b", true, ticks).beginResume(RUN, USER));

        nodeA.completeDrive(context, true);

        assertFalse(journalB.fold(RUN).isEmpty(), "the run node-b holds is not removed");
        assertFalse(journalB.claimLease(RUN, "node-c", TTL), "and node-b keeps its lease");
    }

    @Test
    protected void aDriveHoldingItsLeaseFinishesTheRun() {
        var clock = new TestClock(START);
        var journal = open(clock);
        var nodeA = spine(journal, "node-a", false, new CopyOnWriteArrayList<>());
        var context = drive(nodeA);

        nodeA.completeDrive(context, true);

        assertTrue(journal.fold(RUN).isEmpty(), "a successful run's history is pruned");
        assertTrue(journal.claimLease(RUN, "node-c", TTL), "its lease is released");
    }

    /** A clock the test moves by hand, so lease expiry and retention order are deterministic. */
    protected static final class TestClock extends Clock {
        private volatile Instant now;

        public TestClock(Instant start) {
            this.now = start;
        }

        public void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
