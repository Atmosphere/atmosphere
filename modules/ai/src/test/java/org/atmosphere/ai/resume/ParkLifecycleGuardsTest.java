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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What keeps a parked run to the drives that may touch it: a run whose
 * question ended is not resumed until its park is closed, a wake finding the
 * run driven here already takes no lease, the wakes read only the
 * application's own spine, and only this package moves a held run.
 */
class ParkLifecycleGuardsTest {

    private static final String PATH = "/ai/park";

    /** The fewest re-arms of a park timer that add up to the give-up's day. */
    private static final int GIVE_UP_FIRES = giveUpFires();

    private static int giveUpFires() {
        var attempts = 0;
        while (DurableRuns.parkBackedOff(attempts).compareTo(ParkWakes.GIVE_UP_AFTER) < 0) {
            attempts++;
        }
        return attempts;
    }

    @AfterEach
    void tearDown() {
        DurableRunSpineHolder.reset();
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

    private static DurableRunSpine spine(EffectJournal journal) {
        return new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMinutes(1), true), "node");
    }

    @Test
    void aRunWhoseQuestionEndedIsNotResumedUntilItsParkIsClosed() {
        var journal = new InMemoryEffectJournal();
        var spine = spine(journal);
        var step = parked(journal, "r1", Instant.now().plus(Duration.ofHours(1)));
        journal.commit("r1", step, "{\"outcome\":\"GIVEN\",\"answer\":\"ship\"}");

        var config = new AtmosphereFramework().getAtmosphereConfig();
        var runs = DurableRuns.of(config);
        runs.install(spine);
        assertTrue(runs.parkedInJournal("r1"), "a run whose question ended is still the park's to drive on");
        var declined = assertInstanceOf(DurableRunSpine.ResumeOutcome.None.class, spine.beginResume("r1", "alice"));
        assertEquals("run parked", declined.reason());
        assertInstanceOf(DurableRunSpine.ResumeOutcome.None.class, spine.beginResumeAsAdmin("r1"));
        assertTrue(journal.claimLease("r1", "other-node", Duration.ofMinutes(1)),
                "a declined resume claimed no lease");
        journal.releaseLease("r1", "other-node");

        assertTrue(spine.closePark("r1"));
        assertTrue(ParkRecord.scan(journal.fold("r1")).orElseThrow().closed());
        assertFalse(runs.parkedInJournal("r1"), "a closed park holds the run no more");
        var resumed = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class, spine.beginResume("r1", "alice"));
        spine.releaseDrive(resumed.context());
    }

    @Test
    void aDriveThatFinishesAWokenRunClosesItsParkBeforeItIsTerminal() {
        var journal = new InMemoryEffectJournal();
        var spine = spine(journal);
        var step = parked(journal, "r1", Instant.now().plus(Duration.ofHours(1)));
        journal.commit("r1", step, "{\"outcome\":\"GIVEN\",\"answer\":\"ship\"}");
        var parked = new ParkedRuns(4);
        assertTrue(parked.hold("r1", ParkedRuns.State.WAKING, PATH, null, null, null));

        var wake = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                spine.beginWake(parked.token("r1").orElseThrow()));
        assertTrue(wake.context().parkRecorded(), "a wake drive knows its run parked");
        spine.completeDrive(wake.context(), false);

        var scan = ParkRecord.scan(journal.fold("r1")).orElseThrow();
        assertTrue(scan.closed(), "closed in the journal: " + journal.fold("r1"));
        assertFalse(scan.ended(), "a timer firing now finds nothing to drive on");
    }

    @Test
    void aRestoreFindingTheRunDrivenHereAlreadyTakesNoLeaseAndStartsNothing() throws Exception {
        var claims = new CopyOnWriteArrayList<String>();
        var journal = new ForwardingJournal(new InMemoryEffectJournal()) {
            @Override
            public boolean claimLease(String runId, String owner, Duration ttl) {
                claims.add(runId);
                return super.claimLease(runId, owner, ttl);
            }

            @Override
            public boolean listsPendingSteps() {
                return true;
            }

            @Override
            public PendingPage pendingSteps(EffectKind kind, int limit, PendingCursor after) {
                return new PendingPage(List.of(), null);
            }
        };
        var step = parked(journal, "r1", Instant.now().plus(Duration.ofHours(1)));
        journal.commit("r1", step, "{\"outcome\":\"GIVEN\",\"answer\":\"ship\"}");
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        runs.install(spine(journal));
        var timers = new RecordingTimers();
        runs.installParkTimers(timers);
        var driver = new LiveDriver();
        runs.registerParkDriver(PATH, driver);

        timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), 0));

        // Held to restore, armed soon, then handed back and armed again once the drive went nowhere.
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while ((timers.calls.stream().filter("arm:r1"::equals).count() < 2 || runs.parkedRuns().holds("r1"))
                && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(timers.armed.containsKey("r1"), "its timer looks again later: " + timers.calls);
        assertTrue(driver.drives.isEmpty(), "nothing was started over the live drive");
        assertTrue(claims.isEmpty(), "the live drive's lease was neither claimed nor given back: " + claims);
        assertFalse(runs.parkedRuns().holds("r1"), "the restore's hold is given back");
    }

    @Test
    void aRestoreFindingTheRunDrivenHereAlreadyLeavesTheHoldOfTheLiveDriveParkingItAgain() throws Exception {
        var journal = new ForwardingJournal(new InMemoryEffectJournal()) {
            @Override
            public boolean listsPendingSteps() {
                return true;
            }

            @Override
            public PendingPage pendingSteps(EffectKind kind, int limit, PendingCursor after) {
                return new PendingPage(List.of(), null);
            }
        };
        var step = parked(journal, "r1", Instant.now().plus(Duration.ofHours(1)));
        journal.commit("r1", step, "{\"outcome\":\"GIVEN\",\"answer\":\"ship\"}");
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        runs.install(spine(journal));
        var timers = new RecordingTimers();
        runs.installParkTimers(timers);
        // The live drive parks the run again (RESTORING becomes PARKING) while the restore looks.
        var driver = new LiveDriver() {
            @Override
            public boolean drivenElsewhere(String runId, boolean restore) {
                assertTrue(runs.parkedRuns().reenter(runId), "held to restore");
                return true;
            }
        };
        runs.registerParkDriver(PATH, driver);

        timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), 0));

        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (timers.calls.stream().filter("arm:r1"::equals).count() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        Thread.sleep(50);
        assertEquals(ParkedRuns.State.PARKING, runs.parkedRuns().state("r1").orElse(null),
                "the hold of the drive parking the run again stays: " + timers.calls);
        assertTrue(driver.drives.isEmpty());
    }

    @Test
    void aRestoreThatCannotStartLeavesTheHoldOfALiveDriveParkingTheRunAgain() throws Exception {
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        var journal = new ForwardingJournal(new InMemoryEffectJournal()) {
            @Override
            public boolean claimLease(String runId, String owner, Duration ttl) {
                // A live drive holds the run's lease, and parks it again meanwhile.
                runs.parkedRuns().reenter(runId);
                return false;
            }

            @Override
            public boolean listsPendingSteps() {
                return true;
            }

            @Override
            public PendingPage pendingSteps(EffectKind kind, int limit, PendingCursor after) {
                return new PendingPage(List.of(), null);
            }
        };
        var step = parked(journal, "r1", Instant.now().plus(Duration.ofHours(1)));
        journal.commit("r1", step, "{\"outcome\":\"GIVEN\",\"answer\":\"ship\"}");
        runs.install(spine(journal));
        var timers = new RecordingTimers();
        runs.installParkTimers(timers);
        var driver = new LiveDriver() {
            @Override
            public boolean drivenElsewhere(String runId, boolean restore) {
                return false;
            }
        };
        runs.registerParkDriver(PATH, driver);

        timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), 0));

        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (timers.calls.stream().filter("arm:r1"::equals).count() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        Thread.sleep(50);
        assertEquals(ParkedRuns.State.PARKING, runs.parkedRuns().state("r1").orElse(null),
                "the hold of the drive parking the run again stays: " + timers.calls);
        assertTrue(driver.drives.isEmpty());
    }

    @Test
    void aHeldRunThatEndedBeforeItWasGivenUpIsLetGoWithNothingRecorded() throws Exception {
        var terminal = new CopyOnWriteArrayList<EffectStatus>();
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var closedKey = new java.util.concurrent.atomic.AtomicReference<String>();
        var longAgo = Instant.now().minus(ParkWakes.GIVE_UP_AFTER).minus(Duration.ofHours(1));
        var journal = new ForwardingJournal(new InMemoryEffectJournal()) {
            @Override
            public List<EffectRecord> fold(String runId) {
                var records = super.fold(runId);
                if (reads.getAndIncrement() > 0) {
                    return records;
                }
                // The first read is from before the run ended: its park not closed, its deadline long past.
                return records.stream().map(r -> {
                    if (r.idempotencyKey().equals(closedKey.get())) {
                        return new EffectRecord(r.runId(), r.seq(), r.kind(), r.idempotencyKey(), EffectStatus.FAILED,
                                r.requestDigest(), r.resultPayload(), r.recordedAt());
                    }
                    if (r.resultPayload() != null && r.resultPayload().contains("\"deadline\"")) {
                        return new EffectRecord(r.runId(), r.seq(), r.kind(), r.idempotencyKey(), r.status(),
                                r.requestDigest(), new ParkRecord("hin_000000000000000000000001", longAgo).encode(),
                                r.recordedAt());
                    }
                    return r;
                }).toList();
            }

            @Override
            public void markTerminal(String runId, EffectStatus status) {
                terminal.add(status);
                super.markTerminal(runId, status);
            }
        };
        var spine = spine(journal);
        var step = parked(journal, "r1", Instant.now().plus(Duration.ofHours(1)));
        journal.commit("r1", step, "{\"outcome\":\"GIVEN\",\"answer\":\"ship\"}");
        closedKey.set(EffectKeys.humanInputParkClosed(step));
        assertTrue(spine.closePark("r1"), "the run ended");
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        runs.install(spine);
        var timers = new RecordingTimers();
        runs.installParkTimers(timers);
        timers.armed.put("r1", new ParkTimers.Armed("r1", PATH, Instant.now(), 0));
        assertTrue(runs.parkedRuns().hold("r1", ParkedRuns.State.PARKED, PATH, null, null, null));
        reads.set(0);

        // No endpoint here: the fire backs off, finds the run a day past its deadline, its timer
        // firing in vain for a day, and gives it up.
        timers.handler.accept(new ParkTimers.Armed("r1", PATH, Instant.now(), GIVE_UP_FIRES));

        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (runs.parkedRuns().holds("r1") && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertFalse(runs.parkedRuns().holds("r1"), "the hold of a run that ended is let go");
        assertTrue(timers.calls.contains("cancel:r1"), "its timer goes: " + timers.calls);
        assertTrue(terminal.isEmpty(), "nothing is recorded over the end it had: " + terminal);
    }

    @Test
    void theWakesOfAnApplicationWithNoSpineOfItsOwnLeaveTheProcessDefaultAlone() {
        var journal = new InMemoryEffectJournal();
        parked(journal, "r1", Instant.now().plus(Duration.ofHours(1)));
        DurableRunSpineHolder.install(spine(journal));
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());

        assertEquals(ParkWakes.CancelOutcome.NOT_PARKED, runs.parkWakes().cancel("r1"));
        assertTrue(ParkRecord.scan(journal.fold("r1")).orElseThrow().open(),
                "another application's parked run is untouched");
    }

    @Test
    void anAnswerBeingRecordedWhileTheRunParksKeepsThePark() {
        var parked = new ParkedRuns(4);
        assertTrue(parked.reserve("r1", PATH, null));
        assertTrue(parked.settleParking("r1"));
        assertFalse(parked.settleParking("r1"), "one answer is recorded at a time");
        assertFalse(parked.release("r1"), "the park is not undone under an answer being recorded");
        assertEquals(ParkedRuns.State.PARKING, parked.state("r1").orElseThrow());
        assertTrue(parked.settledParking("r1", false));
        assertTrue(parked.release("r1"), "undone once the answer was refused");
        assertFalse(parked.holds("r1"));
    }

    @Test
    void onlyThisPackageMovesARunHeldHere() throws Exception {
        for (var name : List.of("hold", "transition", "finish", "finishIf", "requestWake", "settleParking", "settledParking")) {
            for (var method : ParkedRuns.class.getDeclaredMethods()) {
                if (method.getName().equals(name)) {
                    assertFalse(Modifier.isPublic(method.getModifiers()), name + " is not public");
                }
            }
        }
    }

    private static final class RecordingTimers implements ParkTimers {
        final ConcurrentHashMap<String, Armed> armed = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile Consumer<Armed> handler;

        @Override
        public void arm(String runId, String endpointPath, Instant fireAt) {
            calls.add("arm:" + runId);
            armed.put(runId, new Armed(runId, endpointPath, fireAt, 0));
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

    /** An endpoint that drives every run itself already. */
    private static class LiveDriver implements ParkDriver {
        final List<String> drives = new CopyOnWriteArrayList<>();

        @Override
        public boolean drive(DurableRunContext context, EffectRecord.PromptSeed seed, String requestId,
                             boolean restore, Consumer<DriveEnd> ended) {
            drives.add(context.runId());
            return false;
        }

        @Override
        public boolean drivenElsewhere(String runId, boolean restore) {
            return true;
        }

        @Override
        public void forget(String runId) {
        }
    }
}
