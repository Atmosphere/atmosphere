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
package org.atmosphere.checkpoint;

import org.atmosphere.ai.resume.DurableRunConfig;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.EffectRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The lease of a durable run in the SQLite effect journal: a live drive's
 * renewal keeps the run from a resume on another node past the lease time,
 * and a drive that lost the run to another node neither finishes it nor
 * releases that node's lease.
 */
class SqliteDurableLeaseTest {

    private static final String RUN = "run-sqlite-lease";
    private static final String USER = "alice";
    private static final Duration TTL = Duration.ofSeconds(30);

    @TempDir
    Path tempDir;

    private final TestClock clock = new TestClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final List<BooleanSupplier> ticks = new CopyOnWriteArrayList<>();

    private DurableRunSpine spine(SqliteEffectJournal journal, String owner, boolean retainOnSuccess) {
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

    private SqliteEffectJournal open() {
        return new SqliteEffectJournal(tempDir.resolve("runs.db"), 100, 100, clock);
    }

    @Test
    void aLiveDriveRenewedPastItsLeaseTimeIsNotResumedByAnotherNode() {
        try (var journal = open()) {
            var nodeA = spine(journal, "node-a", true);
            drive(nodeA);
            clock.advance(TTL.dividedBy(2));
            assertTrue(ticks.get(0).getAsBoolean(), "the drive's renewal extends its lease");
            clock.advance(TTL.dividedBy(2).plusSeconds(1)); // past the lease the drive began with

            assertInstanceOf(DurableRunSpine.ResumeOutcome.None.class,
                    spine(journal, "node-b", true).beginResume(RUN, USER));
        }
    }

    @Test
    void aDriveThatLostItsLeaseLeavesTheRunToTheNodeThatTookItOver() {
        try (var journal = open()) {
            var nodeA = spine(journal, "node-a", false);
            var context = drive(nodeA);
            clock.advance(TTL.plusSeconds(1));
            assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                    spine(journal, "node-b", true).beginResume(RUN, USER));

            nodeA.completeDrive(context, true);

            assertFalse(journal.fold(RUN).isEmpty(), "the run node-b holds is not removed");
            assertFalse(journal.claimLease(RUN, "node-c", TTL), "and node-b keeps its lease");
        }
    }

    @Test
    void aDriveHoldingItsLeaseFinishesTheRun() {
        try (var journal = open()) {
            var nodeA = spine(journal, "node-a", false);
            var context = drive(nodeA);

            nodeA.completeDrive(context, true);

            assertTrue(journal.fold(RUN).isEmpty(), "a successful run's history is pruned");
            assertTrue(journal.claimLease(RUN, "node-c", TTL), "its lease is released");
        }
    }

    /** A clock the test moves by hand, so lease expiry is deterministic. */
    private static final class TestClock extends Clock {
        private volatile Instant now;

        private TestClock(Instant start) {
            this.now = start;
        }

        void advance(Duration d) {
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
