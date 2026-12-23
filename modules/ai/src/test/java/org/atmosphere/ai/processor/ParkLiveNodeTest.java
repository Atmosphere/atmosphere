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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Nodes sharing one journal that keeps their presence, each parking runs of
 * its own: a run parked on a node that is alive is left to it by the other
 * nodes' reconcile passes, so its body is not driven twice and its question
 * not asked again elsewhere; once that node shut down, another node restores
 * the run, parks it again on the same question and records itself as the node
 * that parked it, so a third node leaves it to that one in turn.
 */
class ParkLiveNodeTest {

    private final List<DurableEndpointHarness> nodes = new ArrayList<>();
    private PresenceJournal journal;

    /** The parking test journal, keeping the presence of nodes as a shared journal does. */
    static final class PresenceJournal extends ParkTestSupport.ParkableJournal {
        final Map<String, Boolean> alive = new ConcurrentHashMap<>();

        @Override
        public boolean tracksNodes() {
            return true;
        }

        @Override
        public void announceNode(String owner, Duration ttl) {
            alive.put(owner, true);
        }

        @Override
        public boolean isNodeAlive(String owner) {
            return alive.getOrDefault(owner, false);
        }

        @Override
        public void withdrawNode(String owner) {
            alive.put(owner, false);
        }
    }

    @BeforeEach
    void setUp() {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new PresenceJournal();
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

    /** Reconcile passes on {@code node}, long enough for any restore one started to reach the body. */
    private static void reconcile(DurableEndpointHarness node) throws InterruptedException {
        for (var i = 0; i < 5; i++) {
            DurableRuns.of(node.config()).parkWakes().reconcile();
            Thread.sleep(50);
        }
    }

    @Test
    void aRunParkedOnALiveNodeIsLeftToItThenRestoredElsewhereAndRecordedAsThatNodesPark() throws Exception {
        var first = node("node-a");
        var second = node("node-b");
        var third = node("node-c");
        var firstTimers = ParkTestSupport.installTimers(first);
        var handler = ParkTestSupport.deployParking(first, 30_000L);
        var alice = first.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order"));
        var id = ParkTestSupport.questionShownTo(first, alice);
        var runId = ParkTestSupport.runIdShownTo(first, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(first.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks on the first node");
        assertEquals("node-a", owner(runId), "the park names the node that parked it");
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get());

        // The second node starts while the first is alive: the run is the first's.
        ParkTestSupport.installTimers(second);
        ParkTestSupport.deployParking(second, 30_000L);
        reconcile(second);
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "its body is not driven again");
        assertFalse(DurableRuns.of(second.config()).parkedRuns().holds(runId), "not held on the second node");
        assertTrue(HumanInputs.of(first.config()).isParked(id), "its question stays answerable on the first node");

        // The first node shuts down: its presence is withdrawn, the second restores the run.
        assertTrue(DurableRuns.of(first.config()).uninstallParkTimers(firstTimers));
        assertFalse(journal.isNodeAlive("node-a"));
        DurableEndpointHarness.awaitThat(() -> {
            DurableRuns.of(second.config()).parkWakes().reconcile();
            return DurableRuns.of(second.config()).parkedRuns().state(runId)
                    .orElse(null) == ParkedRuns.State.PARKED;
        }, "the run parks again on the second node");
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "restored once, to ask its question again");
        assertEquals("node-b", owner(runId), "the park now names the node that parked it again");

        // A third node starts while the second is alive: the run is the second's.
        ParkTestSupport.installTimers(third);
        ParkTestSupport.deployParking(third, 30_000L);
        reconcile(third);
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "not driven again by the third node");
        assertFalse(DurableRuns.of(third.config()).parkedRuns().holds(runId), "not held on the third node");
    }
}
