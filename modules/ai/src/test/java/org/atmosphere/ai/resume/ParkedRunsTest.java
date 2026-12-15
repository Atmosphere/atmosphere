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

import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The parked runs of one application: their states move by compare-and-set, within the cap. */
class ParkedRunsTest {

    @Test
    void aRunMovesThroughItsStatesOnlyFromTheStateItIsIn() {
        var runs = new ParkedRuns(4);
        assertTrue(runs.reserve("r1", "/ai", "mem-1"));
        assertEquals(ParkedRuns.State.PARKING, runs.state("r1").orElseThrow());
        assertFalse(runs.reserve("r1", "/ai", "mem-1"), "a run is held once");
        assertTrue(runs.question("r1", "hin_000000000000000000000001", Instant.EPOCH));

        assertFalse(runs.transition("r1", ParkedRuns.State.PARKED, ParkedRuns.State.SETTLING),
                "a run parking is not settled");
        assertFalse(runs.parked("r1"), "nothing asked it to wake");
        assertEquals(ParkedRuns.State.PARKED, runs.state("r1").orElseThrow());
        assertFalse(runs.release("r1"), "a parked run is not given back as a park that fell through");
        assertFalse(runs.question("r1", "hin_000000000000000000000002", Instant.EPOCH),
                "the question is noted while parking only");
        assertEquals("hin_000000000000000000000001", runs.lookup("r1").orElseThrow().requestId());

        assertTrue(runs.transition("r1", ParkedRuns.State.PARKED, ParkedRuns.State.SETTLING));
        assertFalse(runs.transition("r1", ParkedRuns.State.PARKED, ParkedRuns.State.SETTLING),
                "of two settles one wins");
        assertTrue(runs.transition("r1", ParkedRuns.State.SETTLING, ParkedRuns.State.WAKING));
        assertTrue(runs.finish("r1"));
        assertTrue(runs.state("r1").isEmpty());
        assertEquals(0, runs.count());
        assertFalse(runs.finish("r1"));
    }

    @Test
    void anAnswerWhileParkingWakesTheRunOnceItParked() {
        var runs = new ParkedRuns(4);
        runs.reserve("r1", "/ai", null);
        assertTrue(runs.requestWake("r1"));
        assertTrue(runs.parked("r1"), "parked with its question ended: it wakes now");
        assertEquals(ParkedRuns.State.WAKING, runs.state("r1").orElseThrow(),
                "woken in the same step it parked in: nothing else takes it in between");
        assertFalse(runs.requestWake("r1"), "a parked run is woken by its settle, not noted");
    }

    @Test
    void aWokenRunParksAgainInItsPlaceAndAFallBackReturnsToItsDrive() {
        var runs = new ParkedRuns(1);
        assertTrue(runs.reserve("r1", "/ai", "mem"));
        runs.parked("r1");
        assertTrue(runs.transition("r1", ParkedRuns.State.PARKED, ParkedRuns.State.SETTLING));
        assertTrue(runs.transition("r1", ParkedRuns.State.SETTLING, ParkedRuns.State.WAKING));
        assertFalse(runs.reserve("r2", "/ai", null), "the woken run keeps its place under the cap");

        assertTrue(runs.reenter("r1"), "its wake drive parks it again on its next question");
        assertEquals(ParkedRuns.State.PARKING, runs.state("r1").orElseThrow());
        assertTrue(runs.release("r1"), "that park fell through: the question waits live");
        assertEquals(ParkedRuns.State.WAKING, runs.state("r1").orElseThrow(),
                "back to the drive that holds it, not dropped");
        assertEquals(1, runs.count());

        assertTrue(runs.reenter("r1"));
        assertFalse(runs.parked("r1"));
        assertEquals(ParkedRuns.State.PARKED, runs.state("r1").orElseThrow());
        assertNull(runs.lookup("r1").orElseThrow().before());
        assertFalse(runs.reenter("r1"), "only a run being driven parks again");
    }

    @Test
    void aRunRecoveredFromItsJournalIsHeldPastTheCapAndOnlyADrivenRunHasAToken() {
        var runs = new ParkedRuns(0);
        assertTrue(runs.hold("r1", ParkedRuns.State.RESTORING, "/ai", "mem", "hin_000000000000000000000001",
                Instant.EPOCH), "durable already: the cap does not refuse it");
        assertFalse(runs.hold("r1", ParkedRuns.State.RESTORING, "/ai", "mem", null, null), "held once");
        assertEquals(1, runs.count());
        assertEquals("r1", runs.token("r1").orElseThrow().runId());
        assertTrue(runs.hold("r2", ParkedRuns.State.SETTLING, "/ai", null, null, null));
        assertTrue(runs.token("r2").isEmpty(), "a run being settled is not driven");
        assertTrue(runs.token("r3").isEmpty());
        assertEquals(0, ParkedRuns.Token.class.getConstructors().length, "no other code mints a token");
        assertEquals(0, ParkedRuns.Token.class.getDeclaredConstructors()[0].getModifiers()
                & java.lang.reflect.Modifier.PUBLIC);
    }

