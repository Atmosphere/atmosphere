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

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.StreamingSession;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A live drive keeps its run's lease for as long as it lives, even blocked in
 * one step past the lease time, and stops renewing it when it ends; a drive
 * that lost the lease to another owner does not finish nor release the run
 * that owner holds.
 */
class DurableRunLeaseRenewalTest {

    private static final String RUN = "run-lease";
    private static final String USER = "alice";
    private static final Duration TTL = Duration.ofSeconds(30);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final CountingJournal journal = new CountingJournal(new InMemoryEffectJournal(100, 100, clock));
    private final ManualTicker tickerA = new ManualTicker();
    private final DurableRunSpine nodeA = spine("node-a", tickerA, true);
    private final DurableRunSpine nodeB = spine("node-b", new ManualTicker(), true);

    private DurableRunSpine spine(String owner, DurableRunSpine.LeaseTicker ticker, boolean retainOnSuccess) {
        return new DurableRunSpine(journal, new DurableRunConfig(true, TTL, retainOnSuccess), owner, null, ticker);
    }

    private DurableRunContext drive(DurableRunSpine spine) {
        var context = spine.beginDrive(RUN, USER, "/chat").orElseThrow();
        assertTrue(spine.recordPromptInput(context,
                new EffectRecord.PromptSeed("hi", "m", "c", USER, "/chat", null, null)));
        return context;
    }

