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

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A wake that could not be driven leaves its run recoverable: a wake refused
 * because another owner holds the run's lease (a process that died holding it
 * keeps it until it lapses) is not a failed start and never gives the run up,
 * a give-up that cannot be recorded lets go of the hold its wake took, and a
 * run is given up for want of a wake only once its timer fired in vain for
 * {@link ParkWakes#GIVE_UP_AFTER}, never on a first fire however late.
 */
class ParkWakeNotStartedTest {

    private static final String PATH = "/ai/park";

    private static final String ANSWER = "{\"outcome\":\"GIVEN\",\"answer\":\"ship\"}";

    /** The fewest re-arms of a park timer that add up to the give-up's day. */
    private static final int GIVE_UP_FIRES = giveUpFires();

    private static int giveUpFires() {
        var attempts = 0;
        while (DurableRuns.parkBackedOff(attempts).compareTo(ParkWakes.GIVE_UP_AFTER) < 0) {
            attempts++;
        }
        return attempts;
    }

    /** A run of alice parked on a question; returns the question's step key. */
    private static String parked(EffectJournal journal, String runId, Instant deadline) {
        var prompt = EffectKeys.promptInput(runId);
        journal.appendPending(runId, EffectKind.PROMPT_INPUT, prompt, "prompt");
        journal.commit(runId, prompt, PromptSeeds.serialize(
                new EffectRecord.PromptSeed("order", "conn-1", "conv-1", "alice", PATH, null, null)));
        var step = EffectKeys.humanInput(runId, "confirm", "alice", 0);
        journal.appendPending(runId, EffectKind.HUMAN_INPUT, step, "question");
        var park = EffectKeys.humanInputPark(step);
        journal.appendPending(runId, EffectKind.HUMAN_INPUT, park, "park");
        journal.commit(runId, park, new ParkRecord("hin_000000000000000000000001", deadline).encode());
        return step;
    }

    private static DurableRuns runs(Journal journal, RecordingTimers timers) {
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        runs.install(new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                "restarted-node"));
        runs.installParkTimers(timers);
        return runs;
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for: " + what);
            }
            Thread.sleep(5);
        }
    }

    @Test
    void aRestoreRefusedByAnotherOwnersLeaseIsNotAFailedStartAndDrivesTheRunOnceTheLeaseIsFree()
            throws Exception {
        var journal = new Journal();
        var step = parked(journal, "r1", Instant.now().plus(Duration.ofHours(1)));
        // Answered; then the node driving it on died holding its lease.
        journal.commit("r1", step, ANSWER);
        journal.leasedElsewhere.set(true);
        var timers = new RecordingTimers();
        var runs = runs(journal, timers);
        var driver = new RecordingDriver();
        runs.registerParkDriver(PATH, driver);

        // More fires than the failed starts that give a run up, all while the lease lives.
        for (var i = 1; i <= ParkWakes.MAX_FAILED_STARTS + 2; i++) {
            var refusals = i;
            timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), 0));
            await(() -> journal.refusals.get() == refusals && timers.arms.get() == 2 * refusals
                    && !runs.parkedRuns().holds("r1"), "refused " + refusals + " time(s): " + timers.calls);
        }

        assertTrue(journal.ended.isEmpty(), "nothing is given up while the lease lives: " + journal.ended);
        assertTrue(driver.drives.isEmpty());
        var armed = timers.armed.get("r1");
        assertTrue(armed != null && armed.fireAt().isAfter(Instant.now().plus(Duration.ofSeconds(30))),
                "it waits for the lease to lapse: " + armed);

        // The lease lapsed: the timer's fire drives the run on.
        journal.leasedElsewhere.set(false);
        timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), 0));
        await(() -> !driver.drives.isEmpty(), "driven on");
        assertEquals(List.of("r1:restore"), driver.drives);
        assertTrue(journal.ended.isEmpty(), journal.ended.toString());
    }

    @Test
    void aWakeRefusedByAnotherOwnersLeaseParksTheRunAgain() throws Exception {
        var journal = new Journal();
        var deadline = Instant.now().plus(Duration.ofHours(1));
        var step = parked(journal, "r1", deadline);
        journal.commit("r1", step, ANSWER);
        journal.leasedElsewhere.set(true);
        var timers = new RecordingTimers();
        var runs = runs(journal, timers);
        assertTrue(runs.parkedRuns().hold("r1", ParkedRuns.State.PARKED, PATH, null,
                "hin_000000000000000000000001", deadline));
        var driver = new RecordingDriver();
        runs.registerParkDriver(PATH, driver);

        for (var i = 1; i <= ParkWakes.MAX_FAILED_STARTS + 1; i++) {
            var refusals = i;
            timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), 0));
            await(() -> journal.refusals.get() == refusals && timers.arms.get() == 2 * refusals
                    && runs.parkedRuns().state("r1").orElse(null) == ParkedRuns.State.PARKED,
                    "refused " + refusals + " time(s): " + timers.calls);
        }
        assertTrue(journal.ended.isEmpty(), journal.ended.toString());

        journal.leasedElsewhere.set(false);
        timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), 0));
        await(() -> !driver.drives.isEmpty(), "woken");
        assertEquals(List.of("r1:wake"), driver.drives);
    }

    @Test
    void aGiveUpThatCannotClaimTheLeaseLetsGoOfTheHoldAndTheRunIsDrivenLater() throws Exception {
        var journal = new Journal();
        var step = parked(journal, "r1", Instant.now().plus(Duration.ofHours(1)));
        journal.commit("r1", step, ANSWER);
        var timers = new RecordingTimers();
        var runs = runs(journal, timers);
        var driver = new RecordingDriver();
        // Its wakes fail to start; the last one's give-up finds the lease taken meanwhile.
        driver.refuse.set(ParkWakes.MAX_FAILED_STARTS);
        driver.onRefusal = left -> journal.leasedElsewhere.set(left == 0);
        runs.registerParkDriver(PATH, driver);

        for (var i = 1; i <= ParkWakes.MAX_FAILED_STARTS; i++) {
            var arms = 2 * i;
            timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), 0));
            await(() -> timers.arms.get() == arms && !runs.parkedRuns().holds("r1"),
                    "wake " + arms / 2 + " not started: " + timers.calls);
        }

        // Refused twice: the failed drive's lease check as it gives the lease back (a journal that
        // does not renew atomically renews by claiming), then the give-up's claim.
        assertEquals(2, journal.refusals.get(), "the give-up's claim was refused");
        assertTrue(journal.ended.isEmpty(), "nothing is recorded: " + journal.ended);
        assertTrue(timers.armed.containsKey("r1"), "its timer tries again: " + timers.calls);

        journal.leasedElsewhere.set(false);
        timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), 0));
        await(() -> !driver.drives.isEmpty(), "driven on once its wake starts");
        assertEquals(List.of("r1:restore"), driver.drives);
    }

    @Test
    void aRunNothingHereCanWakeIsGivenUpOnlyOnceItsTimerFiredInVainForADay() throws Exception {
        var journal = new Journal();
        var deadline = Instant.now().minus(ParkWakes.GIVE_UP_AFTER).minus(Duration.ofHours(1));
        var step = parked(journal, "r1", deadline);
        var timers = new RecordingTimers();
        // No endpoint is deployed for its path.
        runs(journal, timers);

        timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), 0));
        await(() -> timers.calls.contains("rearm:r1"), "backs off");
        timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), GIVE_UP_FIRES - 1));
        await(() -> timers.calls.stream().filter("rearm:r1"::equals).count() == 2, "backs off again");
        assertTrue(journal.ended.isEmpty(), "a day past its deadline, not a day of fires: " + journal.ended);
        assertTrue(ParkRecord.scan(journal.fold("r1")).orElseThrow().open());

        // A day of fires: given up, but its lease is taken meanwhile; the give-up is tried again
        // on the next fire, its re-arms still counted.
        journal.leasedElsewhere.set(true);
        timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), GIVE_UP_FIRES));
        await(() -> timers.calls.stream().filter("rearm:r1"::equals).count() == 3, "the give-up waits");
        assertTrue(journal.ended.isEmpty(), journal.ended.toString());
        assertEquals(GIVE_UP_FIRES + 1, timers.armed.get("r1").attempt(), "its re-arms still count");

        journal.leasedElsewhere.set(false);
        timers.handler.accept(timers.armed.get("r1"));
        await(() -> journal.ended.contains("markTerminal:FAILED"), "given up");
        assertEquals(List.of("markFailed:" + step, "markTerminal:FAILED"), journal.ended);
        // The give-up cancels its timer after it records the run's end, on the fire's thread.
        await(() -> timers.calls.contains("cancel:r1"), "its timer is cancelled: " + timers.calls);
    }

    @Test
    void theBackoffOfAParkTimerAddsUpItsReArms() {
        assertEquals(Duration.ZERO, DurableRuns.parkBackedOff(0));
        assertEquals(Duration.ofSeconds(5), DurableRuns.parkBackedOff(1));
        assertEquals(Duration.ofSeconds(15), DurableRuns.parkBackedOff(2));
        // 5 s doubling to 320 s (635 s), then 10 minutes each.
        assertEquals(Duration.ofSeconds(635), DurableRuns.parkBackedOff(7));
        assertEquals(Duration.ofSeconds(635 + 600), DurableRuns.parkBackedOff(8));
        assertTrue(DurableRuns.parkBackedOff(GIVE_UP_FIRES - 1).compareTo(ParkWakes.GIVE_UP_AFTER) < 0);
        assertFalse(DurableRuns.parkBackedOff(Integer.MAX_VALUE).isNegative());
    }

    /**
     * A journal whose lease another owner holds while {@link #leasedElsewhere}
     * is set, recording what ends a run.
     */
    private static final class Journal extends ForwardingJournal {
        final AtomicBoolean leasedElsewhere = new AtomicBoolean();
        final AtomicInteger refusals = new AtomicInteger();
        final List<String> ended = new CopyOnWriteArrayList<>();

        Journal() {
            super(new InMemoryEffectJournal());
        }

        @Override
        public boolean claimLease(String runId, String owner, Duration ttl) {
            if (leasedElsewhere.get()) {
                refusals.incrementAndGet();
                return false;
            }
            return super.claimLease(runId, owner, ttl);
        }

        @Override
        public void markFailed(String runId, String idempotencyKey, String reason) {
            ended.add("markFailed:" + idempotencyKey);
            super.markFailed(runId, idempotencyKey, reason);
        }

        @Override
        public void markTerminal(String runId, EffectStatus terminal) {
            ended.add("markTerminal:" + terminal);
            super.markTerminal(runId, terminal);
        }
    }

    private static final class RecordingTimers implements ParkTimers {
        final ConcurrentHashMap<String, Armed> armed = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final AtomicInteger arms = new AtomicInteger();
        volatile Consumer<Armed> handler;

        @Override
        public void arm(String runId, String endpointPath, Instant fireAt) {
            calls.add("arm:" + runId);
            armed.put(runId, new Armed(runId, endpointPath, fireAt, 0));
            arms.incrementAndGet();
        }

        @Override
        public void rearm(Armed fired, Instant fireAt) {
            calls.add("rearm:" + fired.runId());
            armed.put(fired.runId(), new Armed(fired.runId(), fired.endpointPath(), fireAt, fired.attempt() + 1));
        }

        @Override
        public boolean cancel(String runId) {
            calls.add("cancel:" + runId);
            return armed.remove(runId) != null;
        }

        @Override
        public boolean running() {
            return true;
        }

        @Override
        public void onFire(Consumer<Armed> handler) {
            this.handler = handler;
        }
    }

    /** An endpoint that starts each drive, after refusing the first {@link #refuse} ones. */
    private static final class RecordingDriver implements ParkDriver {
        final List<String> drives = new CopyOnWriteArrayList<>();
        final AtomicInteger refuse = new AtomicInteger();
        volatile Consumer<Integer> onRefusal = left -> { };

        @Override
        public boolean drive(DurableRunContext context, EffectRecord.PromptSeed seed, String requestId,
                             boolean restore, Consumer<DriveEnd> ended) {
            if (refuse.get() > 0) {
                onRefusal.accept(refuse.decrementAndGet());
                return false;
            }
            drives.add(context.runId() + (restore ? ":restore" : ":wake"));
            return true;
        }

        @Override
        public boolean drivenElsewhere(String runId, boolean restore) {
            return false;
        }

        @Override
        public void forget(String runId) {
        }
    }
}
