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

import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.ai.resume.RunRegistries;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEventImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.StringWriter;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A client reattaching to a run parked on a question is shown the question:
 * no prompt thread waits on it, yet the card is replayed because the run's
 * buffer names it as the question the run is parked on. Once answered, a
 * client reattaching is no longer shown it.
 */
class ReattachParkedCardTest {

    private DurableEndpointHarness node;
    private AiEndpointHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        ParkTestSupport.ParkingEndpoint.reset();
        node = new DurableEndpointHarness(new ParkTestSupport.LoggingJournal(), "node-a", Duration.ofMinutes(5),
                true, Map.of());
        ParkTestSupport.installTimers(node);
        handler = ParkTestSupport.deployParking(node, 30_000L);
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    private static AtmosphereResourceEventImpl leaves(AtmosphereResource r) {
        var event = mock(AtmosphereResourceEventImpl.class);
        when(event.getResource()).thenReturn(r);
        when(event.isClosedByClient()).thenReturn(true);
        return event;
    }

    @Test
    void aReattachToAParkedRunIsShownItsQuestionAndNotOnceItIsAnswered() throws Exception {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        var buffer = RunRegistries.of(node.config()).lookupReplayable(runId).orElseThrow().replayBuffer();
        assertEquals(id, buffer.parkedOn());
        handler.onStateChange(leaves(alice));

        var shown = new StringWriter();
        node.reconnect(handler, "reloaded-1", "alice", runId, shown);
        DurableEndpointHarness.awaitThat(() -> shown.toString().contains("human-input-required")
                && shown.toString().contains(id), "the parked question is shown again: " + shown);

        assertTrue(handler.dispatchPrompt(node.connection("alice"), "/__approval/" + id + "/respond \"ship\""));
        node.awaitRunEnd(runId);
        assertNull(buffer.parkedOn(), "answered: the run is no longer parked on it");
        var after = new StringWriter();
        node.reconnect(handler, "reloaded-2", "alice", runId, after);
        DurableEndpointHarness.awaitThat(() -> after.toString().contains("ended Given"), "replayed: " + after);
        assertFalse(after.toString().contains("human-input-required"), "an answered question is not shown: " + after);
    }
}
