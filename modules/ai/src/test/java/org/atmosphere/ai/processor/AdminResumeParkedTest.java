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
package org.atmosphere.ai.processor;

import org.atmosphere.ai.resume.DurableRunResumer;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.ParkedRuns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run parked on a question is woken by its question's end only: neither an
 * operator's resume nor its owner's resume drives it. Both are declined before
 * the run's lease is touched, the run stays parked and its question open, and
 * its answer still wakes it.
 */
class AdminResumeParkedTest {

    private DurableEndpointHarness node;
    private ParkTestSupport.LoggingJournal journal;
    private AiEndpointHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new ParkTestSupport.LoggingJournal();
        node = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5), true, Map.of());
        ParkTestSupport.installTimers(node);
        handler = ParkTestSupport.deployParking(node, 30_000L);
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    @Test
    void neitherAnAdminNorAnOwnerResumeDrivesAParkedRun() throws Exception {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        var parked = DurableRuns.of(node.config()).parkedRuns();
        DurableEndpointHarness.awaitThat(() -> parked.state(runId).orElse(null) == ParkedRuns.State.PARKED,
                "the run parks");
        var leasesBefore = journal.count("claimLease:");
        var resumer = DurableRuns.of(node.config()).resumer();

        assertEquals(DurableRunResumer.Status.NOT_FOUND,
                resumer.resumeAsAdmin(runId, new DurableEndpointHarness.SinkSession(runId)));
        assertEquals(DurableRunResumer.Status.NOT_FOUND, resumer.resume(runId, "alice", java.util.List.of(), null,
                new DurableEndpointHarness.StubRuntime(), new DurableEndpointHarness.SinkSession(runId)));

        assertEquals(leasesBefore, journal.count("claimLease:"), "declined before its lease: " + journal.log);
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "the body did not run");
        assertEquals(ParkedRuns.State.PARKED, parked.state(runId).orElseThrow());
        assertTrue(DurableRuns.of(node.config()).parkedInJournal(runId), "its question is open");
        assertEquals(0, journal.count("markTerminal:"), journal.log.toString());

        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"ship\""));
        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:" + EffectStatus.COMMITTED) == 1,
                journal.log.toString());
    }
}
