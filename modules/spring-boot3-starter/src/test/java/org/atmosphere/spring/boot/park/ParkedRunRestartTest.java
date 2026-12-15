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
package org.atmosphere.spring.boot.park;

import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.checkpoint.SqliteEffectJournal;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The starter parks a durable run whose question outlives its turn, over the
 * bundled SQLite journal and the durable timers beside it, and a new
 * application over the same files carries the run on: it restores it parked on
 * the same question, which its owner answers there (or which expires there),
 * and the run completes. With {@code atmosphere.ai.human.max-parked-runs=0},
 * or over an {@code EffectJournal} bean of the application's own, the starter
 * parks nothing and the question waits live until its turn ends.
 *
 * <p>Each test boots real Spring Boot applications on a random port and talks
 * to the endpoint over a WebSocket; a restart is the first application closed
 * and a second one started on the same database files.</p>
 */
class ParkedRunRestartTest {

    private static final Pattern REQUEST_ID = Pattern.compile("hin_[0-9a-f]{24}");
    private static final Pattern RUN_ID = Pattern.compile(
            "\"key\"\\s*:\\s*\"X-Atmosphere-Run-Id\"\\s*,\\s*\"value\"\\s*:\\s*\"([^\"]+)\"");

    @TempDir
    Path dir;

    @SpringBootApplication
    static class ParkApp {
    }

