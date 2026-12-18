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

import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRunConfig;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.ParkDriver;
import org.atmosphere.ai.resume.ParkRecord;
import org.atmosphere.checkpoint.CheckpointCipher;
import org.atmosphere.checkpoint.DurableParkTimers;
import org.atmosphere.checkpoint.DurableTimerService;
import org.atmosphere.checkpoint.SqliteDurableTimerStore;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run parked by node A is found and driven by node B, each node an
 * application of its own with its own {@link PostgresEffectJournal} over one
 * database and its own park timers: what the SQLite journal does across a
 * restart of one node ({@code ParkRestoreSqliteTest}), the PostgreSQL journal
 * does across nodes. Node A drives the run, records its question and the
 * park, and gives its lease back, as a run that parks does; node B's reconcile
 * pass pages the shared journal's pending human-input steps, arms the
 * question's timer in its own timer store and drives the run's body again. An
 * answer node A recorded before it was lost is found among the committed
 * human-input steps, and node B drives the run on.
 */
class PostgresParkRedriveTest {

    private static final String PATH = "/ai/chat";
    private static final String USER = "alice";

    private static DataSource dataSource;

    @TempDir
    Path dir;

    private String prefix;

    @BeforeAll
    static void database() {
        dataSource = PostgresTestDatabase.dataSource();
    }

    @BeforeEach
    void freshTables() {
        prefix = PostgresTestDatabase.freshPrefix();
    }

    private PostgresEffectJournal journal() {
        return new PostgresEffectJournal(dataSource, prefix, 100, 100, Clock.systemUTC(), CheckpointCipher.NONE);
    }

    /** A driver that records each drive and ends it as the run's body would: completed. */
    private static final class RecordingDriver implements ParkDriver {
        final List<String> drives = new CopyOnWriteArrayList<>();
        final DurableRunSpine spine;

        RecordingDriver(DurableRunSpine spine) {
            this.spine = spine;
        }

