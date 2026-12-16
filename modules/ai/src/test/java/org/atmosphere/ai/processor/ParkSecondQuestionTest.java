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

import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.ai.resume.RunRegistries;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A woken run's body that asks a second question parks the run again, in the
 * place under the cap it already holds: the second question is shown on the
 * run (its frames reach the run's buffer, no longer muted), answered, and the
 * run wakes a second time and ends, each answer recorded once and what the
 * run's client is written sent once.
 */
class ParkSecondQuestionTest {

    private DurableEndpointHarness node;
    private ParkTestSupport.LoggingJournal journal;
    private AiEndpointHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        ParkTestSupport.ParkingEndpoint.reset();
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.TWO_QUESTIONS;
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
    void aSecondQuestionParksTheWokenRunAgainAndItsAnswerEndsIt() throws Exception {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var first = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        var parked = DurableRuns.of(node.config()).parkedRuns();
        DurableEndpointHarness.awaitThat(() -> parked.state(runId).orElse(null) == ParkedRuns.State.PARKED,
                "the run parks");

        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + first + "/respond \"one\""));

        DurableEndpointHarness.awaitThat(() -> parked.state(runId).orElse(null) == ParkedRuns.State.PARKED
                        && !first.equals(parked.lookup(runId).orElseThrow().requestId()),
                "the woken run parks again on its second question");
        var second = parked.lookup(runId).orElseThrow().requestId();
        assertNotEquals(first, second);
        assertEquals(1, parked.count(), "in the place it held");
        assertTrue(HumanInputs.of(node.config()).isParked(second));
        var buffer = RunRegistries.of(node.config()).lookupReplayable(runId).orElseThrow().replayBuffer();
        assertEquals(second, buffer.parkedOn(), "a client reattaching is shown the second question");
        assertTrue(buffer.snapshot().stream().anyMatch(e -> String.valueOf(e.payload()).contains(second)),
                "the second question reached the run's buffer: " + buffer.snapshot());

        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + second + "/respond \"two\""));

        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        assertEquals(3, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "driven once per question and once more");
        // Each drive goes through the body from its top: the third reads the first answer back again.
        var outcomes = ParkTestSupport.ParkingEndpoint.OUTCOMES;
        assertEquals(3, outcomes.size(), outcomes.toString());
        assertEquals("one", assertInstanceOf(HumanAnswer.Given.class, outcomes.get(0)).answer());
        assertEquals("one", assertInstanceOf(HumanAnswer.Given.class, outcomes.get(1)).answer());
        assertEquals("two", assertInstanceOf(HumanAnswer.Given.class, outcomes.get(2)).answer());
        var questions = new java.util.HashSet<String>();
        for (var e : journal.fold(runId)) {
            if (e.kind() == EffectKind.HUMAN_INPUT && e.status() == EffectStatus.COMMITTED) {
                questions.add(e.idempotencyKey());
            }
        }
        assertEquals(5, questions.size(), "two questions, each with its park record, each recorded once, and the "
                + "marker that closed the last park when the run ended: " + journal.fold(runId));
        var secondStep = journal.fold(runId).stream()
                .filter(e -> e.kind() == EffectKind.HUMAN_INPUT && e.resultPayload() != null
                        && e.resultPayload().contains("\"two\""))
                .findFirst().orElseThrow().idempotencyKey();
        assertTrue(journal.lookupCommitted(runId, org.atmosphere.ai.resume.EffectKeys.humanInputParkClosed(secondStep))
                .isPresent(), "the run's end closed the park of its last question");
        // What the run's client is written: the first drive's text, then the continuation once.
        var text = new StringBuilder();
        for (var e : buffer.snapshot()) {
            if ("streaming-text".equals(e.type())) {
                text.append(e.payload());
            }
        }
        assertEquals(1, text.toString().split("before ", -1).length - 1, text.toString());
        assertEquals(1, text.toString().split("first ", -1).length - 1, text.toString());
        DurableEndpointHarness.awaitThat(() -> parked.count() == 0, "its place is free");
    }
}
