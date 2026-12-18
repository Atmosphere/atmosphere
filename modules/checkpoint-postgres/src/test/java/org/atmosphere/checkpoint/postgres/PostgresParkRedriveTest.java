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
            var context = spineA.beginDrive(runId, USER, PATH).orElseThrow();
            assertTrue(spineA.recordPromptInput(context,
                    new EffectRecord.PromptSeed("order", "conn-1", "conv-1", USER, PATH, null, null)));
            var step = EffectKeys.humanInput(runId, "confirm", USER, 0);
            journalA.appendPending(runId, EffectKind.HUMAN_INPUT, step, "question");
            var park = EffectKeys.humanInputPark(step);
            journalA.appendPending(runId, EffectKind.HUMAN_INPUT, park, "park");
            journalA.commit(runId, park, new ParkRecord("hin_000000000000000000000001", deadline).encode());
            spineA.releaseDrive(context);
            return step;
        } finally {
            spineA.close();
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
