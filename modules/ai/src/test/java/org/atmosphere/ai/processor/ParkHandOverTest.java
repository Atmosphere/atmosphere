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

import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.ParkRecord;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.ai.resume.RunRegistries;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * A node that parked a run, then was taken for gone while it was not: another
 * node restored the run and parked it again as its own. Back, the first node
 * lets go of the run, its registration with it (its clients told the run is
 * held elsewhere), so that once the other node is gone in turn it restores
 * and drives the run itself; and an answer reaching it before it let go is
 * not recorded there, behind the back of the node that holds the run.
 */
class ParkHandOverTest {

    private final List<DurableEndpointHarness> nodes = new ArrayList<>();
    private ParkLiveNodeTest.PresenceJournal journal;

    @BeforeEach
    void setUp() {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new ParkLiveNodeTest.PresenceJournal();
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        nodes.forEach(DurableEndpointHarness::close);
    }

    private DurableEndpointHarness node(String owner) {
        var node = new DurableEndpointHarness(journal, owner, Duration.ofMinutes(5), true, Map.of());
        nodes.add(node);
        return node;
    }

    private String owner(String runId) {
        return ParkRecord.scan(journal.fold(runId)).orElseThrow().record().owner();
    }

    private static ParkedRuns parked(DurableEndpointHarness node) {
        return DurableRuns.of(node.config()).parkedRuns();
    }

    /** Node B parks a run of alice, is taken for gone, and node A parks the run again as its own. */
    private record Moved(DurableEndpointHarness nodeA, DurableEndpointHarness nodeB, AiEndpointHandler handlerB,
                         org.atmosphere.cpr.AtmosphereResource alice, String runId, String requestId,
                         ParkTestSupport.ManualParkTimers timersA) {
    }

    private Moved parkedOnBThenOnA() throws Exception {
        var nodeB = node("node-b");
        ParkTestSupport.installTimers(nodeB);
        var handlerB = ParkTestSupport.deployParking(nodeB, 30_000L);
        var alice = nodeB.connection("alice");
        assertTrue(handlerB.dispatchPrompt(alice, "order"));
        var id = ParkTestSupport.questionShownTo(nodeB, alice);
        var runId = ParkTestSupport.runIdShownTo(nodeB, alice);
        DurableEndpointHarness.awaitThat(() -> parked(nodeB).state(runId).orElse(null) == ParkedRuns.State.PARKED,
                "the run parks on node B");
        assertTrue(RunRegistries.of(nodeB.config()).lookup(runId).isPresent(), "registered on node B");

        // Node B is taken for gone: node A restores the run and parks it again as its own.
        journal.alive.put("node-b", false);
        var nodeA = node("node-a");
        var timersA = ParkTestSupport.installTimers(nodeA);
        ParkTestSupport.deployParking(nodeA, 30_000L);
        DurableEndpointHarness.awaitThat(() -> {
            DurableRuns.of(nodeA.config()).parkWakes().reconcile();
            return parked(nodeA).state(runId).orElse(null) == ParkedRuns.State.PARKED;
        }, "the run parks again on node A");
        assertEquals("node-a", owner(runId));
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get());
        // Node B was not gone after all.
        journal.alive.put("node-b", true);
        assertTrue(parked(nodeB).holds(runId), "node B still holds its own park");
        return new Moved(nodeA, nodeB, handlerB, alice, runId, id, timersA);
    }

    @Test
    void aNodeThatLetGoOfARunDrivesItOnceTheNodeHoldingItIsGone() throws Exception {
        var moved = parkedOnBThenOnA();
        var nodeB = moved.nodeB();
        var runId = moved.runId();

        var registration = RunRegistries.of(nodeB.config()).lookup(runId).orElseThrow();
        DurableRuns.of(nodeB.config()).parkWakes().reconcile();
        DurableEndpointHarness.awaitThat(() -> !parked(nodeB).holds(runId), "node B lets go of the run");
        assertFalse(RunRegistries.of(nodeB.config()).lookupReplayable(runId).isPresent(),
                "nor keeps it registered, live or finished");
        // A client still following it on node B sees its replay end: held elsewhere.
        var terminal = registration.replayBuffer().terminal().orElseThrow();
        assertEquals("error", terminal.type());
        assertTrue(terminal.payload().contains("held by another node"), terminal.toString());

        // Node A goes: node B restores the run and drives its body again.
        assertTrue(DurableRuns.of(moved.nodeA().config()).uninstallParkTimers(moved.timersA()));
        DurableEndpointHarness.awaitThat(() -> {
            DurableRuns.of(nodeB.config()).parkWakes().reconcile();
            return parked(nodeB).state(runId).orElse(null) == ParkedRuns.State.PARKED;
        }, "node B restores and parks the run again");
        assertEquals(3, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "its body driven again on node B");
        assertEquals("node-b", owner(runId));
    }

    @Test
    void anAnswerToAStaleHoldIsNotRecordedThereAndTheNodeHoldingTheRunKeepsItsQuestion() throws Exception {
        var moved = parkedOnBThenOnA();
        var nodeB = moved.nodeB();
        var runId = moved.runId();
        var id = moved.requestId();

        // The answer reaches node B before its reconcile pass let go of the run.
        var answering = spy(nodeB.connection("alice"));
        assertTrue(moved.handlerB().dispatchPrompt(answering, "/__approval/" + id + "/respond \"ship\""));

        verify(answering, timeout(10_000)).write(argThat((String f) -> f.contains("\"code\":\"UNKNOWN\"")));
        assertFalse(parked(nodeB).holds(runId), "node B lets go of the run");
        assertTrue(HumanInputs.of(moved.nodeA().config()).isParked(id), "its question still waits on node A");
        assertEquals(ParkedRuns.State.PARKED, parked(moved.nodeA()).state(runId).orElse(null));
        assertTrue(ParkRecord.scan(journal.fold(runId)).orElseThrow().open(), "the question is not answered");
    }
}