    @Test
    void aParkThatFellThroughGivesItsSlotBack() {
        var runs = new ParkedRuns(1);
        assertTrue(runs.reserve("r1", "/ai", "mem"));
        assertFalse(runs.reserve("r2", "/ai", null), "the cap is reached");
        assertTrue(runs.release("r1"));
        assertTrue(runs.reserve("r2", "/ai", null), "the slot is free again");
        assertEquals(1, runs.count());
    }

    @Test
    void aCapOfZeroParksNothing() {
        var runs = new ParkedRuns(0);
        assertFalse(runs.reserve("r1", "/ai", null));
        assertEquals(0, runs.count());
        assertThrows(IllegalArgumentException.class, () -> new ParkedRuns(-1));
    }

    @Test
    void theMemoryOfAHeldRunIsKeptUntilItIsNoLongerHeld() {
        var runs = new ParkedRuns(2);
        runs.reserve("r1", "/ai", "conn-1");
        assertTrue(runs.holdsMemoryKey("conn-1"));
        assertFalse(runs.holdsMemoryKey("conn-2"));
        assertFalse(runs.holdsMemoryKey(null));
        runs.parked("r1");
        assertTrue(runs.holdsMemoryKey("conn-1"));
        runs.finish("r1");
        assertFalse(runs.holdsMemoryKey("conn-1"));
    }