    @Test
    void aDriveBlockedPastItsLeaseTimeIsNotResumedByAnotherNode() {
        var context = drive(nodeA);
        assertEquals(1, tickerA.ticks.size(), "the drive renews its lease while it lives");
        assertEquals(TTL.dividedBy(3), tickerA.periods.get(0), "every third of the lease time");

        // One step blocks (a long tool call): no step renews the lease, the drive's ticker does.
        clock.advance(TTL.dividedBy(3));
        assertTrue(tickerA.ticks.get(0).getAsBoolean());
        clock.advance(TTL.dividedBy(3));
        assertTrue(tickerA.ticks.get(0).getAsBoolean());
        clock.advance(TTL.dividedBy(2)); // past the lease the drive began with

        assertInstanceOf(DurableRunSpine.ResumeOutcome.None.class, nodeB.beginResume(RUN, USER),
                "the run is still leased by its live driver");

        nodeA.completeDrive(context, false);
        assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class, nodeB.beginResume(RUN, USER),
                "once the drive ended its run is resumable");
    }

    @Test
    void completingADriveStopsItsRenewal() {
        var context = drive(nodeA);
        nodeA.completeDrive(context, false);

        assertEquals(1, tickerA.stops.get(), "the drive's ticker is stopped");
        assertFalse(context.renewingLease());
        var renewals = journal.renewals.get();
        assertFalse(tickerA.ticks.get(0).getAsBoolean(), "a tick racing the end stops at once");
        assertEquals(renewals, journal.renewals.get(), "and renews nothing");
    }

    @Test
    void releasingAResumedDriveStopsItsRenewal() {
        drive(nodeA);
        clock.advance(TTL.plusSeconds(1)); // node-a died
        var tickerB = new ManualTicker();
        var spineB = spine("node-b", tickerB, true);
        var resumed = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                spineB.beginResume(RUN, USER)).context();
        assertEquals(1, tickerB.ticks.size(), "a resumed drive renews its lease too");

        spineB.releaseDrive(resumed);

        assertEquals(1, tickerB.stops.get(), "giving the lease back stops the renewal");
        var renewals = journal.renewals.get();
        assertFalse(tickerB.ticks.get(0).getAsBoolean());
        assertEquals(renewals, journal.renewals.get(), "and nothing renews the released lease");
    }

    @Test
    void aResumeLeftToTheDriveRunningHereStopsItsOwnRenewal() {
        var tickerResume = new ManualTicker();
        var sameNode = spine("node-a", tickerResume, true);
        drive(nodeA);

        var status = new DurableRunResumer(sameNode).resume(RUN, USER, List.of(), null, null,
                new RunSession(), (seed, session, resource) -> PromptRedriver.Outcome.RUNNING, null);

        assertEquals(DurableRunResumer.Status.NOT_FOUND, status);
        assertEquals(1, tickerResume.ticks.size());
        assertEquals(1, tickerResume.stops.get(), "the resume's renewal stops; the live drive's goes on");
        assertEquals(0, tickerA.stops.get());
        var renewals = journal.renewals.get();
        assertFalse(tickerResume.ticks.get(0).getAsBoolean());
        assertEquals(renewals, journal.renewals.get());
    }

    @Test
    void anAdminResumeWhoseEndpointCannotBeResolvedGivesTheLeaseBack() {
        drive(nodeA);
        clock.advance(TTL.plusSeconds(1)); // node-a died
        var tickerB = new ManualTicker();
        var spineB = spine("node-b", tickerB, true);
        var resumer = new DurableRunResumer(spineB, path -> {
            throw new IllegalStateException("endpoint registry unavailable");
        });

        assertThrows(IllegalStateException.class, () -> resumer.resumeAsAdmin(RUN, new RunSession()));

        assertEquals(1, tickerB.ticks.size());
        assertEquals(1, tickerB.stops.get(), "the resume's renewal stops");
        assertEquals(0, journal.terminals.get(), "the run is not finished");
        assertTrue(journal.claimLease(RUN, "node-c", TTL), "and its lease is free again");
    }

    @Test
    void anAdminResumeWhoseToolsCannotBeListedGivesTheLeaseBack() {
        drive(nodeA);
        clock.advance(TTL.plusSeconds(1));
        var tickerB = new ManualTicker();
        var spineB = spine("node-b", tickerB, true);
        var resumer = new DurableRunResumer(spineB, path -> Optional.of(
                new ResumableEndpointRegistry.EndpointContext(null, () -> {
                    throw new IllegalStateException("tool provider failed");
                })));

        assertThrows(IllegalStateException.class, () -> resumer.resumeAsAdmin(RUN, new RunSession()));

        assertEquals(1, tickerB.stops.get());
        assertTrue(journal.claimLease(RUN, "node-c", TTL));
    }

    @Test
    void closingTheSpineStopsTheRenewalOfABlockedDrive() {
        drive(nodeA);
        assertEquals(1, nodeA.renewingDrives());

        nodeA.close(); // the application shuts down while the drive is blocked

        assertEquals(1, tickerA.stops.get(), "the drive's ticker is stopped");
        assertEquals(0, nodeA.renewingDrives());
        var renewals = journal.renewals.get();
        assertFalse(tickerA.ticks.get(0).getAsBoolean(), "a tick racing the close renews nothing");
        assertEquals(renewals, journal.renewals.get());
        clock.advance(TTL.plusSeconds(1));
        assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class, nodeB.beginResume(RUN, USER),
                "the lease lapses, so another node can resume the run");
    }

    @Test
    void aDriveThatEndsAfterTheSpineClosedIsStillFinished() {
        var context = drive(nodeA);
        nodeA.close();

        nodeA.completeDrive(context, false);

        assertEquals(1, journal.terminals.get(), "the run is marked terminal");
        assertTrue(journal.claimLease(RUN, "node-c", TTL), "and its lease released");
    }

    @Test
    void aDriveBegunAfterTheSpineClosedIsNotRenewed() {
        nodeA.close();
        drive(nodeA);

        assertEquals(tickerA.ticks.size(), tickerA.stops.get(), "no renewal is left running");
        assertEquals(0, nodeA.renewingDrives());
        assertFalse(tickerA.ticks.get(0).getAsBoolean());
    }

    @Test
    void aDriveWhoseRenewalFoundTheRunLostIsNoLongerTracked() {
        drive(nodeA);
        clock.advance(TTL.plusSeconds(1));
        assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class, nodeB.beginResume(RUN, USER));

        assertFalse(tickerA.ticks.get(0).getAsBoolean());

        assertEquals(0, nodeA.renewingDrives(), "the spine holds no drive its renewal gave up on");
    }

    @Test
    void closingTheSpineEndsTheVirtualThreadOfABlockedDrive() throws Exception {
        var renewed = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        DurableRunSpine.LeaseTicker watched = (tick, period) -> DurableRunSpine.LeaseTicker.VIRTUAL_THREAD.schedule(() -> {
            thread.set(Thread.currentThread());
            var goesOn = tick.getAsBoolean();
            renewed.countDown();
            return goesOn;
        }, period);
        // The lease never lapses on the hand clock: only close() can end the renewal.
        var spine = new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMillis(30), true), "node-a",
                null, watched);
        spine.beginDrive(RUN, USER, "/chat").orElseThrow();
        assertTrue(renewed.await(10, TimeUnit.SECONDS), "the blocked drive renews its lease");

        spine.close();

        assertTrue(thread.get().join(Duration.ofSeconds(10)), "its renewal thread ends with the spine");
        assertEquals(0, spine.renewingDrives());
    }

    @Test
    void theVirtualThreadTickerRenewsUntilStopped() throws Exception {
        var renewed = new CountDownLatch(2);
        var thread = new AtomicReference<Thread>();
        var stop = DurableRunSpine.LeaseTicker.VIRTUAL_THREAD.schedule(() -> {
            thread.set(Thread.currentThread());
            renewed.countDown();
            return true;
        }, Duration.ofMillis(1));

        assertTrue(renewed.await(10, TimeUnit.SECONDS), "it ticks every period");
        stop.run();
        assertTrue(thread.get().join(Duration.ofSeconds(10)), "its thread ends once stopped");
    }

    @Test
    void theVirtualThreadTickerEndsWhenATickFindsTheRunLost() throws Exception {
        var thread = new AtomicReference<Thread>();
        var ticked = new CountDownLatch(1);
        DurableRunSpine.LeaseTicker.VIRTUAL_THREAD.schedule(() -> {
            thread.set(Thread.currentThread());
            ticked.countDown();
            return false;
        }, Duration.ofMillis(1));

        assertTrue(ticked.await(10, TimeUnit.SECONDS));
        assertTrue(thread.get().join(Duration.ofSeconds(10)), "a lost run ends the ticker");
    }

    @Test
    void theSpineHostsBuildRenewsALiveDrivesLeaseOnItsOwn() throws Exception {
        var renewed = new CountDownLatch(2);
        // On the hand clock the 30 ms lease never lapses: a tick delayed by a
        // loaded machine still renews it.
        var watched = new CountingJournal(new InMemoryEffectJournal(100, 100, clock)) {
            @Override
            public boolean renewLease(String runId, String owner, Duration ttl) {
                renewed.countDown();
                return super.renewLease(runId, owner, ttl);
            }
        };
        // The constructor the Spring and Quarkus hosts use.
        var spine = new DurableRunSpine(watched, new DurableRunConfig(true, Duration.ofMillis(30), true), "node-a");
        var context = spine.beginDrive(RUN, USER, "/chat").orElseThrow();

        assertTrue(renewed.await(10, TimeUnit.SECONDS), "the drive's lease is renewed with no step running");
        spine.completeDrive(context, true);
        assertFalse(context.renewingLease());
    }

    @Test
    void aRenewalTheJournalFailsIsRetriedAtTheNextTick() {
        var failing = new AtomicInteger(1);
        var flaky = new CountingJournal(new InMemoryEffectJournal(100, 100, clock)) {
            @Override
            public boolean renewLease(String runId, String owner, Duration ttl) {
                if (failing.getAndDecrement() > 0) {
                    throw new IllegalStateException("journal unreachable");
                }
                return super.renewLease(runId, owner, ttl);
            }
        };
        var ticker = new ManualTicker();
        var spine = new DurableRunSpine(flaky, new DurableRunConfig(true, TTL, true), "node-a", null, ticker);
        spine.beginDrive(RUN, USER, "/chat").orElseThrow();

        assertTrue(ticker.ticks.get(0).getAsBoolean(), "a failed renewal keeps the ticker going");
        clock.advance(TTL.dividedBy(2));
        assertTrue(ticker.ticks.get(0).getAsBoolean(), "and the next tick renews");
        clock.advance(TTL.dividedBy(2).plusSeconds(1));
        assertFalse(flaky.claimLease(RUN, "node-b", TTL), "the lease was renewed");
    }

    @Test
    void aJournalThatKeepsFailingEndsTheRenewal() {
        var down = new CountingJournal(new InMemoryEffectJournal(100, 100, clock)) {
            @Override
            public boolean renewLease(String runId, String owner, Duration ttl) {
                throw new IllegalStateException("journal closed");
            }
        };
        var ticker = new ManualTicker();
        var spine = new DurableRunSpine(down, new DurableRunConfig(true, TTL, true), "node-a", null, ticker);
        spine.beginDrive(RUN, USER, "/chat").orElseThrow();

        for (var i = 1; i < DurableRunContext.MAX_FAILED_RENEWALS; i++) {
            assertTrue(ticker.ticks.get(0).getAsBoolean());
        }
        assertFalse(ticker.ticks.get(0).getAsBoolean(), "the ticker gives up, a closed journal is not polled forever");
    }

    @Test
    void completingADriveTwiceFinishesItOnce() {
        var context = drive(nodeA);
        nodeA.completeDrive(context, false);
        var later = nodeA.beginDrive(RUN, USER, "/chat").orElseThrow();

        nodeA.completeDrive(context, false);

        assertEquals(1, journal.terminals.get(), "the second call does nothing");
        assertFalse(journal.claimLease(RUN, "node-c", TTL), "nor releases the lease of a later drive");
        nodeA.completeDrive(later, false);
    }

    @Test
    void aDriveThatLostItsLeaseDoesNotFinishTheRunAnotherNodeHolds() {
        var successful = spine("node-a", new ManualTicker(), false);
        var context = drive(successful);
        clock.advance(TTL.plusSeconds(1)); // blocked with no renewal: the lease lapses
        assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class, nodeB.beginResume(RUN, USER));

        successful.completeDrive(context, true);

        assertEquals(0, journal.terminals.get(), "the run is not marked terminal");
        assertEquals(0, journal.removals.get(), "nor removed");
        assertFalse(journal.fold(RUN).isEmpty(), "node-b's run keeps its history");
        assertFalse(journal.claimLease(RUN, "node-c", TTL), "and node-b keeps its lease");
    }

    @Test
    void aFailedDriveThatLostItsLeaseDoesNotFinishTheRunEither() {
        var context = drive(nodeA);
        clock.advance(TTL.plusSeconds(1));
        assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class, nodeB.beginResume(RUN, USER));

        nodeA.completeDrive(context, false);

        assertEquals(0, journal.terminals.get());
        assertFalse(journal.claimLease(RUN, "node-c", TTL), "node-b keeps its lease");
    }

    @Test
    void aDriveThatSawItsLeaseLostDoesNotReleaseTheLeaseOfALaterDriveOnTheSameNode() {
        var stale = drive(nodeA);
        clock.advance(TTL.plusSeconds(1));
        var tickerB = new ManualTicker();
        var spineB = spine("node-b", tickerB, true);
        var resumed = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                spineB.beginResume(RUN, USER)).context();
        assertFalse(tickerA.ticks.get(0).getAsBoolean(), "the stale drive's renewal finds the run lost");
        spineB.releaseDrive(resumed);
        // Another drive on node-a takes the run again, under the same owner.
        var later = nodeA.beginDrive(RUN, USER, "/chat").orElseThrow();

        nodeA.completeDrive(stale, false);

        assertEquals(0, journal.terminals.get(), "the stale drive finishes nothing");
        assertFalse(journal.claimLease(RUN, "node-c", TTL), "the later drive keeps its lease");
        nodeA.completeDrive(later, false);
        assertEquals(1, journal.terminals.get(), "the drive holding the lease finishes the run");
        assertTrue(journal.claimLease(RUN, "node-c", TTL), "and releases its lease");
    }

    @Test
    void aResumeThatLostItsLeaseDoesNotReleaseTheLeaseOfALaterDriveOnItsNode() {
        drive(nodeA);
        clock.advance(TTL.plusSeconds(1)); // node-a died
        var tickerB = new ManualTicker();
        var spineB = spine("node-b", tickerB, true);
        var stale = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                spineB.beginResume(RUN, USER)).context();
        clock.advance(TTL.plusSeconds(1)); // the resume blocked with no renewal
        var spineC = spine("node-c", new ManualTicker(), true);
        var takenOver = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                spineC.beginResume(RUN, USER)).context();
        assertFalse(tickerB.ticks.get(0).getAsBoolean(), "the stale resume's renewal finds the run lost");
        spineC.releaseDrive(takenOver);
        // Another drive on node-b takes the run again, under the same owner.
        var later = spineB.beginDrive(RUN, USER, "/chat").orElseThrow();

        spineB.releaseDrive(stale);

        assertFalse(journal.claimLease(RUN, "node-d", TTL), "the later drive keeps its lease");
        spineB.completeDrive(later, false);
        assertTrue(journal.claimLease(RUN, "node-d", TTL));
    }

    @Test
    void aDriveThatNeverSawItsLeaseLostCannotTellALaterDriveOnItsNodeFromItself() {
        // The documented limit: the lease owner is the node's, not the drive's.
        var stale = drive(nodeA);
        clock.advance(TTL.plusSeconds(1));
        var spineB = spine("node-b", new ManualTicker(), true);
        var resumed = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                spineB.beginResume(RUN, USER)).context();
        spineB.releaseDrive(resumed);
        var later = nodeA.beginDrive(RUN, USER, "/chat").orElseThrow();
        // No renewal of the stale drive ran meanwhile (its ticker did not fire).

        nodeA.completeDrive(stale, false);

        assertEquals(1, journal.terminals.get(), "the stale drive finishes the run as its own");
        assertTrue(journal.claimLease(RUN, "node-c", TTL), "and releases the later drive's lease");
        nodeA.completeDrive(later, false);
    }

    @Test
    void aDriveHoldingItsLeaseStillFinishesTheRun() {
        var successful = spine("node-a", new ManualTicker(), false);
        var context = drive(successful);
        clock.advance(TTL.plusSeconds(1)); // lapsed, but no one claimed the run meanwhile

        successful.completeDrive(context, true);

        assertEquals(1, journal.terminals.get());
        assertEquals(1, journal.removals.get());
        assertTrue(journal.claimLease(RUN, "node-c", TTL), "its lease is released");
    }

    @Test
    void aJournalErrorOnTheLastRenewalStillFinishesTheRun() {
        var failing = new AtomicInteger();
        var flaky = new CountingJournal(new InMemoryEffectJournal(100, 100, clock)) {
            @Override
            public boolean renewLease(String runId, String owner, Duration ttl) {
                if (failing.getAndDecrement() > 0) {
                    throw new IllegalStateException("database is locked");
                }
                return super.renewLease(runId, owner, ttl);
            }
        };
        var spine = new DurableRunSpine(flaky, new DurableRunConfig(true, TTL, true), "node-a", null,
                new ManualTicker());
        var context = spine.beginDrive(RUN, USER, "/chat").orElseThrow();
        failing.set(1); // the renewal completeDrive makes fails once

        spine.completeDrive(context, false);

        assertEquals(1, flaky.terminals.get(), "the finished run is marked terminal");
        assertEquals(1, flaky.releases.get(), "and its lease released");
        assertTrue(flaky.claimLease(RUN, "node-c", TTL));
    }

    @Test
    void aJournalThatCannotRenewAtTheEndStillFinishesTheRun() {
        var down = new AtomicBoolean();
        var flaky = new CountingJournal(new InMemoryEffectJournal(100, 100, clock)) {
            @Override
            public boolean renewLease(String runId, String owner, Duration ttl) {
                if (down.get()) {
                    throw new IllegalStateException("database is locked");
                }
                return super.renewLease(runId, owner, ttl);
            }
        };
        var spine = new DurableRunSpine(flaky, new DurableRunConfig(true, TTL, false), "node-a", null,
                new ManualTicker());
        var context = spine.beginDrive(RUN, USER, "/chat").orElseThrow();
        down.set(true);

        spine.completeDrive(context, true);

        assertEquals(1, flaky.terminals.get(), "a renewal that throws does not mean the lease was lost");
        assertEquals(1, flaky.removals.get());
        assertEquals(1, flaky.releases.get());
    }

    @Test
    void exactlyOneOfConcurrentEndsFinishesTheDrive() throws Exception {
        var context = drive(nodeA);
        var start = new CountDownLatch(1);
        var threads = new java.util.ArrayList<Thread>();
        for (var i = 0; i < 8; i++) {
            var complete = i % 2 == 0;
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (complete) {
                    nodeA.completeDrive(context, false);
                } else {
                    nodeA.releaseDrive(context);
                }
            }));
        }
        start.countDown();
        for (var t : threads) {
            assertTrue(t.join(Duration.ofSeconds(10)));
        }

        assertEquals(1, journal.releases.get(), "the lease is released once");
        assertFalse(context.markEnded(), "the drive ended once");
        assertTrue(journal.terminals.get() <= 1, "and is finished at most once");
    }

    @Test
    void markEndedReportsTheCallThatEndedTheDrive() {
        var context = drive(nodeA);
        assertTrue(context.markEnded());
        assertFalse(context.markEnded());
        assertEquals(1, tickerA.stops.get());

        nodeA.completeDrive(context, false);
        nodeA.releaseDrive(context);
        assertEquals(0, journal.terminals.get(), "a drive ended already is neither finished");
        assertEquals(0, journal.releases.get(), "nor released");
    }

    /** A ticker the test fires by hand, so renewal is deterministic. */
    private static final class ManualTicker implements DurableRunSpine.LeaseTicker {
        final List<BooleanSupplier> ticks = new CopyOnWriteArrayList<>();
        final List<Duration> periods = new CopyOnWriteArrayList<>();
        final AtomicInteger stops = new AtomicInteger();

        @Override
        public Runnable schedule(BooleanSupplier tick, Duration period) {
            ticks.add(tick);
            periods.add(period);
            var stopped = new AtomicBoolean();
            return () -> {
                if (stopped.compareAndSet(false, true)) {
                    stops.incrementAndGet();
                }
            };
        }
    }

    /** Counts the lease renewals and the terminal operations reaching a journal. */
    private static class CountingJournal implements EffectJournal {
        final AtomicInteger renewals = new AtomicInteger();
        final AtomicInteger terminals = new AtomicInteger();
        final AtomicInteger removals = new AtomicInteger();
        final AtomicInteger releases = new AtomicInteger();
        private final EffectJournal delegate;

        CountingJournal(EffectJournal delegate) {
            this.delegate = delegate;
        }

        @Override
        public long appendPending(String runId, EffectKind kind, String idempotencyKey, String requestDigest) {
            return delegate.appendPending(runId, kind, idempotencyKey, requestDigest);
        }

        @Override
        public void commit(String runId, String idempotencyKey, String resultPayload) {
            delegate.commit(runId, idempotencyKey, resultPayload);
        }

        @Override
        public void markFailed(String runId, String idempotencyKey, String reason) {
            delegate.markFailed(runId, idempotencyKey, reason);
        }

        @Override
        public Optional<EffectRecord> lookupCommitted(String runId, String idempotencyKey) {
            return delegate.lookupCommitted(runId, idempotencyKey);
        }

        @Override
        public List<EffectRecord> fold(String runId) {
            return delegate.fold(runId);
        }

        @Override
        public boolean claimLease(String runId, String owner, Duration ttl) {
            return delegate.claimLease(runId, owner, ttl);
        }

        @Override
        public boolean renewLease(String runId, String owner, Duration ttl) {
            renewals.incrementAndGet();
            return delegate.renewLease(runId, owner, ttl);
        }

        @Override
        public void releaseLease(String runId, String owner) {
            releases.incrementAndGet();
            delegate.releaseLease(runId, owner);
        }

        @Override
        public void markTerminal(String runId, EffectStatus terminal) {
            terminals.incrementAndGet();
            delegate.markTerminal(runId, terminal);
        }

        @Override
        public void removeRun(String runId) {
            removals.incrementAndGet();
            delegate.removeRun(runId);
        }

        @Override
        public boolean durable() {
            return delegate.durable();
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public int maxEffectsPerRun() {
            return delegate.maxEffectsPerRun();
        }
    }

    /** The output sink of a resume, carrying the run's id. */
    private static final class RunSession implements StreamingSession {
        private boolean completed;

        @Override
        public Optional<String> runId() {
            return Optional.of(RUN);
        }

        @Override
        public void emit(AiEvent event) {
        }

        @Override
        public String sessionId() {
            return "session";
        }

        @Override
        public void send(String text) {
        }

        @Override
        public void sendMetadata(String key, Object value) {
        }

        @Override
        public void progress(String message) {
        }

        @Override
        public void complete() {
            completed = true;
        }

        @Override
        public void complete(String summary) {
            completed = true;
        }

        @Override
        public void error(Throwable t) {
        }

        @Override
        public boolean isClosed() {
            return completed;
        }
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
