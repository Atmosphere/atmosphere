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

import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.quarkus.deployment.ParkedRunTestSupport.AskingEndpoint;
import org.atmosphere.quarkus.deployment.ParkedRunTestSupport.Client;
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
 * {@code quarkus.atmosphere.ai.human.max-parked-runs=0}, a run-time key, turns
 * parking off for new questions: the park timers are installed still (a run
 * parked before the bound changed wakes), the bound reaches the application,
 * and a question that outlives its turn waits live and expires with it.
 */
public class ParkedRunsDisabledTest {

    // As in ParkedRunsBuildStepTest: the pid keeps the two classloaders on one path.
    private static final String DB_PATH = Path.of(System.getProperty("java.io.tmpdir"),
            "atmosphere-parked-runs-off-quarkus-" + ProcessHandle.current().pid() + ".db").toString();

    static {
        new File(DB_PATH).deleteOnExit();
        new File(DB_PATH + ".timers").deleteOnExit();
    }

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .setForcedDependencies(List.of(new ArtifactDependency("io.quarkus", "quarkus-websockets-deployment",
                    null, "jar", System.getProperty("quarkus.version", "3.39.5"))))
            .withApplicationRoot(jar -> jar.addClasses(ParkedRunsDisabledTest.class,
                    ParkedRunTestSupport.class, AskingEndpoint.class, ParkedRunTestSupport.UserFromQuery.class,
                    Client.class))
            .overrideConfigKey("quarkus.atmosphere.packages", "org.atmosphere.quarkus.deployment")
            .overrideConfigKey("quarkus.http.test-port", "0")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.enabled", "true")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.journal", "sqlite")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.path", DB_PATH)
            .overrideConfigKey("quarkus.atmosphere.ai.human.max-parked-runs", "0");

    @TestHTTPResource(AskingEndpoint.PATH)
    URL endpoint;

    @Test
    public void maxParkedRunsZeroParksNothingAndTheQuestionWaitsLive() throws Exception {
        var runs = durableRuns();
        awaitThat(() -> runs.parkTimers().isPresent(), () -> "the park timers are installed");
        assertEquals(0, runs.parkedRuns().capacity(), "the run-time key reached the application");
        assertFalse(runs.parkingAvailable(), "no new run parks");

        try (var alice = Client.open(endpoint, "alice")) {
            alice.send("the order");
            alice.await(ParkedRunTestSupport.REQUEST_ID, "the question's card");
            var runId = alice.await(ParkedRunTestSupport.RUN_ID, "the run id");
            alice.await(f -> f.contains("ended expired"), "the question expires with its turn");
            assertEquals(1, AskingEndpoint.PROMPTS.get(), "the body ran once, live");
            assertInstanceOf(HumanAnswer.Expired.class, AskingEndpoint.OUTCOMES.get(0));
            assertTrue(runs.parkedRuns().state(runId).isEmpty(), "the run never parked");
        }
    }
}
