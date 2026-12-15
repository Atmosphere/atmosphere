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

import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRunConfig;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.ParkDriver;
import org.atmosphere.ai.resume.ParkRecord;
import org.atmosphere.ai.resume.ParkTimers;
import org.atmosphere.ai.resume.PromptSeeds;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run parked over the bundled SQLite journal, found again after a restart:
 * the application's reconcile pages the journal's pending human-input steps,
 * arms the question's timer in the SQLite timer store and drives the run's body
 * again; a question whose deadline passed meanwhile is expired by its timer,
 * the expiry committed to the SQLite journal before the run is driven on; a
 * question answered before the node was lost, its timer lost too, is found
 * among the journal's committed human-input steps and the run driven on. A
 * node down for more than a day gives none of them up: the run was not tried
 * meanwhile, so its answer drives it on and its question expires.
 */
class ParkRestoreSqliteTest {

    private static final String PATH = "/ai/chat";

    @TempDir
    Path dir;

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
            drives.add(context.runId() + (restore ? ":restore" : ":wake"));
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

    /** What a node that parked {@code runId} on a question left in the journal. */
    private static String parkedBefore(SqliteEffectJournal journal, String runId, Instant deadline) {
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

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for: " + what);
            }
            Thread.sleep(10);
        }
    }

    @Test
    void aRunParkedBeforeARestartIsArmedAgainAndDrivenFromTheSqliteJournal() throws Exception {
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        try (var journal = new SqliteEffectJournal(dir.resolve("runs.db"));
             var store = new SqliteDurableTimerStore(dir.resolve("park-timers.db"));
             var service = new DurableTimerService(store, Duration.ofSeconds(1), Clock.systemUTC())) {
            var deadline = Instant.now().plus(Duration.ofHours(1));
            parkedBefore(journal, "run-1", deadline);
            var spine = new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                    "node-b");
            runs.install(spine);
            var timers = new DurableParkTimers(service);
            runs.installParkTimers(timers);
            var driver = new RecordingDriver(spine);
            runs.registerParkDriver(PATH, driver);
            try {
                await(() -> driver.drives.contains("run-1:restore"), "the run is driven again");
                await(() -> runs.parkedRuns().count() == 0, "its drive ended");
                assertEquals(1, driver.drives.size(), driver.drives.toString());
                assertEquals(0, runs.parkWakes().reconcile(), "nothing left to restore");
            } finally {
                runs.removeParkDriver(PATH, driver);
                runs.uninstallParkTimers(timers);
                runs.uninstall(spine);
            }
        }
    }

    @Test
    void aQuestionPastItsDeadlineIsExpiredInTheSqliteJournalByItsTimer() throws Exception {
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        try (var journal = new SqliteEffectJournal(dir.resolve("runs.db"));
             var store = new SqliteDurableTimerStore(dir.resolve("park-timers.db"));
             var service = new DurableTimerService(store, Duration.ofSeconds(1), Clock.systemUTC())) {
            var deadline = Instant.now().minus(Duration.ofMinutes(1));
            var step = parkedBefore(journal, "run-2", deadline);
            var spine = new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                    "node-b");
            runs.install(spine);
            var timers = new DurableParkTimers(service);
            runs.installParkTimers(timers);
            var driver = new RecordingDriver(spine);
            runs.registerParkDriver(PATH, driver);
            try {
                await(() -> store.all().size() == 1, "its timer is armed in the SQLite store");
                assertTrue(driver.drives.isEmpty(), "a question past its deadline is not asked again");

                service.start();

                await(() -> driver.drives.contains("run-2:restore"), "the run is driven on after its expiry");
                var answer = journal.lookupCommitted("run-2", step).orElseThrow();
                assertEquals(EffectStatus.COMMITTED, answer.status());
                assertEquals(HumanInputs.recordedAnswer(new HumanAnswer.Expired<>(deadline)), answer.resultPayload(),
                        "expired at the question's own deadline");
                await(() -> runs.parkedRuns().count() == 0, "its drive ended");
            } finally {
                runs.removeParkDriver(PATH, driver);
                runs.uninstallParkTimers(timers);
                runs.uninstall(spine);
            }
        }
    }

    @Test
    void aRunWhoseAnswerWasCommittedButWhoseTimerWasLostIsDrivenOnFromTheSqliteJournal() throws Exception {
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        try (var journal = new SqliteEffectJournal(dir.resolve("runs.db"));
             var store = new SqliteDurableTimerStore(dir.resolve("park-timers.db"));
             var service = new DurableTimerService(store, Duration.ofSeconds(1), Clock.systemUTC())) {
            // Answered, then the node was lost before it woke the run, its timer with it.
            var step = parkedBefore(journal, "run-3", Instant.now().plus(Duration.ofHours(1)));
            assertTrue(journal.commitIfPending("run-3", step,
                    HumanInputs.recordedAnswer(new HumanAnswer.Given<>("ship", "alice"))));
            assertTrue(store.all().isEmpty());
            var spine = new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                    "node-b");
            runs.install(spine);
            var timers = new DurableParkTimers(service);
            runs.installParkTimers(timers);
            var driver = new RecordingDriver(spine);
            runs.registerParkDriver(PATH, driver);
            try {
                await(() -> driver.drives.contains("run-3:restore"), "the reconcile pass drives the run on");
                await(() -> runs.parkedRuns().count() == 0, "its drive ended");
                assertTrue(ParkRecord.scan(journal.fold("run-3")).orElseThrow().closed(), "its park is closed");
                assertEquals(0, runs.parkWakes().reconcile(), "nothing left to drive on");
                assertEquals(List.of("run-3:restore"), driver.drives);
            } finally {
                runs.removeParkDriver(PATH, driver);
                runs.uninstallParkTimers(timers);
                runs.uninstall(spine);
            }
        }
    }

    /**
     * A question whose deadline passed more than a day ago, its node down
     * since: the first poll of its timer, persisted by the lost node, fires
     * with its endpoint deployed already or deployed only after that poll.
     */
    private void aQuestionPastADayLongOutageExpires(boolean deployedFirst) throws Exception {
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        try (var journal = new SqliteEffectJournal(dir.resolve("runs.db"));
             var store = new SqliteDurableTimerStore(dir.resolve("park-timers.db"));
             var service = new DurableTimerService(store, Duration.ofMillis(200), Clock.systemUTC())) {
            var deadline = Instant.now().minus(Duration.ofHours(25));
            var step = parkedBefore(journal, "run-4", deadline);
            store.save(new DurableTimer(ParkTimers.timerId("run-4"), deadline, ParkTimers.KIND,
                    Map.of("runId", "run-4", "endpointPath", PATH, "attempt", "0")));
            var spine = new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                    "node-b");
            runs.install(spine);
            var timers = new DurableParkTimers(service);
            runs.installParkTimers(timers);
            var driver = new RecordingDriver(spine);
            if (deployedFirst) {
                runs.registerParkDriver(PATH, driver);
            }
            service.start();
            try {
                if (!deployedFirst) {
                    // The first poll fires the timer with no endpoint to wake the run: it backs off.
                    await(() -> store.all().stream().anyMatch(t -> "1".equals(t.payload().get("attempt"))),
                            "the timer backs off: " + store.all());
                    runs.registerParkDriver(PATH, driver);
                }
                await(() -> driver.drives.contains("run-4:restore"), "the run is driven on with its expiry");
                var record = journal.fold("run-4").stream().filter(e -> e.idempotencyKey().equals(step))
                        .findFirst().orElseThrow();
                assertEquals(EffectStatus.COMMITTED, record.status(), "expired, not given up: " + record);
                assertEquals(HumanInputs.recordedAnswer(new HumanAnswer.Expired<>(deadline)), record.resultPayload(),
                        "expired at the question's own deadline");
                await(() -> runs.parkedRuns().count() == 0, "its drive ended");
                assertEquals(List.of("run-4:restore"), driver.drives);
            } finally {
                runs.removeParkDriver(PATH, driver);
                runs.uninstallParkTimers(timers);
                runs.uninstall(spine);
            }
        }
    }

    @Test
    void aQuestionPastADayLongOutageExpiresWithItsEndpointDeployedBeforeTheFirstPoll() throws Exception {
        aQuestionPastADayLongOutageExpires(true);
    }

    @Test
    void aQuestionPastADayLongOutageExpiresWithItsEndpointDeployedAfterTheFirstPoll() throws Exception {
        aQuestionPastADayLongOutageExpires(false);
    }

    @Test
    void anAnswerRecordedBeforeADayLongOutageDrivesTheRunOn() throws Exception {
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        try (var journal = new SqliteEffectJournal(dir.resolve("runs.db"));
             var store = new SqliteDurableTimerStore(dir.resolve("park-timers.db"));
             var service = new DurableTimerService(store, Duration.ofMillis(200), Clock.systemUTC())) {
            // Answered in time, then the node went down, its timer lost, for more than a day.
            var step = parkedBefore(journal, "run-5", Instant.now().minus(Duration.ofHours(25)));
            assertTrue(journal.commitIfPending("run-5", step,
                    HumanInputs.recordedAnswer(new HumanAnswer.Given<>("ship", "alice"))));
            var spine = new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                    "node-b");
            runs.install(spine);
            var timers = new DurableParkTimers(service);
            runs.installParkTimers(timers);
            var driver = new RecordingDriver(spine);
            runs.registerParkDriver(PATH, driver);
            try {
                await(() -> driver.drives.contains("run-5:restore"), "the recorded answer drives the run on");
                await(() -> runs.parkedRuns().count() == 0, "its drive ended");
                var answer = journal.lookupCommitted("run-5", step).orElseThrow();
                assertEquals(HumanInputs.recordedAnswer(new HumanAnswer.Given<>("ship", "alice")),
                        answer.resultPayload());
                assertTrue(ParkRecord.scan(journal.fold("run-5")).orElseThrow().closed(), "its park is closed");
                assertEquals(List.of("run-5:restore"), driver.drives);
            } finally {
                runs.removeParkDriver(PATH, driver);
                runs.uninstallParkTimers(timers);
                runs.uninstall(spine);
            }
        }
    }
}
