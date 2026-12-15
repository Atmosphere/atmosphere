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
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.ParkTimers;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The park timers over the durable timer service: one timer per run, kept
 * across a restart, routed to the installed handler, and never lost to a fire
 * that comes before a handler or whose handler fails.
 */
class DurableParkTimersTest {

    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final Clock FIXED = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path dir;

    @Test
    void runsCanParkOverTheBundledSqliteJournalWithTheseTimers() {
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        try (var journal = new SqliteEffectJournal(dir.resolve("runs.db"));
             var store = new SqliteDurableTimerStore(dir.resolve("park-timers.db"))) {
            var service = new DurableTimerService(store, Duration.ofSeconds(1), FIXED);
            try {
                runs.install(new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMinutes(1), true),
                        "node"));
                assertFalse(runs.parkingAvailable(), "no park timers installed");
                var timers = new DurableParkTimers(service, FIXED);
                runs.installParkTimers(timers);
                assertFalse(runs.parkingAvailable(), "installed before the service started: its timers cannot fire");
                service.start();
                assertTrue(runs.parkingAvailable(),
                        "the bundled journal survives a restart, lists pending steps and commits atomically");
                service.close();
                assertFalse(runs.parkingAvailable(), "the service closed: its timers fire no more");
                assertTrue(runs.uninstallParkTimers(timers));
                assertFalse(runs.parkingAvailable());
            } finally {
                service.close();
            }
        }
    }

    @Test
    void aSecondParkTimersOverTheSameServiceIsRefusedAndTheFirstKeepsItsFires() {
        try (var store = new SqliteDurableTimerStore(dir.resolve("shared.db"));
             var service = new DurableTimerService(store, Duration.ofSeconds(1), FIXED)) {
            var first = new DurableParkTimers(service, FIXED);
            List<ParkTimers.Armed> fired = new CopyOnWriteArrayList<>();
            first.onFire(fired::add);

            var refused = assertThrows(IllegalStateException.class, () -> new DurableParkTimers(service, FIXED));
            assertTrue(refused.getMessage().contains(ParkTimers.KIND), refused.getMessage());

            first.arm("run-1", "/ai/chat", NOW.minusSeconds(1));
            assertEquals(1, service.poll());
            assertEquals(List.of(new ParkTimers.Armed("run-1", "/ai/chat", NOW.minusSeconds(1), 0)), fired,
                    "the first application's timer still fires to it");
        }
    }

    @Test
    void anArmedTimerSurvivesARestartAndFiresToTheHandler() {
        var path = dir.resolve("timers.db");
        try (var store = new SqliteDurableTimerStore(path);
             var service = new DurableTimerService(store, Duration.ofSeconds(1), FIXED)) {
            var timers = new DurableParkTimers(service, FIXED);
            timers.arm("run-1", "/ai/chat", NOW.minusSeconds(1));
            timers.arm("run-1", "/ai/chat", NOW.plusSeconds(3600));
            assertEquals(1, store.all().size(), "one timer per run: arming again replaces it");
            assertEquals(0, service.poll(), "not due yet");
            timers.arm("run-1", "/ai/chat", NOW.minusSeconds(1));
        }
        try (var store = new SqliteDurableTimerStore(path);
             var service = new DurableTimerService(store, Duration.ofSeconds(1), FIXED)) {
            var timers = new DurableParkTimers(service, FIXED);
            List<ParkTimers.Armed> fired = new CopyOnWriteArrayList<>();
            timers.onFire(fired::add);
            assertEquals(1, service.poll(), "the timer armed before the restart fires after it");
            assertEquals(List.of(new ParkTimers.Armed("run-1", "/ai/chat", NOW.minusSeconds(1), 0)), fired);
            assertTrue(store.all().isEmpty());
        }
    }

    @Test
    void aFireBeforeAHandlerIsArmedAgainNotLost() {
        var store = new InMemoryDurableTimerStore();
        try (var service = new DurableTimerService(store, Duration.ofSeconds(1), FIXED)) {
            var timers = new DurableParkTimers(service, FIXED);
            timers.arm("run-2", "/ai/chat", NOW.minusSeconds(1));
            assertEquals(1, service.poll());
            var again = store.all();
            assertEquals(1, again.size(), "armed again");
            assertEquals(NOW.plus(DurableParkTimers.UNHANDLED_REARM), again.get(0).fireAt());
            assertEquals(ParkTimers.timerId("run-2"), again.get(0).id());
        }
    }

    @Test
    void aHandlerThatFailsIsTriedAgainAndARearmCountsItsAttempt() {
        var store = new InMemoryDurableTimerStore();
        try (var service = new DurableTimerService(store, Duration.ofSeconds(1), FIXED)) {
            var timers = new DurableParkTimers(service, FIXED);
            timers.onFire(armed -> {
                throw new IllegalStateException("no endpoint yet");
            });
            timers.arm("run-3", "/ai/chat", NOW.minusSeconds(1));
            assertEquals(1, service.poll());
            assertEquals(1, store.all().size(), "armed again after the failure");

            List<ParkTimers.Armed> fired = new CopyOnWriteArrayList<>();
            timers.onFire(fired::add);
            timers.rearm(new ParkTimers.Armed("run-3", "/ai/chat", NOW, 2), NOW.minusSeconds(1));
            assertEquals(1, service.poll());
            assertEquals(3, fired.get(0).attempt());
        }
    }

    @Test
    void cancellingRemovesTheTimerAndAnUnreadablePayloadIsDropped() {
        var store = new InMemoryDurableTimerStore();
        try (var service = new DurableTimerService(store, Duration.ofSeconds(1), FIXED)) {
            var timers = new DurableParkTimers(service, FIXED);
            timers.arm("run-4", "/ai/chat", NOW.plusSeconds(60));
            assertTrue(timers.cancel("run-4"));
            assertFalse(timers.cancel("run-4"));

            service.schedule(new DurableTimer("human-input-park/bad", NOW.minusSeconds(1), ParkTimers.KIND,
                    java.util.Map.of("attempt", "x")));
            assertEquals(1, service.poll());
            assertTrue(store.all().isEmpty(), "a timer that cannot be read is not armed again");
        }
    }
}
