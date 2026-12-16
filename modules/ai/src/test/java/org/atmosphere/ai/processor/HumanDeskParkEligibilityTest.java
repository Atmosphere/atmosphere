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

import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.ParkRecord;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.ai.resume.RunRegistries;
import org.atmosphere.cpr.AtmosphereResource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A durable run parks on a {@code HumanDesk} question only when every
 * condition holds; each test breaks one, and the question then waits live,
 * answered as before.
 */
class HumanDeskParkEligibilityTest {

    private final List<DurableEndpointHarness> nodes = new ArrayList<>();
    private ParkTestSupport.ParkableJournal journal;

    @BeforeEach
    void setUp() {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new ParkTestSupport.ParkableJournal();
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        nodes.forEach(DurableEndpointHarness::close);
    }

    private DurableEndpointHarness node(EffectJournal over, Map<String, String> initParams) {
        var node = new DurableEndpointHarness(over, "node-a", Duration.ofMinutes(5), true, initParams);
        nodes.add(node);
        return node;
    }

    /** The question {@code r} was shown waits live: pending, not parked, no timer armed. */
    private static void waitsLive(DurableEndpointHarness node, AiEndpointHandler handler, AtmosphereResource r,
                                  ParkTestSupport.ManualParkTimers timers) throws Exception {
        var id = ParkTestSupport.questionShownTo(node, r);
        var inputs = HumanInputs.of(node.config());
        assertTrue(inputs.isPending(id), "the question waits");
        assertFalse(inputs.isParked(id), "live, not parked");
        if (timers != null) {
            assertTrue(timers.calls.isEmpty(), "no park timer is armed: " + timers.calls);
        }
        assertEquals(0, DurableRuns.of(node.config()).parkedRuns().count());
        assertFalse(node.written(r).stream().anyMatch(f -> f.contains("ai.run.parked")), "no parked frame");
        assertTrue(handler.dispatchPrompt(r, "/__approval/" + id + "/respond \"yes\""));
        node.awaitTerminal(r);
        assertTrue(node.frames(r).stream().anyMatch(f -> f.startsWith("streaming-text:ended Given[answer=yes")),
                node.frames(r).toString());
    }

    @Test
    void aQuestionThatOutlivesItsTurnParksTheRun() throws Exception {
        var node = node(journal, Map.of());
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");

        var asked = Instant.now();
        assertTrue(handler.dispatchPrompt(alice, "order 42"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        var parkedRuns = DurableRuns.of(node.config()).parkedRuns();
        DurableEndpointHarness.awaitThat(() -> parkedRuns.state(runId).orElse(null) == ParkedRuns.State.PARKED,
                "the run is parked");

        assertTrue(HumanInputs.of(node.config()).isParked(id), "its question is answerable with no thread waiting");
        var armed = timers.armed.get(runId);
        assertTrue(armed != null && armed.endpointPath().equals(DurableEndpointHarness.PATH), timers.calls.toString());
        assertTrue(!armed.fireAt().isBefore(asked.plus(Duration.ofMinutes(10)).minusSeconds(1)),
                "the timer fires at the question's own deadline, not the turn's: " + armed.fireAt());
        assertTrue(node.written(alice).stream().anyMatch(f -> f.contains("ai.run.parked") && f.contains(id)),
                "the client is told its run parked");
        var record = journal.lookupCommitted(runId, EffectKeys.humanInputPark(firstHumanInputStep(runId)));
        assertTrue(record.isPresent(), "the park record is committed");
        assertEquals(armed.fireAt(), ParkRecord.decode(record.get().resultPayload()).deadline());
        assertTrue(RunRegistries.of(node.config()).lookup(runId).map(h -> !h.isDone()).orElse(false),
                "the run stays registered, not ended");
        DurableEndpointHarness.awaitThat(() -> journal.claimLease(runId, "probe", Duration.ofMinutes(1)),
                "its lease was given back");
        assertEquals(List.of("streaming-text:before "), node.frames(alice), "no terminal frame: the run is not over");
        assertEquals(List.of(), ParkTestSupport.ParkingEndpoint.OUTCOMES, "the body never got an answer");
    }

    /** The key of the run's first {@code HUMAN_INPUT} step, its question's. */
    private String firstHumanInputStep(String runId) {
        return journal.fold(runId).stream()
                .filter(e -> e.kind() == org.atmosphere.ai.resume.EffectKind.HUMAN_INPUT)
                .findFirst().orElseThrow().idempotencyKey();
    }

    @Test
    void aQuestionThatFitsItsTurnWaitsLive() throws Exception {
        var node = node(journal, Map.of());
        var timers = ParkTestSupport.installTimers(node);
        ParkTestSupport.ParkingEndpoint.timeout = Duration.ofSeconds(10);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        waitsLive(node, handler, alice, timers);
    }

    @Test
    void withNoParkTimersTheQuestionWaitsLive() throws Exception {
        var node = node(journal, Map.of());
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 2"));
        waitsLive(node, handler, alice, null);
    }

    @Test
    void overAJournalThatDoesNotSurviveARestartTheQuestionWaitsLive() throws Exception {
        var node = node(new InMemoryEffectJournal(), Map.of());
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 3"));
        waitsLive(node, handler, alice, timers);
    }

    @Test
    void withParkingTurnedOffTheQuestionWaitsLive() throws Exception {
        var node = node(journal, Map.of(ParkedRuns.MAX_PARKED_RUNS_PROPERTY, "0"));
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 4"));
        waitsLive(node, handler, alice, timers);
    }

    @Test
    void anAnonymousRunWaitsLive() throws Exception {
        var node = node(journal, Map.of());
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var anonymous = node.connection(null);
        assertTrue(handler.dispatchPrompt(anonymous, "order 5"));
        waitsLive(node, handler, anonymous, timers);
    }

    @Test
    void aRunWithNoPromptSeedWaitsLive() throws Exception {
        var node = node(journal, Map.of());
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");
        // Over the seed's bound: nothing could drive the body again.
        assertTrue(handler.dispatchPrompt(alice, "x".repeat(org.atmosphere.ai.resume.DurableRunSpine
                .MAX_PROMPT_INPUT_BYTES + 1)));
        waitsLive(node, handler, alice, timers);
    }

    @Test
    void aDeskUsedFromAnotherThreadWaitsLive() throws Exception {
        var node = node(journal, Map.of());
        var timers = ParkTestSupport.installTimers(node);
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.OTHER_THREAD;
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 6"));
        waitsLive(node, handler, alice, timers);
    }

    @Test
    void aRoomRunWaitsLive() throws Exception {
        var node = node(journal, Map.of());
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        handler.setBroadcastReply(true);
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 7"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        assertFalse(HumanInputs.of(node.config()).isParked(id), "a room's run never parks");
        assertTrue(HumanInputs.of(node.config()).isPending(id));
        assertTrue(timers.calls.isEmpty(), timers.calls.toString());
        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"yes\""));
        DurableEndpointHarness.awaitThat(() -> !HumanInputs.of(node.config()).isPending(id), "answered");
    }