        @Override
        public boolean drive(DurableRunContext context, EffectRecord.PromptSeed seed, String requestId,
                             boolean restore, Consumer<DriveEnd> ended) {
            drives.add(context.runId() + (restore ? ":restore" : ":wake") + "@" + context.owner());
            spine.completeDrive(context, true);
            ended.accept(DriveEnd.COMPLETED);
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

    /**
     * Node A drives {@code runId}: claims its lease, records its prompt, asks
     * its question and parks on it, then gives the lease back.
     *
     * @return the question's step key
     */
    private static String parkedByNodeA(PostgresEffectJournal journalA, String runId, Instant deadline) {
        var spineA = new DurableRunSpine(journalA, new DurableRunConfig(true, Duration.ofMinutes(1), true), "node-a");
        try {
            return park(journalA, spineA, runId, deadline);
        } finally {
            spineA.close();
        }
    }

    /**
     * A node drives {@code runId} on {@code spine}: claims its lease, records
     * its prompt, asks its question and parks on it, recording itself as the
     * node that parked it, then gives the lease back.
     *
     * @return the question's step key
     */
    private static String park(PostgresEffectJournal journal, DurableRunSpine spine, String runId,
                               Instant deadline) {
        var context = spine.beginDrive(runId, USER, PATH).orElseThrow();
        assertTrue(spine.recordPromptInput(context,
                new EffectRecord.PromptSeed("order", "conn-1", "conv-1", USER, PATH, null, null)));
        var step = EffectKeys.humanInput(runId, "confirm", USER, 0);
        journal.appendPending(runId, EffectKind.HUMAN_INPUT, step, "question");
        var park = EffectKeys.humanInputPark(step);
        journal.appendPending(runId, EffectKind.HUMAN_INPUT, park, "park");
        journal.commit(runId, park,
                new ParkRecord("hin_000000000000000000000001", deadline, context.owner()).encode());
        spine.releaseDrive(context);
        return step;
    }

    /** Reconcile passes on {@code runs}, long enough for a restore one started to reach the driver. */
    private static void reconcile(DurableRuns runs) throws InterruptedException {
        for (var i = 0; i < 5; i++) {
            runs.parkWakes().reconcile();
            Thread.sleep(50);
        }
    }

    /** Reconcile passes on {@code runs} until {@code condition} holds. */
    private static void reconcileUntil(DurableRuns runs, BooleanSupplier condition, String what)
            throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for: " + what);
            }
            runs.parkWakes().reconcile();
            Thread.sleep(20);
        }
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for: " + what);
            }
            Thread.sleep(10);
        }
    }

    @Test
    void aRunParkedByNodeAIsArmedAndDrivenByNodeB() throws Exception {
        parkedByNodeA(journal(), "run-1", Instant.now().plus(Duration.ofHours(1)));

        var runsB = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        var journalB = journal();
        try (var store = new SqliteDurableTimerStore(dir.resolve("node-b-timers.db"));
             var service = new DurableTimerService(store, Duration.ofSeconds(1), Clock.systemUTC())) {
            var spineB = new DurableRunSpine(journalB, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                    "node-b");
            runsB.install(spineB);
            var timers = new DurableParkTimers(service);
            runsB.installParkTimers(timers);
            var driver = new RecordingDriver(spineB);
            runsB.registerParkDriver(PATH, driver);
            try {
                await(() -> driver.drives.contains("run-1:restore@node-b"), "node B drives the run");
                await(() -> runsB.parkedRuns().count() == 0, "its drive ended");
                assertEquals(List.of("run-1:restore@node-b"), driver.drives);
                assertTrue(journalB.claimLease("run-1", "node-c", Duration.ofMinutes(1)),
                        "node B gave the run's lease back when its drive ended");
                assertEquals(0, runsB.parkWakes().reconcile(), "nothing left to restore");
            } finally {
                runsB.removeParkDriver(PATH, driver);
                runsB.uninstallParkTimers(timers);
                runsB.uninstall(spineB);
                spineB.close();
            }
        }
    }

    @Test
    void aRunParkedByALiveNodeIsLeftToItUntilThatNodeShutsDown() throws Exception {
        var runsA = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        var journalA = journal();
        var runsB = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        var journalB = journal();
        try (var storeA = new SqliteDurableTimerStore(dir.resolve("node-a-timers.db"));
             var serviceA = new DurableTimerService(storeA, Duration.ofSeconds(1), Clock.systemUTC());
             var storeB = new SqliteDurableTimerStore(dir.resolve("node-b-timers.db"));
             var serviceB = new DurableTimerService(storeB, Duration.ofSeconds(1), Clock.systemUTC())) {
            // Node A runs, its park timers announcing it in the shared journal, and parks a run.
            var spineA = new DurableRunSpine(journalA, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                    "node-a");
            runsA.install(spineA);
            var timersA = new DurableParkTimers(serviceA);
            runsA.installParkTimers(timersA);
            park(journalA, spineA, "run-3", Instant.now().plus(Duration.ofHours(1)));
            // A control run, parked by a node that is gone.
            parkedByNodeA(journal(), "run-orphan", Instant.now().plus(Duration.ofHours(1)));
            var orphan = ParkRecord.scan(journalA.fold("run-orphan")).orElseThrow().record();
            journalA.commit("run-orphan", EffectKeys.humanInputPark(EffectKeys.humanInput("run-orphan", "confirm",
                    USER, 0)), orphan.withOwner("node-gone").encode());

            var spineB = new DurableRunSpine(journalB, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                    "node-b");
            runsB.install(spineB);
            var timersB = new DurableParkTimers(serviceB);
            runsB.installParkTimers(timersB);
            var driver = new RecordingDriver(spineB);
            runsB.registerParkDriver(PATH, driver);
            try {
                assertTrue(journalB.isNodeAlive("node-a"), "node A is alive in the shared journal");
                reconcileUntil(runsB, () -> driver.drives.contains("run-orphan:restore@node-b"),
                        "node B restores the run of the node that is gone");
                reconcile(runsB);
                assertEquals(List.of("run-orphan:restore@node-b"), driver.drives,
                        "node B does not drive the run node A parked and is alive to wake");
                assertFalse(runsB.parkedRuns().holds("run-3"), "nor hold it");
                assertTrue(journalB.claimLease("run-3", "probe", Duration.ofMillis(1)),
                        "nor took its lease");

                // Node A shuts down: its presence is withdrawn, node B takes the run over.
                assertTrue(runsA.uninstallParkTimers(timersA));
                runsA.uninstall(spineA);
                spineA.close();
                assertFalse(journalB.isNodeAlive("node-a"), "node A withdrew as it shut down");
                Thread.sleep(5);
                reconcileUntil(runsB, () -> driver.drives.contains("run-3:restore@node-b"),
                        "node B restores node A's run once node A is gone");
                assertEquals(1, driver.drives.stream().filter("run-3:restore@node-b"::equals).count(),
                        driver.drives.toString());
            } finally {
                runsA.uninstallParkTimers(timersA);
                runsB.removeParkDriver(PATH, driver);
                runsB.uninstallParkTimers(timersB);
                runsB.uninstall(spineB);
                spineB.close();
            }
        }
    }

    /** A clock a test moves forward: node B's view of time, by which node A's presence expires. */
    private static final class MovableClock extends Clock {
        private volatile Duration offset = Duration.ZERO;

        void advance(Duration by) {
            offset = offset.plus(by);
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.now().plus(offset);
        }
    }

    @Test
    void aRunParkedByANodeThatStoppedRenewingIsRestoredOnceItsPresenceExpired() throws Exception {
        var journalA = journal();
        // Node A announced itself and parked a run, then crashed: nothing renews its presence.
        journalA.announceNode("node-a", Duration.ofMinutes(1));
        parkedByNodeA(journalA, "run-4", Instant.now().plus(Duration.ofHours(1)));

        var runsB = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        var clockB = new MovableClock();
        var journalB = new PostgresEffectJournal(dataSource, prefix, 100, 100, clockB, CheckpointCipher.NONE);
        try (var store = new SqliteDurableTimerStore(dir.resolve("node-b-timers.db"));
             var service = new DurableTimerService(store, Duration.ofSeconds(1), Clock.systemUTC())) {
            var spineB = new DurableRunSpine(journalB, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                    "node-b");
            runsB.install(spineB);
            var timers = new DurableParkTimers(service);
            runsB.installParkTimers(timers);
            var driver = new RecordingDriver(spineB);
            runsB.registerParkDriver(PATH, driver);
            try {
                assertTrue(journalB.isNodeAlive("node-a"));
                reconcile(runsB);
                assertEquals(List.of(), driver.drives, "not driven while node A's presence lasts");
                assertFalse(runsB.parkedRuns().holds("run-4"));

                clockB.advance(Duration.ofMinutes(2));
                assertFalse(journalB.isNodeAlive("node-a"), "node A's presence expired");
                reconcileUntil(runsB, () -> driver.drives.contains("run-4:restore@node-b"),
                        "node B restores the run once node A's presence expired");
                assertEquals(List.of("run-4:restore@node-b"), driver.drives);
            } finally {
                runsB.removeParkDriver(PATH, driver);
                runsB.uninstallParkTimers(timers);
                runsB.uninstall(spineB);
                spineB.close();
            }
        }
    }

    @Test
    void anAnswerNodeARecordedBeforeItWasLostIsDrivenOnByNodeB() throws Exception {
        var journalA = journal();
        var step = parkedByNodeA(journalA, "run-2", Instant.now().plus(Duration.ofHours(1)));
        // Answered on node A, which was lost before it woke the run, its timer with it.
        assertTrue(journalA.commitIfPending("run-2", step,
                HumanInputs.recordedAnswer(new HumanAnswer.Given<>("ship", USER))));

        var runsB = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        var journalB = journal();
        try (var store = new SqliteDurableTimerStore(dir.resolve("node-b-timers.db"));
             var service = new DurableTimerService(store, Duration.ofSeconds(1), Clock.systemUTC())) {
            // retainOnSuccess: the test reads the closed park once the run finished.
            var spineB = new DurableRunSpine(journalB, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                    "node-b");
            runsB.install(spineB);
            var timers = new DurableParkTimers(service);
            runsB.installParkTimers(timers);
            var driver = new RecordingDriver(spineB);
            runsB.registerParkDriver(PATH, driver);
            try {
                await(() -> driver.drives.contains("run-2:restore@node-b"), "node B drives the run on");
                await(() -> runsB.parkedRuns().count() == 0, "its drive ended");
                assertEquals(HumanInputs.recordedAnswer(new HumanAnswer.Given<>("ship", USER)),
                        journalB.lookupCommitted("run-2", step).orElseThrow().resultPayload(),
                        "node A's answer is the one the run goes on with");
                assertTrue(ParkRecord.scan(journalB.fold("run-2")).orElseThrow().closed(), "its park is closed");
                assertEquals(0, runsB.parkWakes().reconcile(), "nothing left to drive on");
                assertEquals(List.of("run-2:restore@node-b"), driver.drives);
            } finally {
                runsB.removeParkDriver(PATH, driver);
                runsB.uninstallParkTimers(timers);
                runsB.uninstall(spineB);
                spineB.close();
            }
        }
    }
}
