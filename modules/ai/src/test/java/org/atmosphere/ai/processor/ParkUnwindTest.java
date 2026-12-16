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
import org.atmosphere.ai.human.HumanInputParked;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.ai.resume.RunRegistries;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A body that catches the park and goes on reaches nothing: what it sends is
 * dropped, what it would record is refused, a model call or another question
 * throws the park again, and its return neither completes nor fails the run.
 * The drive gives its lease back once and leaves no live turn behind.
 */
class ParkUnwindTest {

    private DurableEndpointHarness node;
    private ParkTestSupport.LoggingJournal journal;

    @BeforeEach
    void setUp() {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new ParkTestSupport.LoggingJournal();
        node = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5), true, Map.of());
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    @Test
    void aBodyThatSwallowsTheParkStreamsAndReturnsChangesNothing() throws Exception {
        ParkTestSupport.installTimers(node);
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.SWALLOW;
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");

        assertTrue(handler.dispatchPrompt(alice, "order 42"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitEnd(ParkTestSupport.ParkingEndpoint.promptThread);

        var outcomes = ParkTestSupport.ParkingEndpoint.OUTCOMES;
        assertEquals(3, outcomes.size(), outcomes.toString());
        for (var outcome : outcomes) {
            assertSame(HumanInputParked.signal(), outcome,
                    "the question, the model call and the second question each throw the park: " + outcomes);
        }
        assertEquals(List.of("streaming-text:before "), node.frames(alice),
                "nothing after the card reaches the client, and no terminal frame");
        assertEquals(1, journal.count("releaseLease:"), "the lease is given back once: " + journal.log);
        assertEquals(0, journal.count("markTerminal:"), "the run is not ended: " + journal.log);
        assertEquals(0, journal.count("removeRun"));
        var parkKey = EffectKeys.humanInputPark(ParkTestSupport.stepKey(journal, runId));
        var afterPark = journal.log.subList(journal.log.indexOf("commitIfPending:" + parkKey) + 1,
                journal.log.size());
        assertEquals(List.of("releaseLease:node-a"), afterPark, "nothing is recorded after the park");
        assertTrue(journal.fold(runId).stream().noneMatch(e -> e.status() == EffectStatus.FAILED),
                "the question is not abandoned");

        assertEquals(ParkedRuns.State.PARKED,
                DurableRuns.of(node.config()).parkedRuns().state(runId).orElseThrow());
        assertTrue(HumanInputs.of(node.config()).isParked(id));
        var handle = RunRegistries.of(node.config()).lookup(runId).orElseThrow();
        assertFalse(handle.isDone(), "the run's handle stays open");
        assertFalse(handle.replayBuffer().isTerminated(), "its buffer is not terminated");
        assertFalse(AiStreamingSession.resourceHasActiveSessions(alice.uuid()),
                "the parked turn is no longer reached through its connection");
        assertFalse(AiStreamingSession.humanInputPending(runId, id), "nor through its run as a live wait");
    }
}
