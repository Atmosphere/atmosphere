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
package org.atmosphere.checkpoint.postgres;

import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.checkpoint.CheckpointCipher;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What is particular to the {@link PostgresEffectJournal}: two nodes on one
 * database racing for a run's lease and for its steps, appending to one run at
 * once, and creating the schema at once; and the table prefix it accepts.
 */
class PostgresEffectJournalTest {

    private static DataSource dataSource;

    @BeforeAll
    static void database() {
        dataSource = PostgresTestDatabase.dataSource();
    }

    private static PostgresEffectJournal node(String prefix) {
        return new PostgresEffectJournal(dataSource, prefix, 100, 1_000, Clock.systemUTC(), CheckpointCipher.NONE);
    }

    /**
     * Each round, eight drives on two nodes go for the same run as a resume
     * would: claim its lease, then commit its step. Exactly one claims it, and
     * only that one commits; the others neither claim nor commit, and the
     * step holds the winner's result.
     */
    @Test
    void ofTwoNodesRacingToClaimAndCommitARunExactlyOneDoesBoth() throws Exception {
        var prefix = PostgresTestDatabase.freshPrefix();
        var journals = new PostgresEffectJournal[]{node(prefix), node(prefix)};
        int drives = 8;
        for (int round = 0; round < 25; round++) {
            var runId = "run-" + round;
            journals[0].appendPending(runId, EffectKind.HUMAN_INPUT, "step", "d");
            var start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(drives)) {
                var results = new ArrayList<Future<String>>();
                for (int d = 0; d < drives; d++) {
                    var journal = journals[d % 2];
                    var owner = "node-" + (d % 2) + "-drive-" + d;
                    Callable<String> task = () -> {
                        start.await();
                        if (!journal.claimLease(runId, owner, Duration.ofMinutes(5))) {
                            return null;
                        }
                        return journal.commitIfPending(runId, "step", owner) ? owner : "claimed-but-not-committed";
                    };
                    results.add(pool.submit(task));
                }
                start.countDown();
                var winners = new ArrayList<String>();
                for (var result : results) {
                    var outcome = result.get(30, TimeUnit.SECONDS);
                    if (outcome != null) {
                        winners.add(outcome);
                    }
                }
                assertEquals(1, winners.size(), "exactly one drive claims run " + runId + ": " + winners);
                var winner = winners.get(0);
                assertTrue(winner.startsWith("node-"), "the drive that claimed the run committed its step");
                assertEquals(winner, journals[1].lookupCommitted(runId, "step").orElseThrow().resultPayload());
                assertFalse(journals[1].claimLease(runId, "late", Duration.ofMinutes(5)), "the winner keeps the run");
                journals[1].releaseLease(runId, winner);
                assertTrue(journals[0].claimLease(runId, "next", Duration.ofMinutes(5)), "released, it is free");
            }
        }
    }

    @Test
    void ofTwoNodesAppendingToOneRunEachSeqIsHandedOutOnce() throws Exception {
        var prefix = PostgresTestDatabase.freshPrefix();
        var journals = new EffectJournal[]{node(prefix), node(prefix)};
        int writers = 8;
        int perWriter = 10;
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(writers)) {
            var results = new ArrayList<Future<List<Long>>>();
            for (int w = 0; w < writers; w++) {
                var journal = journals[w % 2];
                var writer = w;
                Callable<List<Long>> task = () -> {
                    start.await();
                    var seqs = new ArrayList<Long>();
                    for (int i = 0; i < perWriter; i++) {
                        journal.appendPending("shared", EffectKind.TOOL_CALL, "w" + writer + "-" + i, "d");
                        // Every writer also re-appends one key all of them share.
                        seqs.add(journal.appendPending("shared", EffectKind.TOOL_CALL, "common", "d"));
                    }
                    return seqs;
                };
                results.add(pool.submit(task));
            }
            start.countDown();
            var common = new HashSet<Long>();
            for (var result : results) {
                common.addAll(result.get(60, TimeUnit.SECONDS));
            }
            assertEquals(1, common.size(), "the shared key holds one seq whichever node appended it");
        }
        var folded = journals[0].fold("shared");
        assertEquals(writers * perWriter + 1, folded.size(), "one row per key, none lost");
        for (int i = 0; i < folded.size(); i++) {
            assertEquals(i, folded.get(i).seq(), "seq is gap-free and unique across nodes");
        }
    }

    @Test
    void ofTwoNodesAppendingPastTheCapNeitherExceedsIt() throws Exception {
        var prefix = PostgresTestDatabase.freshPrefix();
        var a = new PostgresEffectJournal(dataSource, prefix, 100, 5, Clock.systemUTC(), CheckpointCipher.NONE);
        var b = new PostgresEffectJournal(dataSource, prefix, 100, 5, Clock.systemUTC(), CheckpointCipher.NONE);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var results = new ArrayList<Future<Boolean>>();
            for (int w = 0; w < 8; w++) {
                var journal = w % 2 == 0 ? a : b;
                var key = "k" + w;
                Callable<Boolean> task = () -> {
                    start.await();
                    try {
                        journal.appendPending("capped", EffectKind.TOOL_CALL, key, "d");
                        return true;
                    } catch (java.util.concurrent.RejectedExecutionException e) {
                        return false;
                    }
                };
                results.add(pool.submit(task));
            }
            start.countDown();
            int appended = 0;
            for (var result : results) {
                if (result.get(30, TimeUnit.SECONDS)) {
                    appended++;
                }
            }
            assertEquals(5, appended, "the cap holds across nodes");
        }
        assertEquals(5, a.fold("capped").size());
    }

    @Test
    void nodesStartingAtOnceCreateTheSchemaOnce() throws Exception {
        var prefix = PostgresTestDatabase.freshPrefix();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var results = new ArrayList<Future<PostgresEffectJournal>>();
            for (int n = 0; n < 4; n++) {
                Callable<PostgresEffectJournal> task = () -> {
                    start.await();
                    return node(prefix);
                };
                results.add(pool.submit(task));
            }
            start.countDown();
            var journals = new ArrayList<PostgresEffectJournal>();
            for (var result : results) {
                journals.add(result.get(60, TimeUnit.SECONDS));
            }
            journals.get(0).appendPending("r", EffectKind.RUN_INPUT, "k", "d");
            journals.get(3).commit("r", "k", "v");
            assertEquals("v", journals.get(1).lookupCommitted("r", "k").orElseThrow().resultPayload());
        }
    }

    @Test
    void theTablePrefixIsASimpleBoundedIdentifier() {
        for (var bad : List.of("", "1abc", "a-b", "a;drop table x", "x".repeat(33))) {
            assertThrows(IllegalArgumentException.class, () -> new PostgresEffectJournal(dataSource, bad, 10, 10,
                    Clock.systemUTC(), CheckpointCipher.NONE), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> new PostgresEffectJournal(dataSource, null, 10, 10,
                Clock.systemUTC(), CheckpointCipher.NONE));
        var journal = new PostgresEffectJournal(dataSource, "EJ_" + PostgresTestDatabase.freshPrefix().substring(3),
                10, 10, Clock.systemUTC(), null);
        assertEquals(journal.tablePrefix().toLowerCase(java.util.Locale.ROOT), journal.tablePrefix(),
                "unquoted identifiers are folded to lower case");
        assertFalse(journal.encryptsAtRest(), "a null cipher means none");
    }

    @Test
    void aPrefixWhoseTablesWouldBeAnotherPrefixsIsRefused() {
        var base = PostgresTestDatabase.freshPrefix();
        // x_run_meta is x's run_meta table, x_meta x's meta table, and so on.
        for (var bad : List.of(base + "_run", base + "_meta", base + "_run_meta", base + "_run_lease",
                base + "_lease", base + "_node", "atmosphere_schema_version", "ATMOSPHERE_SCHEMA_VERSION",
                "user", "Order", "table")) {
            assertThrows(IllegalArgumentException.class, () -> new PostgresEffectJournal(dataSource, bad, 10, 10,
                    Clock.systemUTC(), CheckpointCipher.NONE), bad);
        }
        assertEquals(base + "_runs", node(base + "_runs").tablePrefix(), "a prefix that only starts like one is fine");
    }

    @Test
    void aNodeThatCannotTakeTheSchemaLockInTimeFailsToOpenInsteadOfWaitingForever() throws Exception {
        try (var holder = dataSource.getConnection(); var stmt = holder.createStatement()) {
            stmt.execute("SELECT pg_advisory_lock(" + 0x41746d6f4a726e6cL + ")");
            try {
                var started = System.nanoTime();
                var failure = assertThrows(IllegalStateException.class,
                        () -> new PostgresEffectJournal(dataSource, PostgresTestDatabase.freshPrefix(), 10, 10,
                                Clock.systemUTC(), CheckpointCipher.NONE, Duration.ofMillis(300)));
                var waited = Duration.ofNanos(System.nanoTime() - started);
                assertTrue(waited.compareTo(Duration.ofSeconds(10)) < 0, "bounded: " + waited);
                var cause = assertInstanceOf(java.sql.SQLException.class, failure.getCause());
                assertEquals("55P03", cause.getSQLState(), cause.toString());
            } finally {
                stmt.execute("SELECT pg_advisory_unlock(" + 0x41746d6f4a726e6cL + ")");
            }
        }
        // Once the lock is free, a node opens.
        node(PostgresTestDatabase.freshPrefix());
    }

    @Test
    void aSchemaFailureOtherThanACatalogRaceIsNotRetried() {
        var connections = new AtomicInteger();
        var refusing = Jdbc.dataSource(dataSource, connections, (sql, call) -> {
            if (sql.startsWith("CREATE TABLE IF NOT EXISTS")) {
                throw new java.sql.SQLException("permission denied for schema public", "42501");
            }
            return call.call();
        });
        var failure = assertThrows(IllegalStateException.class, () -> new PostgresEffectJournal(refusing,
                PostgresTestDatabase.freshPrefix(), 10, 10, Clock.systemUTC(), CheckpointCipher.NONE));
        assertEquals("42501", assertInstanceOf(java.sql.SQLException.class, failure.getCause()).getSQLState());
        assertEquals(1, connections.get(), "one schema pass: a refused creation is not a race to retry");
    }

    @Test
    void aSchemaFailureWithNoSqlStateIsReportedAsItself() {
        // A DataSource that cannot connect raises an SQLException with no SQLState.
        javax.sql.DataSource unreachable = (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {javax.sql.DataSource.class},
                (proxy, method, args) -> {
                    throw new java.sql.SQLException("database unreachable");
                });
        var failure = assertThrows(IllegalStateException.class, () -> new PostgresEffectJournal(unreachable,
                PostgresTestDatabase.freshPrefix(), 10, 10, Clock.systemUTC(), CheckpointCipher.NONE));
        assertEquals("database unreachable",
                assertInstanceOf(java.sql.SQLException.class, failure.getCause()).getMessage());
    }

    @Test
    void anErrorInAnOperationRollsItsTransactionBackInsteadOfCommittingItsPart() {
        var prefix = PostgresTestDatabase.freshPrefix();
        node(prefix);
        var failing = Jdbc.dataSource(dataSource, new AtomicInteger(), (sql, call) -> {
            if (sql.startsWith("INSERT INTO " + prefix + " (")) {
                throw new AssertionError("an Error in the middle of appending");
            }
            return call.call();
        });
        var journal = new PostgresEffectJournal(failing, prefix, 10, 10, Clock.systemUTC(), CheckpointCipher.NONE);
        assertThrows(AssertionError.class,
                () -> journal.appendPending("r1", EffectKind.TOOL_CALL, "k1", "digest"));
        assertEquals(0, node(prefix).runCount(), "the run row inserted before the Error is rolled back");
    }

    @Test
    void evictorsOnSeveralNodesNeverRemoveMoreRunsThanArePastTheBound() throws Exception {
        var prefix = PostgresTestDatabase.freshPrefix();
        var maxRuns = 5;
        var nodes = new ArrayList<PostgresEffectJournal>();
        for (var i = 0; i < 4; i++) {
            nodes.add(new PostgresEffectJournal(dataSource, prefix, maxRuns, 100, Clock.systemUTC(),
                    CheckpointCipher.NONE));
        }
        var runs = 60;
        for (var i = 0; i < runs; i++) {
            // Appended past the bound while none is terminal: nothing can be evicted yet.
            nodes.get(0).appendPending(String.format("run-%03d", i), EffectKind.TOOL_CALL, "k", "digest");
        }
        assertEquals(runs, nodes.get(0).runCount());
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(16)) {
            var done = new ArrayList<Future<?>>();
            for (var i = 0; i < runs; i++) {
                var runId = String.format("run-%03d", i);
                var journal = nodes.get(i % nodes.size());
                done.add(pool.submit(() -> {
                    start.await();
                    journal.markTerminal(runId, org.atmosphere.ai.resume.EffectStatus.COMMITTED);
                    return null;
                }));
            }
            start.countDown();
            for (var future : done) {
                future.get(60, TimeUnit.SECONDS);
            }
        }
        assertEquals(maxRuns, nodes.get(0).runCount(), "exactly the bound is retained, never fewer");
    }

    @Test
    void dockerPolicyIsHardFailureUnderCi() {
        // The policy itself, asserted rather than described: if this ever became
        // a silent skip in CI the lane would go green with nothing proven.
        assertFalse(PostgresTestDatabase.isCi() && !PostgresTestDatabase.dockerAvailable(),
                "under CI, Docker must be present: the database guard throws rather than skipping");
    }
}