    @AfterEach
    void reset() {
        ParkingHttpEndpoint.reset(Duration.ofSeconds(60));
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aRunParkedBeforeARestartIsAnsweredAfterItAndCompletes() throws Exception {
        ParkingHttpEndpoint.reset(Duration.ofSeconds(60));
        var db = dir.resolve("runs.db");
        // Run resume journaling on too: its registry, rebuilt after the
        // restart, must leave the parked run to its park.
        var resume = new String[] {"atmosphere.ai.resume.durable.enabled=true",
                "atmosphere.ai.resume.path=" + dir.resolve("resume.db")};
        String runId;
        String requestId;
        try (var first = start(db, resume)) {
            var runs = durableRuns(first);
            assertTrue(runs.parkTimers().isPresent(), "beside the bundled SQLite journal the starter installs park timers");
            try (var alice = Client.open(port(first), "alice")) {
                alice.send("the order");
                requestId = alice.await(REQUEST_ID, "the question's card");
                runId = alice.await(RUN_ID, "the run id");
                var parkedRun = runId;
                awaitThat(() -> runs.parkedRuns().state(parkedRun).orElse(null) == ParkedRuns.State.PARKED,
                        "the run parks on its question");
                // The turn's timeout passes: a parked run outlives it, with no
                // ending of the run and no answer to the question.
                Thread.sleep(ParkingHttpEndpoint.TURN_MILLIS + 1_000L);
                assertEquals(ParkedRuns.State.PARKED, runs.parkedRuns().state(runId).orElse(null));
                assertTrue(ParkingHttpEndpoint.OUTCOMES.isEmpty(), "nothing answered the question");
                assertFalse(alice.saw(f -> f.contains("ended ")), "the body did not go on: " + alice.frames);
            }
            assertTrue(runs.parkedInJournal(runId), "the journal records the run held by its park");
        }
        assertEquals(1, ParkingHttpEndpoint.PROMPTS.get(), "the body ran once before the restart");

        try (var second = start(db, resume)) {
            var runs = durableRuns(second);
            var parkedRun = runId;
            awaitThat(() -> runs.parkedRuns().state(parkedRun).orElse(null) == ParkedRuns.State.PARKED,
                    "the new application restores the run parked on its question");
            assertEquals(requestId, runs.parkedRuns().lookup(runId).orElseThrow().requestId(),
                    "the same question");
            assertEquals(2, ParkingHttpEndpoint.PROMPTS.get(), "restored by driving its body to the question again");

            try (var alice = Client.open(port(second), "alice")) {
                alice.send("/__approval/" + requestId + "/respond \"ship\"");
                alice.await(f -> f.contains("ended given ship"), "the woken run's output");
                assertFalse(alice.saw(f -> f.contains("did not survive a restart")),
                        "the rebuilt run registry did not end the parked run: " + alice.frames);
            }
            assertEquals(3, ParkingHttpEndpoint.PROMPTS.get(), "woken once by the answer");
            assertEquals("ship", assertInstanceOf(HumanAnswer.Given.class,
                    ParkingHttpEndpoint.OUTCOMES.get(0)).answer());
            awaitThat(() -> runs.parkedRuns().count() == 0, "the run no longer holds a place");
            awaitThat(() -> !runs.parkedInJournal(parkedRun), "the journal no longer holds the run parked");
        }
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aQuestionParkedBeforeARestartExpiresAfterItAndTheRunCompletes() throws Exception {
        ParkingHttpEndpoint.reset(Duration.ofSeconds(8));
        var db = dir.resolve("runs.db");
        String runId;
        try (var first = start(db)) {
            var runs = durableRuns(first);
            try (var alice = Client.open(port(first), "alice")) {
                alice.send("the order");
                alice.await(REQUEST_ID, "the question's card");
                runId = alice.await(RUN_ID, "the run id");
                var parkedRun = runId;
                awaitThat(() -> runs.parkedRuns().state(parkedRun).orElse(null) == ParkedRuns.State.PARKED,
                        "the run parks on its question");
            }
        }
        // The question did not end in the first application: the expiry below
        // is the second one's, after the restart.
        assertTrue(ParkingHttpEndpoint.OUTCOMES.isEmpty(), "the question ended before the restart");
        try (var second = start(db)) {
            var runs = durableRuns(second);
            // Nobody answers: the question's durable timer fires at its
            // deadline in the new application, which expires it and wakes the run.
            awaitThat(() -> !ParkingHttpEndpoint.OUTCOMES.isEmpty(), "the question ends");
            assertInstanceOf(HumanAnswer.Expired.class, ParkingHttpEndpoint.OUTCOMES.get(0));
            assertEquals(1, ParkingHttpEndpoint.OUTCOMES.size(), "it ended once");
            var parkedRun = runId;
            awaitThat(() -> runs.parkedRuns().count() == 0, "the run no longer holds a place");
            awaitThat(() -> !runs.parkedInJournal(parkedRun), "the journal no longer holds the run parked");
        }
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    void maxParkedRunsZeroParksNothingAndTheQuestionWaitsLive() throws Exception {
        try (var app = start(dir.resolve("runs.db"), "atmosphere.ai.human.max-parked-runs=0")) {
            var runs = durableRuns(app);
            assertTrue(runs.parkTimers().isPresent(),
                    "the timers are installed still, so a run parked before the bound changed wakes");
            assertEquals(0, runs.parkedRuns().capacity(), "the property reached the application");
            assertFalse(runs.parkingAvailable(), "no new run parks");
            assertLiveQuestion(app);
        }
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    void anEffectJournalBeanOfTheApplicationParksNothing() throws Exception {
        // A journal that could park (crash-durable, lists its steps): the
        // starter parks over the journal it opened itself only.
        try (var own = new SqliteEffectJournal(dir.resolve("own.db"))) {
            var app = new SpringApplicationBuilder(ParkApp.class)
                    .properties(properties(dir.resolve("runs.db")))
                    .initializers(context -> ((GenericApplicationContext) context)
                            .registerBean(EffectJournal.class, () -> own))
                    .run();
            try (app) {
                var runs = durableRuns(app);
                assertTrue(runs.spine().journal() == own, "the application's journal drives its runs");
                assertTrue(runs.parkTimers().isEmpty(), "no park timers over a journal the starter did not open");
                assertFalse(runs.parkingAvailable());
                assertLiveQuestion(app);
            }
        }
    }

    /** A question asked on {@code app} waits live and expires when its turn ends: the run never parks. */
    private static void assertLiveQuestion(ConfigurableApplicationContext app) throws Exception {
        var runs = durableRuns(app);
        try (var alice = Client.open(port(app), "alice")) {
            alice.send("the order");
            alice.await(REQUEST_ID, "the question's card");
            var runId = alice.await(RUN_ID, "the run id");
            alice.await(f -> f.contains("ended expired"), "the question expires with its turn");
            assertEquals(1, ParkingHttpEndpoint.PROMPTS.get(), "the body ran once, live");
            assertInstanceOf(HumanAnswer.Expired.class, ParkingHttpEndpoint.OUTCOMES.get(0));
            assertTrue(runs.parkedRuns().state(runId).isEmpty(), "the run never parked");
            assertEquals(0, runs.parkedRuns().count());
        }
    }

    private static ConfigurableApplicationContext start(Path db, String... extra) {
        return new SpringApplicationBuilder(ParkApp.class).properties(properties(db, extra)).run();
    }

    private static String[] properties(Path db, String... extra) {
        var properties = new ArrayList<>(List.of(
                "server.port=0",
                // Scan only this package's endpoint and interceptor.
                "atmosphere.packages=org.atmosphere.spring.boot.park",
                "atmosphere.ai.mode=fake",
                "atmosphere.ai.model=park-model",
                "atmosphere.durable-runs.enabled=true",
                "atmosphere.durable-runs.journal=sqlite",
                "atmosphere.durable-runs.path=" + db));
        properties.addAll(List.of(extra));
        return properties.toArray(String[]::new);
    }

    private static DurableRuns durableRuns(ConfigurableApplicationContext app) {
        return DurableRuns.of(app.getBean(AtmosphereFramework.class).getAtmosphereConfig());
    }

    private static int port(ConfigurableApplicationContext app) {
        return app.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    }

    private static void awaitThat(BooleanSupplier condition, String what) throws InterruptedException {
        awaitThat(condition, () -> what);
    }

    private static void awaitThat(BooleanSupplier condition, Supplier<String> what) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        fail("timed out waiting: " + what.get());
    }

    /** A WebSocket to the endpoint as {@code userId}, keeping every text frame it receives. */
    private static final class Client implements AutoCloseable {

        final List<String> frames = new CopyOnWriteArrayList<>();
        private final HttpClient http = HttpClient.newHttpClient();
        private WebSocket socket;

        static Client open(int port, String userId) throws Exception {
            var client = new Client();
            var uri = URI.create("ws://localhost:" + port + ParkingHttpEndpoint.PATH
                    + "?X-Atmosphere-Transport=websocket&X-Atmosphere-tracking-id=0&userId=" + userId);
            client.socket = client.http.newWebSocketBuilder().buildAsync(uri, new WebSocket.Listener() {
                private final StringBuilder partial = new StringBuilder();

                @Override
                public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                    partial.append(data);
                    if (last) {
                        client.frames.add(partial.toString());
                        partial.setLength(0);
                    }
                    webSocket.request(1);
                    return null;
                }
            }).get(10, TimeUnit.SECONDS);
            return client;
        }

        void send(String text) throws Exception {
            socket.sendText(text, true).get(10, TimeUnit.SECONDS);
        }

        boolean saw(Predicate<String> match) {
            return frames.stream().anyMatch(match);
        }

        void await(Predicate<String> match, String what) throws InterruptedException {
            awaitThat(() -> saw(match), () -> what + " in " + frames);
        }

        /** The first group of {@code pattern} (or its whole match) in a frame received. */
        String await(Pattern pattern, String what) throws InterruptedException {
            var found = new String[1];
            awaitThat(() -> {
                for (var frame : frames) {
                    var matcher = pattern.matcher(frame);
                    if (matcher.find()) {
                        found[0] = matcher.groupCount() > 0 ? matcher.group(1) : matcher.group();
                        return true;
                    }
                }
                return false;
            }, () -> what + " in " + frames);
            return found[0];
        }

        @Override
        public void close() {
            socket.abort();
            http.close();
        }
    }
}