    @Test
    void aRunHandedOffFromAnotherEndpointWaitsLive() throws Exception {
        var node = node(journal, Map.of());
        var timers = ParkTestSupport.installTimers(node);
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");
        alice.getRequest().setAttribute(org.atmosphere.ai.resume.RunReattachSupport.HANDOFF_FROM_ATTRIBUTE,
                "run-that-handed-off");
        assertTrue(handler.dispatchPrompt(alice, "order 9"));
        waitsLive(node, handler, alice, timers);
    }

    @Test
    void askHumanOnThePromptThreadWaitsLive() throws Exception {
        var node = node(journal, Map.of());
        var timers = ParkTestSupport.installTimers(node);
        var handler = node.deploy(AskHumanEndpointTest.QuietEndpoint.class, new AskHumanEndpointTest.AskingRuntime(),
                null, Map.of(HumanDesk.class, HumanDesk.of(node.config())));
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "Which channel?"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        assertFalse(HumanInputs.of(node.config()).isParked(id), "a tool call's question never parks");
        assertTrue(timers.calls.isEmpty(), timers.calls.toString());
        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"#launch\""));
        node.awaitTerminal(alice);
        assertTrue(node.frames(alice).contains("streaming-text:publishing to #launch"), node.frames(alice).toString());
    }

    @Test
    void aCrashResumeRedriveWaitsLive() throws Exception {
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.CRASH_FIRST;
        // The node the run started on: its lease lapses at once, as a dead node's does.
        var crashed = new DurableEndpointHarness(journal, "node-a", Duration.ofMillis(1), false);
        nodes.add(crashed);
        var first = ParkTestSupport.deployParking(crashed, 30_000L);
        var alice = crashed.connection("alice");
        assertTrue(first.dispatchPrompt(alice, "order 8"));
        assertTrue(ParkTestSupport.ParkingEndpoint.crashed.await(10, java.util.concurrent.TimeUnit.SECONDS));
        var runId = ParkTestSupport.runIdShownTo(crashed, alice);
        Thread.sleep(20);

        var takingOver = new DurableEndpointHarness(journal, "node-b", Duration.ofMinutes(5));
        nodes.add(takingOver);
        var timers = ParkTestSupport.installTimers(takingOver);
        var handler = ParkTestSupport.deployParking(takingOver, 30_000L);
        var back = takingOver.reconnect(handler, "reconnected-1", "alice", runId);

        DurableEndpointHarness.awaitThat(() -> HumanInputs.of(takingOver.config()).pendingCount() == 1,
                "the re-driven body asks");
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get());
        assertEquals(0, DurableRuns.of(takingOver.config()).parkedRuns().count(), "a re-drive never parks");
        assertTrue(timers.calls.isEmpty(), timers.calls.toString());
        assertTrue(back != null);
    }
}
