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

import org.atmosphere.ai.AiStreamingSession;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.ParkWakes;
import org.atmosphere.ai.resume.ParkedRuns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A parked run leaves nothing of itself in the process-wide maps a live turn
 * is reached through: the sessions by connection ({@code ACTIVE_SESSIONS}),
 * by run ({@code RUN_SESSIONS}), the turn deadlines ({@code TURN_DEADLINES})
 * and the run owners by connection ({@code RUN_OWNERS}). Checked once it
 * parked, once its answer woke it and it finished, and once an operator
 * cancelled it. Read by reflection: they are private, and what is checked is
 * that the run, and the resource its wake drove it on, are in none of them.
 * {@code RUN_OWNERS} maps a connection to its user, never to a run: the only
 * entry a run could leave there is its drive's resource, which has no client
 * to disconnect it. Alice's own connection keeps its entry until it leaves.
 */
class ParkLeavesNoProcessStateTest {

    private ParkTestSupport.LoggingJournal journal;
    private DurableEndpointHarness node;
    private AiEndpointHandler handler;
    private Set<Object> deadlinesBefore;

    @BeforeEach
    void setUp() throws Exception {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new ParkTestSupport.LoggingJournal();
        node = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5), true, Map.of());
        ParkTestSupport.installTimers(node);
        handler = ParkTestSupport.deployParking(node, 30_000L);
        deadlinesBefore = new HashSet<Object>(map(AiStreamingSession.class, "TURN_DEADLINES").keySet());
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    private static Map<?, ?> map(Class<?> owner, String name) throws ReflectiveOperationException {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return (Map<?, ?>) field.get(null);
    }

    /** What of {@code runId} is left in the process-wide maps; empty when nothing is. */
    private List<String> leftOf(String runId) throws ReflectiveOperationException {
        var left = new ArrayList<String>();
        var detached = DetachedRunResource.UUID_PREFIX + runId;
        if (map(AiStreamingSession.class, "RUN_SESSIONS").containsKey(runId)) {
            left.add("RUN_SESSIONS[" + runId + "]");
        }
        for (var entry : map(AiStreamingSession.class, "ACTIVE_SESSIONS").entrySet()) {
            if (detached.equals(entry.getKey())) {
                left.add("ACTIVE_SESSIONS[" + detached + "]");
            }
            for (var session : (List<?>) entry.getValue()) {
                if (session instanceof AiStreamingSession ai && ai.runId().filter(runId::equals).isPresent()) {
                    left.add("ACTIVE_SESSIONS[" + entry.getKey() + "] holds a session of the run");
                }
            }
        }
        var deadlines = new HashSet<Object>(map(AiStreamingSession.class, "TURN_DEADLINES").keySet());
        deadlines.removeAll(deadlinesBefore);
        if (!deadlines.isEmpty()) {
            left.add("TURN_DEADLINES" + deadlines);
        }
        if (map(AiEndpointHandler.class, "RUN_OWNERS").containsKey(detached)) {
            left.add("RUN_OWNERS[" + detached + "]");
        }
        return left;
    }

    private String[] parked() throws Exception {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        return new String[] {runId, id};
    }

    private void awaitNothingLeftOf(String runId, String when) throws Exception {
        var left = new List<?>[1];
        DurableEndpointHarness.awaitThat(() -> {
            try {
                left[0] = leftOf(runId);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            return left[0].isEmpty();
        }, when + ", the run is left in no process-wide map");
        assertEquals(List.of(), left[0], when);
    }

    @Test
    void aParkedRunThenWokenToItsEndLeavesNothingBehind() throws Exception {
        var parked = parked();
        var runId = parked[0];
        awaitNothingLeftOf(runId, "parked");

        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + parked[1] + "/respond \"ship\""));
        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "woken: driven again");

        awaitNothingLeftOf(runId, "woken and finished");
    }

    @Test
    void aParkedRunCancelledByAnOperatorLeavesNothingBehind() throws Exception {
        var parked = parked();
        var runId = parked[0];
        awaitNothingLeftOf(runId, "parked");

        assertEquals(ParkWakes.CancelOutcome.CANCELLED, DurableRuns.of(node.config()).parkWakes().cancel(runId));

        awaitNothingLeftOf(runId, "cancelled");
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "not driven again");
    }
}
