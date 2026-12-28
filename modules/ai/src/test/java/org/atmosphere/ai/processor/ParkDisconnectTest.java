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

import org.atmosphere.ai.InMemoryConversationMemory;
import org.atmosphere.ai.PersistentConversationMemory;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.ai.resume.RunDisconnectGrace;
import org.atmosphere.ai.resume.RunRegistries;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEventImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A client leaving while its run is parked withdraws nothing: the question
 * stays parked, its step pending, its timer armed, and the conversation memory
 * the run goes on with is kept. The control: a question waiting live is
 * withdrawn and the memory cleared.
 */
class ParkDisconnectTest {

    private DurableEndpointHarness node;
    private ParkTestSupport.LoggingJournal journal;
    private InMemoryConversationMemory memory;

    @BeforeEach
    void setUp() {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new ParkTestSupport.LoggingJournal();
        node = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5), true, Map.of());
        memory = spy(new InMemoryConversationMemory());
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    private AiEndpointHandler deploy() throws Exception {
        return node.deploy(ParkTestSupport.ParkingEndpoint.class, ParkTestSupport.PARAMETERS,
                new DurableEndpointHarness.StubRuntime(), memory,
                Map.of(HumanDesk.class, HumanDesk.of(node.config())), 30_000L);
    }

    private static AtmosphereResourceEventImpl leaves(AtmosphereResource r) {
        var event = mock(AtmosphereResourceEventImpl.class);
        when(event.getResource()).thenReturn(r);
        when(event.isClosedByClient()).thenReturn(true);
        return event;
    }

    private void stillParked(String runId, String id, ParkTestSupport.ManualParkTimers timers) {
        assertTrue(HumanInputs.of(node.config()).isParked(id), "the question stays parked");
        assertEquals(ParkedRuns.State.PARKED, DurableRuns.of(node.config()).parkedRuns().state(runId).orElseThrow());
        assertTrue(timers.armed.containsKey(runId), "its timer stays armed");
        var step = ParkTestSupport.stepKey(journal, runId);
        assertTrue(journal.fold(runId).stream().anyMatch(e -> e.idempotencyKey().equals(step)
                && e.status() == EffectStatus.PENDING), "its step stays pending, not withdrawn");
        assertTrue(ParkTestSupport.ParkingEndpoint.OUTCOMES.isEmpty(), "the body was told nothing");
        assertFalse(RunDisconnectGrace.isTracked(runId), "no disconnect grace is left to cancel the run later");
        assertFalse(RunRegistries.of(node.config()).lookup(runId).orElseThrow().isDone(), "the run is not ended");
        assertEquals(0, journal.count("markTerminal:"), journal.log.toString());
        assertEquals(0, journal.count("markFailed:"), journal.log.toString());
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "nothing drove the body again");
    }

    @Test
    void theConnectionThatAskedLeavingWithdrawsNothingAndKeepsTheMemory() throws Exception {
        var timers = ParkTestSupport.installTimers(node);
        var handler = deploy();
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");

        handler.onStateChange(leaves(alice));
        Thread.sleep(200);

        stillParked(runId, id, timers);
        verify(memory, never()).clear(alice.uuid());
    }

    @Test
    void aReattachedConnectionLeavingWithdrawsNothing() throws Exception {
        var timers = ParkTestSupport.installTimers(node);
        var handler = deploy();
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 2"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        handler.onStateChange(leaves(alice));

        var back = node.reconnect(handler, "reloaded-1", "alice", runId);
        handler.onStateChange(leaves(back));
        Thread.sleep(200);

        stillParked(runId, id, timers);
        verify(memory, never()).clear(alice.uuid());
    }

    @Test
    void endingOneOfTwoParkedRunsOfAConnectionThatLeftKeepsTheMemoryTheOtherGoesOnWith() throws Exception {
        ParkTestSupport.installTimers(node);
        var handler = deploy();
        var parked = DurableRuns.of(node.config()).parkedRuns();
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order A"));
        var idA = ParkTestSupport.questionShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> parked.count() == 1
                && parked.list().get(0).state() == ParkedRuns.State.PARKED, "the first run parks");
        var runA = parked.list().get(0).runId();
        assertTrue(handler.dispatchPrompt(alice, "order B"));
        DurableEndpointHarness.awaitThat(() -> parked.count() == 2
                && parked.list().stream().allMatch(p -> p.state() == ParkedRuns.State.PARKED), "the second parks");
        var b = parked.list().stream().filter(p -> !p.runId().equals(runA)).findFirst().orElseThrow();
        assertEquals(alice.uuid(), b.memoryKey(), "both runs go on with the connection's memory");
        handler.onStateChange(leaves(alice));
        Thread.sleep(200);
        verify(memory, never()).clear(alice.uuid());

        var again = node.connection("alice");
        assertTrue(handler.dispatchPrompt(again, "/__approval/" + idA + "/respond \"ship\""));
        DurableEndpointHarness.awaitThat(() -> !parked.holds(runA), "the first run ends");
        node.awaitRunEnd(runA);
        Thread.sleep(200);

        assertEquals(ParkedRuns.State.PARKED, parked.state(b.runId()).orElseThrow(), "the second is still parked");
        verify(memory, never()).clear(alice.uuid());

        // The second run ends too: the memory kept for both goes.
        assertTrue(handler.dispatchPrompt(again, "/__approval/" + b.requestId() + "/respond \"ship\""));
        DurableEndpointHarness.awaitThat(() -> parked.count() == 0, "the second run ends");
        verify(memory, timeout(5_000)).clear(alice.uuid());
    }

    @Test
    void twoParkedRunsOfAConnectionThatLeftEndingTogetherClearTheMemoryOnce() throws Exception {
        var timers = ParkTestSupport.installTimers(node);
        var handler = deploy();
        var parked = DurableRuns.of(node.config()).parkedRuns();
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order A"));
        var idA = ParkTestSupport.questionShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> parked.count() == 1
                && parked.list().get(0).state() == ParkedRuns.State.PARKED, "the first run parks");
        var runA = parked.list().get(0).runId();
        assertTrue(handler.dispatchPrompt(alice, "order B"));
        DurableEndpointHarness.awaitThat(() -> parked.count() == 2
                && parked.list().stream().allMatch(p -> p.state() == ParkedRuns.State.PARKED), "the second parks");
        var b = parked.list().stream().filter(p -> !p.runId().equals(runA)).findFirst().orElseThrow();
        handler.onStateChange(leaves(alice));
        // The first run's drive ends, and is held up letting the run go: still held, done with the memory.
        var letGo = new java.util.concurrent.CountDownLatch(1);
        var holding = new java.util.concurrent.CountDownLatch(1);
        timers.onCancel = runId -> {
            if (runId.equals(runA)) {
                holding.countDown();
                try {
                    letGo.await(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        try {
            var again = node.connection("alice");
            assertTrue(handler.dispatchPrompt(again, "/__approval/" + idA + "/respond \"ship\""));
            assertTrue(holding.await(10, java.util.concurrent.TimeUnit.SECONDS), "the first run's drive ended");
            assertTrue(parked.holds(runA), "the first run is still held");
            verify(memory, never()).clear(alice.uuid());

            // The second ends meanwhile: nothing goes on with the conversation any more.
            assertTrue(handler.dispatchPrompt(again, "/__approval/" + b.requestId() + "/respond \"ship\""));
            verify(memory, timeout(5_000)).clear(alice.uuid());
        } finally {
            letGo.countDown();
        }
        DurableEndpointHarness.awaitThat(() -> parked.count() == 0, "both runs let go");
    }

    /** The turn the run ends with is stored as its owner's, so the end of the run clears it. */
    @Test
    void theStoredConversationOfAConnectionThatLeftIsClearedWhenItsParkedRunEnds() throws Exception {
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.ASK_THEN_STREAM;
        ParkTestSupport.installTimers(node);
        var store = new ParkTestSupport.ConversationStore();
        var stored = java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        var owned = new PersistentConversationMemory(store) {
            @Override
            public void addMessage(String conversationId, ChatMessage message, String owner) {
                super.addMessage(conversationId, message, owner);
                stored.add(message.role() + " of " + stored(conversationId).orElseThrow().owner());
            }
        };
        var handler = node.deploy(ParkTestSupport.ParkingEndpoint.class, ParkTestSupport.PARAMETERS,
                new DurableEndpointHarness.StubRuntime(), owned,
                Map.of(HumanDesk.class, HumanDesk.of(node.config())), 30_000L);
        var alice = node.opened(handler, "alice", UUID.randomUUID().toString());
        assertTrue(handler.dispatchPrompt(alice, "order"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        handler.onStateChange(leaves(alice));
        assertEquals("alice", handler.trackingIdOwner(alice.uuid()), "the id stays hers for the run");

        var again = node.opened(handler, "alice", UUID.randomUUID().toString());
        assertTrue(handler.dispatchPrompt(again, "/__approval/" + id + "/respond \"ship\""));
        node.awaitRunEnd(runId);

        DurableEndpointHarness.awaitThat(() -> handler.trackingIdOwner(alice.uuid()) == null, "the id is free");
        assertTrue(store.values.isEmpty(), "nothing of hers is left under it: " + store.values);
        var digest = AiEndpointHandler.ownerDigest("alice");
        assertEquals(List.of("user of " + digest, "assistant of " + digest), stored);
    }

    @Test
    void theControlAQuestionWaitingLiveIsWithdrawnAndItsMemoryCleared() throws Exception {
        var handler = deploy();
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 3"));
        var id = ParkTestSupport.questionShownTo(node, alice);

        handler.onStateChange(leaves(alice));

        DurableEndpointHarness.awaitThat(() -> !HumanInputs.of(node.config()).isPending(id), "withdrawn");
        DurableEndpointHarness.awaitEnd(ParkTestSupport.ParkingEndpoint.promptThread);
        assertTrue(ParkTestSupport.ParkingEndpoint.OUTCOMES.toString().contains("Withdrawn"),
                ParkTestSupport.ParkingEndpoint.OUTCOMES.toString());
        verify(memory, timeout(5_000)).clear(anyString());
        assertFalse(HumanInputs.of(node.config()).isParked(id));
    }
}
