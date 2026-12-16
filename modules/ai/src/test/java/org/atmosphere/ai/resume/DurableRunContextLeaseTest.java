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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A durable scope renews the lease it holds, never one that became free: a
 * drive whose run another node took over and finished records nothing more.
 */
class DurableRunContextLeaseTest {

    private static final String RUN = "run-1";
    private static final Duration TTL = Duration.ofSeconds(30);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final InMemoryEffectJournal journal = new InMemoryEffectJournal(100, 100, clock);

    private DurableRunContext drive(String owner) {
        assertTrue(journal.claimLease(RUN, owner, TTL), owner + " claims the run as the spine does");
        return new DurableRunContext(RUN, journal, false, owner, "alice", null, null, TTL);
    }

    @Test
    void aScopeHoldingItsLeaseRenewsIt() {
        var a = drive("node-a");
        clock.advance(Duration.ofSeconds(20));
        assertTrue(a.renewLease(TTL));
        clock.advance(Duration.ofSeconds(20));
        assertFalse(journal.claimLease(RUN, "node-b", TTL), "the renewal holds the run past the first claim");
    }

    @Test
    void aRunTakenOverAndFinishedByAnotherNodeIsNotTakenBackNorResurrected() {
        var a = drive("node-a");
        clock.advance(TTL.plusSeconds(1)); // node-a's lease lapsed during a long call
        assertTrue(journal.claimLease(RUN, "node-b", TTL), "node-b resumes the run");
        journal.releaseLease(RUN, "node-b");
        journal.removeRun(RUN); // node-b finished it

        assertFalse(a.renewLease(TTL), "node-a lost the run, though its lease is free now");
        assertTrue(journal.fold(RUN).isEmpty(), "nothing recreates the finished run");
        assertTrue(journal.claimLease(RUN, "node-c", TTL), "and node-a holds no lease on it");
    }

    @Test
    void aScopeThatLostItsLeaseNeverRenewsItAgain() {
        var a = drive("node-a");
        clock.advance(TTL.plusSeconds(1));
        assertTrue(journal.claimLease(RUN, "node-b", TTL));
        assertFalse(a.renewLease(TTL));
        journal.releaseLease(RUN, "node-b");

        // Another drive on node-a, under the same owner, takes the run again.
        assertTrue(journal.claimLease(RUN, "node-a", TTL));
        assertFalse(a.renewLease(TTL), "the scope that lost the run stays out of it");
    }

    /** A clock the test moves by hand, so lease expiry is deterministic. */
    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant start) {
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
