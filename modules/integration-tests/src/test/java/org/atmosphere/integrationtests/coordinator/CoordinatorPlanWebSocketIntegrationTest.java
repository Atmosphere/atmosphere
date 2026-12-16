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
package org.atmosphere.integrationtests.coordinator;

import org.atmosphere.coordinator.plan.Orchestrations;
import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.atmosphere.verifier.ast.ConditionalNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code @Coordinator} whose {@code @Prompt} runs its {@code @Orchestration}
 * plan by name, served by an embedded Jetty over a real WebSocket: the plan
 * was verified at startup, its delegate, fan-out and conditional dispatch to
 * the headless workers over the fleet's local transport, and the reply
 * carries each step's output, the arm the prompt selected included.
 */
@Tag("coordinator")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class CoordinatorPlanWebSocketIntegrationTest {

    private static final String PATH = "/atmosphere/agent/plan-coordinator";

    private EmbeddedAtmosphereServer server;
    private HttpClient httpClient;

    @BeforeAll
    public void setUp() throws Exception {
        server = new EmbeddedAtmosphereServer()
                .withAnnotationPackage("org.atmosphere.integrationtests.coordinator")
                .withInitParam("org.atmosphere.annotation.packages",
                        "org.atmosphere.agent.processor,"
                        + "org.atmosphere.coordinator.processor,"
                        + "org.atmosphere.ai.processor");
        server.start();
        httpClient = HttpClient.newHttpClient();
    }

    @AfterAll
    public void tearDown() throws Exception {
        if (httpClient != null) httpClient.close();
        if (server != null) server.close();
    }

    @Test
    public void thePlanIsVerifiedAndListedAtStartup() {
        var plan = Orchestrations.of(server.getFramework().getAtmosphereConfig())
                .plan("plan-coordinator", PlanCoordinator.PLAN)
                .orElseThrow(() -> new AssertionError("the plan is not listed"));
        assertEquals(3, plan.steps().size());
        assertInstanceOf(ConditionalNode.class, plan.steps().get(2).node());
    }

    @Timeout(value = 30_000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void theDeepArmDigestsTheFanOutsSummary() throws Exception {
        var reply = ask("deep:quantum computing");
        assertTrue(reply.contains("Plan review completed"), reply);
        assertTrue(reply.contains("analysis=[Alpha analysis of: quantum computing]"), reply);
        assertTrue(reply.contains("second=[Alpha analysis of: Alpha analysis of: quantum computing]"), reply);
        assertTrue(reply.contains("summary=[Beta summary of: Alpha analysis of: quantum computing]"), reply);
        assertTrue(reply.contains(
                "digest=[Beta summary of: Beta summary of: Alpha analysis of: quantum computing]"), reply);
    }

    @Timeout(value = 30_000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void theOtherArmBriefsTheTopic() throws Exception {
        var reply = ask("edge inference");
        assertTrue(reply.contains("Plan review completed"), reply);
        assertTrue(reply.contains("summary=[Beta summary of: Alpha analysis of: edge inference]"), reply);
        assertTrue(reply.contains("brief=[Alpha analysis of: edge inference]"), reply);
        assertTrue(!reply.contains("digest="), "the other arm did not run: " + reply);
    }

    private String ask(String prompt) throws Exception {
        var received = new CopyOnWriteArrayList<String>();
        var openLatch = new CountDownLatch(1);
        var replyLatch = new CoordinatorWebSocketIntegrationTest.MessageLatch(m -> m.contains("Plan review"));
        var ws = httpClient.newWebSocketBuilder()
                .buildAsync(URI.create(server.getWebSocketUrl() + PATH
                                + "?X-Atmosphere-tracking-id=" + UUID.randomUUID()
                                + "&X-Atmosphere-Transport=websocket"
                                + "&X-Atmosphere-Framework=5.0.0"),
                        new CoordinatorWebSocketIntegrationTest.CollectingListener(received, openLatch, replyLatch))
                .join();
        assertTrue(openLatch.await(5, TimeUnit.SECONDS), "WebSocket should connect");
        Thread.sleep(500);
        ws.sendText(prompt, true).join();
        assertTrue(replyLatch.await(15, TimeUnit.SECONDS), "no plan reply, got: " + received);
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        return received.stream().filter(m -> m.contains("Plan review")).findFirst().orElseThrow();
    }
}
