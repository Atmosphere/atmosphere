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
package org.atmosphere.quarkus.deployment;

import io.quarkus.maven.dependency.ArtifactDependency;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.inject.Inject;

import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.quarkus.deployment.ParkedRunTestSupport.AskingEndpoint;
import org.atmosphere.quarkus.deployment.ParkedRunTestSupport.Client;
import org.atmosphere.quarkus.runtime.AtmosphereDurableRunsProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.File;
import java.net.URL;
import java.nio.file.Path;
import java.util.List;

import static org.atmosphere.quarkus.deployment.ParkedRunTestSupport.awaitThat;
import static org.atmosphere.quarkus.deployment.ParkedRunTestSupport.durableRuns;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Beside the bundled SQLite journal the durable-runs producer installs the
 * application's park timers, over the durable timers it starts, so a
 * {@code HumanDesk} question that outlives its turn parks its run: the turn's
 * timeout passes with the run parked and nothing answered, and the owner's
 * answer then wakes the run, which completes.
 *
 * <p>A restart is not covered here: one {@code QuarkusExtensionTest} boots one
 * application, and a second one over the same files would need a second test
 * class run after this one in the same JVM. The Spring Boot starter's
 * {@code ParkedRunRestartTest} covers the restart over the same engine.</p>
 */
public class ParkedRunsBuildStepTest {

    // The pid, not a random or time-derived name: the class is initialized in
    // two classloaders, which must agree on the path, and a run in another JVM
    // must not find this one's parked run.
    private static final String DB_PATH = Path.of(System.getProperty("java.io.tmpdir"),
            "atmosphere-parked-runs-quarkus-" + ProcessHandle.current().pid() + ".db").toString();

    static {
        new File(DB_PATH).deleteOnExit();
        new File(DB_PATH + ".timers").deleteOnExit();
    }

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .setForcedDependencies(List.of(new ArtifactDependency("io.quarkus", "quarkus-websockets-deployment",
                    null, "jar", System.getProperty("quarkus.version", "3.39.5"))))
            .withApplicationRoot(jar -> jar.addClasses(ParkedRunsBuildStepTest.class,
                    ParkedRunTestSupport.class, AskingEndpoint.class, ParkedRunTestSupport.UserFromQuery.class,
                    Client.class))
            .overrideConfigKey("quarkus.atmosphere.packages", "org.atmosphere.quarkus.deployment")
            .overrideConfigKey("quarkus.http.test-port", "0")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.enabled", "true")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.journal", "sqlite")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.path", DB_PATH);

    @Inject
    AtmosphereDurableRunsProducer producer;

    @TestHTTPResource(AskingEndpoint.PATH)
    URL endpoint;

    @Test
    public void aQuestionThatOutlivesItsTurnParksItsRunAndTheAnswerWakesIt() throws Exception {
        assertTrue(producer.installed(), "the producer installed the durable-run spine");
        var runs = durableRuns();
        awaitThat(() -> runs.parkTimers().isPresent(), () -> "the park timers are installed");
        assertTrue(runs.parkTimers().orElseThrow().running(), "their timer service started");
        assertEquals(ParkedRuns.DEFAULT_MAX_PARKED_RUNS, runs.parkedRuns().capacity());
        assertTrue(runs.parkingAvailable(), "the bundled journal and the running timers let a run park");

        String requestId;
        String runId;
        try (var alice = Client.open(endpoint, "alice")) {
            alice.send("the order");
            requestId = alice.await(ParkedRunTestSupport.REQUEST_ID, "the question's card");
            runId = alice.await(ParkedRunTestSupport.RUN_ID, "the run id");
            var parkedRun = runId;
            awaitThat(() -> runs.parkedRuns().state(parkedRun).orElse(null) == ParkedRuns.State.PARKED,
                    () -> "the run parks on its question");
            // The turn's timeout passes: a parked run outlives it.
            Thread.sleep(AskingEndpoint.TURN_MILLIS + 1_000L);
            assertEquals(ParkedRuns.State.PARKED, runs.parkedRuns().state(runId).orElse(null));
            assertTrue(AskingEndpoint.OUTCOMES.isEmpty(), "nothing answered the question");
            assertFalse(alice.saw(f -> f.contains("ended ")), "the body did not go on: " + alice.frames);
            assertTrue(runs.parkedInJournal(runId), "the journal records the run held by its park");
        }

        try (var alice = Client.open(endpoint, "alice")) {
            alice.send("/__approval/" + requestId + "/respond \"ship\"");
            alice.await(f -> f.contains("ended given ship"), "the woken run's output");
        }
        assertEquals(2, AskingEndpoint.PROMPTS.get(), "its first drive, then the wake");
        assertEquals("ship", assertInstanceOf(HumanAnswer.Given.class, AskingEndpoint.OUTCOMES.get(0)).answer());
        var parkedRun = runId;
        awaitThat(() -> runs.parkedRuns().count() == 0, () -> "the run no longer holds a place");
        awaitThat(() -> !runs.parkedInJournal(parkedRun), () -> "the journal no longer holds the run parked");
    }
}