    @Test
    void concurrentReservationsNeverPassTheCap() throws Exception {
        var runs = new ParkedRuns(10);
        var start = new CountDownLatch(1);
        var admitted = new AtomicInteger();
        var threads = new ArrayList<Thread>();
        for (int i = 0; i < 100; i++) {
            var runId = "r" + i;
            threads.add(Thread.startVirtualThread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (runs.reserve(runId, "/ai", null)) {
                    admitted.incrementAndGet();
                }
            }));
        }
        start.countDown();
        for (var t : threads) {
            t.join();
        }
        assertEquals(10, admitted.get());
        assertEquals(10, runs.count());
        assertEquals(10, runs.list().size());
    }

    @Test
    void theCapIsTheApplicationsInitParameter() {
        assertEquals(ParkedRuns.DEFAULT_MAX_PARKED_RUNS, ParkedRuns.capacityOf(null));
        for (var value : new String[] {"7", "0", "-3", "many"}) {
            var framework = frameworkWith(ParkedRuns.MAX_PARKED_RUNS_PROPERTY, value);
            var expected = switch (value) {
                case "7" -> 7;
                case "0" -> 0;
                default -> ParkedRuns.DEFAULT_MAX_PARKED_RUNS;
            };
            assertEquals(expected, ParkedRuns.capacityOf(framework.getAtmosphereConfig()), value);
        }
        var off = frameworkWith(ParkedRuns.MAX_PARKED_RUNS_PROPERTY, "0");
        assertEquals(0, DurableRuns.of(off.getAtmosphereConfig()).parkedRuns().capacity());
    }

    /**
     * A host that creates the application's durable-run state before the
     * framework initialized (the Spring starters install their spine then)
     * sets the bound as an init parameter it cannot be read by yet: the bound
     * is read again once the application started.
     */
    @Test
    void theCapSetBeforeTheFrameworkInitializedAppliesOnceItStarted() {
        var framework = new AtmosphereFramework();
        framework.addInitParameter(ParkedRuns.MAX_PARKED_RUNS_PROPERTY, "0");
        var runs = DurableRuns.of(framework.getAtmosphereConfig());
        assertEquals(ParkedRuns.DEFAULT_MAX_PARKED_RUNS, runs.parkedRuns().capacity(),
                "not readable before the framework initialized");
        try {
            framework.init();
            assertEquals(0, runs.parkedRuns().capacity(), "read again once the application started");
        } finally {
            framework.destroy();
        }
    }

    @Test
    void parkingIsAvailableOnlyWithTimersAndACrashDurableListingJournal() {
        var config = new AtmosphereFramework().getAtmosphereConfig();
        var runs = DurableRuns.of(config);
        var timers = new NoopTimers();
        assertFalse(runs.parkingAvailable(), "nothing installed");

        runs.install(new DurableRunSpine(new InMemoryEffectJournal(), new DurableRunConfig(true,
                java.time.Duration.ofMinutes(1), true), "node"));
        runs.installParkTimers(timers);
        assertFalse(runs.parkingAvailable(), "the in-memory journal does not survive a restart");
        assertTrue(timers.routed, "fires are routed to the application");

        assertTrue(runs.uninstallParkTimers(timers));
        assertFalse(timers.routed, "uninstalling stops routing the fires");
        assertFalse(runs.uninstallParkTimers(timers));
        assertTrue(runs.parkTimers().isEmpty());
    }

    @Test
    void parkingNeedsAJournalThatListsTheCommittedStepsToo() {
        for (var listsCommitted : new boolean[] {true, false}) {
            var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
            var journal = new ForwardingJournal(new InMemoryEffectJournal()) {
                @Override
                public boolean durable() {
                    return true;
                }

                @Override
                public boolean supportsCommitIfPending() {
                    return true;
                }

                @Override
                public boolean listsPendingSteps() {
                    return true;
                }

                @Override
                public boolean listsCommittedSteps() {
                    return listsCommitted;
                }

                @Override
                public boolean renewsLeaseAtomically() {
                    return true;
                }
            };
            runs.install(new DurableRunSpine(journal, new DurableRunConfig(true,
                    java.time.Duration.ofMinutes(1), true), "node"));
            var timers = new NoopTimers();
            runs.installParkTimers(timers);
            assertEquals(listsCommitted, runs.parkingAvailable(), "a run whose answer was recorded but that was "
                    + "never driven on is found only by listing the committed steps: " + listsCommitted);
            runs.uninstallParkTimers(timers);
        }
    }

    @Test
    void parkingNeedsAJournalThatRenewsALeaseWithoutTakingAFreeOne() {
        for (var atomic : new boolean[] {true, false}) {
            var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
            var memory = new InMemoryEffectJournal();
            var journal = new ForwardingJournal(memory) {
                @Override
                public boolean durable() {
                    return true;
                }

                @Override
                public boolean supportsCommitIfPending() {
                    return true;
                }

                @Override
                public boolean listsPendingSteps() {
                    return true;
                }

                @Override
                public boolean listsCommittedSteps() {
                    return true;
                }

                @Override
                public boolean renewLease(String runId, String owner, java.time.Duration ttl) {
                    return atomic ? memory.renewLease(runId, owner, ttl) : super.renewLease(runId, owner, ttl);
                }

                @Override
                public boolean renewsLeaseAtomically() {
                    return atomic;
                }
            };
            runs.install(new DurableRunSpine(journal, new DurableRunConfig(true,
                    java.time.Duration.ofMinutes(1), true), "node"));
            var timers = new NoopTimers();
            runs.installParkTimers(timers);
            assertEquals(atomic, runs.parkingAvailable(), "an answer to a run still parking renews the drive's "
                    + "lease and must never take a free one: " + atomic);
            runs.uninstallParkTimers(timers);
        }
        assertTrue(new InMemoryEffectJournal().renewsLeaseAtomically());
        assertFalse(new ForwardingJournal(new InMemoryEffectJournal()).renewsLeaseAtomically(),
                "a journal that keeps the default renewal says so");
    }

    @Test
    void aFireNothingWakesIsArmedAgainWithBackoff() throws InterruptedException {
        assertEquals(java.time.Duration.ofSeconds(5), DurableRuns.parkRearmDelay(0));
        assertEquals(java.time.Duration.ofSeconds(10), DurableRuns.parkRearmDelay(1));
        assertEquals(java.time.Duration.ofMinutes(10), DurableRuns.parkRearmDelay(30));

        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        var timers = new NoopTimers();
        runs.installParkTimers(timers);
        runs.parkTimerFired(new ParkTimers.Armed("r1", "/ai", Instant.now(), 2));
        // Handled off the timer service's thread: no endpoint here, so it is armed again.
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (timers.rearmed.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(1, timers.rearmed.get(), "the timer is not lost");
    }

    /** A framework, not initialized, whose configuration reads the init parameter {@code name}. */
    private static AtmosphereFramework frameworkWith(String name, String value) {
        var params = mock(jakarta.servlet.ServletConfig.class);
        when(params.getServletContext()).thenReturn(mock(jakarta.servlet.ServletContext.class));
        var framework = new AtmosphereFramework() {
            {
                servletConfig(params, true);
            }
        };
        framework.addInitParameter(name, value);
        return framework;
    }

    private static final class NoopTimers implements ParkTimers {
        volatile boolean routed;
        final AtomicInteger rearmed = new AtomicInteger();

        @Override
        public void arm(String runId, String endpointPath, Instant fireAt) {
        }

        @Override
        public void rearm(Armed fired, Instant fireAt) {
            rearmed.incrementAndGet();
        }

        @Override
        public boolean cancel(String runId) {
            return false;
        }

        @Override
        public boolean running() {
            return true;
        }

        @Override
        public void onFire(java.util.function.Consumer<Armed> handler) {
            routed = handler != null;
        }
    }
}
