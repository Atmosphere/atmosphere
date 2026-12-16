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
package org.atmosphere.integrationtests.ai;

import org.atmosphere.ai.resume.DurableRunConfig;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.checkpoint.DurableParkTimers;
import org.atmosphere.checkpoint.DurableTimerService;
import org.atmosphere.checkpoint.SqliteDurableTimerStore;
import org.atmosphere.checkpoint.SqliteEffectJournal;
import org.atmosphere.cpr.AtmosphereConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;

/**
 * Durable runs that can park, for the e2e test server, wired the way a plain
 * host does it: the bundled SQLite effect journal behind the application's
 * spine, and park timers over a {@link DurableTimerService} of its own on a
 * SQLite timer store, all in a directory of this process. It creates every
 * one of them, so it closes every one of them: {@link #uninstall()} before the
 * server stops (no run parks or wakes from then on), {@link #close()} after.
 */
final class ParkedRunsWiring {

    private static final Logger logger = LoggerFactory.getLogger(ParkedRunsWiring.class);

    private final AtmosphereConfig config;
    private final Path directory;
    private final SqliteEffectJournal journal;
    private final DurableRunSpine spine;
    private final SqliteDurableTimerStore timerStore;
    private final DurableTimerService timers;
    private final DurableParkTimers parkTimers;

    private ParkedRunsWiring(AtmosphereConfig config, Path directory) {
        this.config = config;
        this.directory = directory;
        this.journal = new SqliteEffectJournal(directory.resolve("runs.db"));
        this.spine = new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMinutes(5), false),
                "ai-feature-test-server");
        this.timerStore = new SqliteDurableTimerStore(directory.resolve("timers.db"));
        this.timers = new DurableTimerService(timerStore);
        // Before the service starts: a fire it finds at start is routed to it.
        this.parkTimers = new DurableParkTimers(timers);
    }

    /**
     * Turn durable runs on for the application of {@code config}, with park
     * timers, in a new directory of this process.
     */
    static ParkedRunsWiring install(AtmosphereConfig config) throws IOException {
        var wiring = new ParkedRunsWiring(config, Files.createTempDirectory("ai-feature-durable-runs"));
        var runs = DurableRuns.of(config);
        runs.install(wiring.spine);
        runs.installParkTimers(wiring.parkTimers);
        wiring.timers.start();
        logger.info("Durable runs on, parking runs, journal and timers in {}", wiring.directory);
        return wiring;
    }

    /** No run parks or wakes from now on: the timers stop and the spine leaves the application. */
    void uninstall() {
        var runs = DurableRuns.of(config);
        runs.uninstallParkTimers(parkTimers);
        timers.close();
        runs.uninstall(spine);
        spine.close();
    }

    /** Close the stores, once the server stopped, and remove their directory. */
    void close() {
        timerStore.close();
        journal.close();
        try (var paths = Files.walk(directory)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            logger.warn("Could not remove the durable runs directory {}: {}", directory, e.toString());
        }
    }
}
