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
import org.atmosphere.ai.resume.RunEvent;
import org.atmosphere.ai.resume.RunRegistries;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * The answer to a parked question is recorded on the answering thread and
 * acknowledged only once recorded; the run then wakes on this node and its
 * body is driven on, with no client, into the run its first drive registered:
 * what it sent before the question is not sent a second time, and the run
 * ends committed with its slot, its timer and its question gone.
 */
class ParkAnswerWakeTest {

    private DurableEndpointHarness node;
    private ParkTestSupport.LoggingJournal journal;
    private ParkTestSupport.ManualParkTimers timers;
    private AiEndpointHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        ParkTestSupport.ParkingEndpoint.reset();
        journal = new ParkTestSupport.LoggingJournal();
        node = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5), true, Map.of());
        timers = ParkTestSupport.installTimers(node);
        handler = ParkTestSupport.deployParking(node, 30_000L);
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    private String parkedRun(org.atmosphere.cpr.AtmosphereResource alice) throws InterruptedException {
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        return runId;
    }

    private List<RunEvent> bufferOf(String runId) {
        return RunRegistries.of(node.config()).lookupReplayable(runId).orElseThrow().replayBuffer().snapshot();
    }

    /** A response whose writer, where a reattach writes the run's frames, keeps them. */
    private static org.atmosphere.cpr.AtmosphereResponse recordingResponse(java.io.StringWriter into)
            throws java.io.IOException {
        var response = spy(org.atmosphere.cpr.AtmosphereResponseImpl.newInstance());
        org.mockito.Mockito.doReturn(new java.io.PrintWriter(into)).when(response).getWriter();
        return response;
    }

    @Test
    void anAnswerIsAcknowledgedOnlyOnceRecordedAndTheRunWakesIntoItsOwnRun() throws Exception {
        var followed = new java.io.StringWriter();
        var alice = node.connection("alice", recordingResponse(followed));
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);
        var step = ParkTestSupport.stepKey(journal, runId);
        var committedOn = new AtomicReference<Thread>();
        journal.beforeCommitIfPending = key -> {
            if (key.equals(step)) {
                committedOn.set(Thread.currentThread());
            }
        };

        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"ship\""));

        // Acknowledged on the answering thread only once the journal holds the answer.
        assertEquals(Thread.currentThread(), committedOn.get(), "recorded on the answering thread");
        assertTrue(journal.lookupCommitted(runId, step).isPresent(), "recorded before the answer returned");
        assertFalse(HumanInputs.of(node.config()).isPending(id), "the question ended");

        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1,
                "the run ends committed: " + journal.log);
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "the body was driven once more");
        assertEquals(1, ParkTestSupport.ParkingEndpoint.OUTCOMES.size());
        var answer = assertInstanceOf(HumanAnswer.Given.class, ParkTestSupport.ParkingEndpoint.OUTCOMES.get(0));
        assertEquals("ship", answer.answer());
        assertEquals("alice", answer.answeredBy());

        // One run, one buffer: what the body sent before the question appears once.
        var events = bufferOf(runId);
        var text = new StringBuilder();
        for (var event : events) {
            if ("text".equals(event.type()) || "streaming-text".equals(event.type())) {
                text.append(event.payload());
            }
        }
        assertEquals(1, text.toString().split("before ", -1).length - 1, "no repeated prefix: " + events);
        assertTrue(text.toString().contains("ended Given"), "the continuation is in the run: " + events);
        assertEquals("complete", events.get(events.size() - 1).type(), events.toString());

        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().count() == 0,
                "its slot is free");
        DurableEndpointHarness.awaitThat(() -> !timers.armed.containsKey(runId), "its timer is cancelled");
        assertTrue(timers.calls.indexOf("cancel:" + runId) > 0, timers.calls.toString());
        assertTrue(journal.log.indexOf("markTerminal:COMMITTED") >= 0);
        // The owner who answered follows the woken run: written the rest of it, to its end.
        DurableEndpointHarness.awaitThat(() -> followed.toString().contains("\"type\":\"complete\""),
                "the answering owner is written the run's end: " + followed);
        assertTrue(followed.toString().contains("ended Given"), followed.toString());
    }

    @Test
    void anAnswerTheJournalCannotRecordIsBusyAndTheQuestionStaysParked() throws Exception {
        var alice = spy(node.connection("alice"));
        assertTrue(handler.dispatchPrompt(alice, "order 2"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);
        var step = ParkTestSupport.stepKey(journal, runId);
        journal.beforeCommitIfPending = key -> {
            if (key.equals(step)) {
                throw new IllegalStateException("journal unavailable");
            }
        };

        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"ship\""));

        var told = ArgumentCaptor.forClass(String.class);
        verify(alice, timeout(10_000)).write(told.capture());
        assertTrue(told.getValue().contains("\"code\":\"BUSY\"") && told.getValue().contains(id), told.getValue());
        assertTrue(HumanInputs.of(node.config()).isParked(id), "the question still waits, parked");
        assertEquals(ParkedRuns.State.PARKED, DurableRuns.of(node.config()).parkedRuns().state(runId).orElseThrow());
        assertTrue(journal.fold(runId).stream().anyMatch(e -> e.idempotencyKey().equals(step)
                && e.kind() == EffectKind.HUMAN_INPUT && e.status() == EffectStatus.PENDING));
        assertTrue(journal.claimLease(runId, "probe", Duration.ofMinutes(1)), "the lease was given back");
        journal.releaseLease(runId, "probe");
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "nothing woke the run");

        // The same answer, sent again once the journal records: accepted, the run wakes.
        journal.beforeCommitIfPending = key -> { };
        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"ship\""));
        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
    }

    @Test
    void aReviewersAnswerWakesTheRunWithoutAttachingTheReviewer() throws Exception {
        ParkTestSupport.ParkingEndpoint.reviewers = new String[] {"reviewer"};
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 3"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);
        var seenByBob = new java.io.StringWriter();
        var bob = node.connection("bob", recordingResponse(seenByBob));
        bob.getRequest().setAttribute("ai.userRoles", List.of("reviewer"));

        assertTrue(handler.dispatchPrompt(bob, "/__approval/" + id + "/respond \"ok\""));

        node.awaitRunEnd(runId);
        var answer = assertInstanceOf(HumanAnswer.Given.class, ParkTestSupport.ParkingEndpoint.OUTCOMES.get(0));
        assertEquals("bob", answer.answeredBy());
        Thread.sleep(100);
        assertFalse(seenByBob.toString().contains("ended Given"),
                "the right to answer is not the right to read the run: " + seenByBob);
        assertTrue(node.frames(bob).stream().noneMatch(f -> f.contains("ended Given")), node.frames(bob).toString());
    }

    @Test
    void aRunParkedUnderAnEndpointDestroyedAndDeployedAgainWakesOnItsAnswerIntoItsOwnRun() throws Exception {
        var followed = new java.io.StringWriter();
        var alice = node.connection("alice", recordingResponse(followed));
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);
        var first = RunRegistries.of(node.config()).lookup(runId).orElseThrow();

        handler.destroy();
        assertTrue(RunRegistries.of(node.config()).lookup(runId).isPresent(),
                "a client reattaching still finds the parked run");
        var again = ParkTestSupport.deployParking(node, 30_000L);
        assertTrue(again.dispatchPrompt(alice, "/__approval/" + id + "/respond \"ship\""));

        drivenOnToItsEnd(runId);
        var registered = RunRegistries.of(node.config()).lookupReplayable(runId).orElseThrow();
        assertTrue(registered == first, "woken into the run its first drive registered");
        var frames = registered.replayBuffer().snapshot();
        assertEquals("complete", frames.get(frames.size() - 1).type(), frames.toString());
        // Its owner, following the run since it answered, sees it go on and end.
        DurableEndpointHarness.awaitThat(() -> followed.toString().contains("ended Given"),
                "its owner follows the woken run: " + followed);
    }

    @Test
    void aRunWhoseTurnWasNotLeftToTheEndpointDeployedAgainIsStillDrivenOn() throws Exception {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);
        var first = RunRegistries.of(node.config()).lookup(runId).orElseThrow();

        handler.destroy();
        // Its turn is not there for the next endpoint (as when the run was being driven as the
        // endpoint was destroyed): only the registration its drive left stays.
        node.config().properties().keySet().removeIf(k -> k.startsWith(AiEndpointHandler.class.getName()));
        var again = ParkTestSupport.deployParking(node, 30_000L);
        assertTrue(again.dispatchPrompt(alice, "/__approval/" + id + "/respond \"ship\""));

        drivenOnToItsEnd(runId);
        var registered = RunRegistries.of(node.config()).lookupReplayable(runId).orElseThrow();
        assertTrue(registered != first, "driven into a registration of the endpoint deployed again");
        var frames = registered.replayBuffer().snapshot();
        assertEquals("complete", frames.get(frames.size() - 1).type(), frames.toString());
    }

    /** The answered run was driven on, once, to its end, committed, its place and timer gone. */
    private void drivenOnToItsEnd(String runId) throws InterruptedException {
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1,
                "driven on to its end: " + journal.log);
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "its body is driven on once");
        var answer = assertInstanceOf(HumanAnswer.Given.class, ParkTestSupport.ParkingEndpoint.OUTCOMES.get(0));
        assertEquals("ship", answer.answer());
        assertEquals(0, journal.count("markTerminal:FAILED"), journal.log.toString());
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().count() == 0,
                "its place is free");
        assertFalse(timers.armed.containsKey(runId), "its timer is cancelled");
    }

    @Test
    void theModelTurnAfterTheQuestionReachesTheRunAndIsCalledAndRememberedOnce() throws Exception {
        handler.destroy();
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.ASK_THEN_STREAM;
        var runtime = new DurableEndpointHarness.StubRuntime();
        var memory = new org.atmosphere.ai.InMemoryConversationMemory();
        var streaming = node.deploy(ParkTestSupport.ParkingEndpoint.class, ParkTestSupport.PARAMETERS, runtime,
                memory, Map.of(org.atmosphere.ai.human.HumanDesk.class,
                        org.atmosphere.ai.human.HumanDesk.of(node.config())), 30_000L);
        // Admitted as on a deployed endpoint: the woken run adds to the conversation of an id
        // that is in use only when its owner holds it, and the answer puts the run back under it.
        var alice = node.opened(streaming, "alice", java.util.UUID.randomUUID().toString());
        assertTrue(streaming.dispatchPrompt(alice, "order 4"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);
        assertEquals(0, runtime.calls.get(), "the model is called after the question only");

        assertTrue(streaming.dispatchPrompt(alice, "/__approval/" + id + "/respond \"ship\""));

        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        assertEquals(1, runtime.calls.get(), "called once, by the drive that went on");
        var events = bufferOf(runId);
        assertTrue(events.stream().anyMatch(e -> String.valueOf(e.payload()).contains("answer to order 4 with Given")),
                "the woken drive's model output reaches the run, no longer muted: " + events);
        var history = memory.getHistory(alice.uuid());
        assertEquals(2, history.size(), "one exchange remembered, once: " + history);
        var memoryWrites = journal.fold(runId).stream().filter(e -> e.kind() == EffectKind.MEMORY_WRITE).toList();
        assertEquals(memoryWrites.stream().map(e -> e.idempotencyKey()).distinct().count(), memoryWrites.size(),
                "each memory write recorded once: " + memoryWrites);
        assertTrue(memoryWrites.stream().allMatch(e -> e.status() == EffectStatus.COMMITTED), memoryWrites.toString());
    }

    @Test
    void aWokenBodyThatFailsEndsTheRunFailedAndFreesItsPlaceAndTimer() throws Exception {
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.FAIL_AFTER;
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 5"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);

        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"ship\""));

        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:FAILED") == 1, journal.log.toString());
        assertEquals(0, journal.count("markTerminal:COMMITTED"));
        var events = bufferOf(runId);
        assertEquals("error", events.get(events.size() - 1).type(), events.toString());
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().count() == 0, "freed");
        DurableEndpointHarness.awaitThat(() -> !timers.armed.containsKey(runId), "its timer is cancelled");
        assertTrue(journal.claimLease(runId, "probe", Duration.ofMinutes(1)), "its lease was given back");
    }

    @Test
    void anAnswerWhileTheRunIsStillParkingIsRecordedAndWakesTheRunOnceItParked() throws Exception {
        var parking = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        // Hold the park between its question's registration and its park record's commit:
        // the park record is the second human-input step appended.
        journal.beforeCommitIfPending = key -> {
            var appended = journal.log.stream().filter(e -> e.startsWith("append:HUMAN_INPUT:")).toList();
            if (appended.size() == 2 && appended.get(1).equals("append:HUMAN_INPUT:" + key)
                    && parking.getCount() > 0) {
                parking.countDown();
                try {
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 6"));
        assertTrue(parking.await(10, java.util.concurrent.TimeUnit.SECONDS), "the park reaches its record");
        var parked = DurableRuns.of(node.config()).parkedRuns();
        var runId = parked.list().get(0).runId();
        assertEquals(ParkedRuns.State.PARKING, parked.state(runId).orElseThrow());
        var id = parked.lookup(runId).orElseThrow().requestId();

        var outcome = HumanInputs.of(node.config()).answer("/__approval/" + id + "/respond \"ship\"",
                new HumanInputs.Answerer("alice", alice.uuid(), java.util.Set.of()));

        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED, outcome, "recorded while the run is parking");
        assertTrue(parked.lookup(runId).orElseThrow().wakeRequested(), "its wake waits for the park to end");
        assertEquals(1, ParkTestSupport.ParkingEndpoint.PROMPTS.get());
        release.countDown();

        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        assertEquals(2, ParkTestSupport.ParkingEndpoint.PROMPTS.get(), "woken once it parked");
        assertEquals("ship", assertInstanceOf(HumanAnswer.Given.class,
                ParkTestSupport.ParkingEndpoint.OUTCOMES.get(0)).answer());
        DurableEndpointHarness.awaitThat(() -> parked.count() == 0, "freed");
    }

    /**
     * A model turn the body streamed before its question, and that did not
     * complete (the turn went on to ask), is not recorded: the wake calls the
     * model again, as any re-drive of a turn that did not complete does. What
     * that call sends is dropped (the run's client has it from the first
     * drive), and nothing is remembered twice.
     */
    @Test
    void aModelTurnThatDidNotCompleteBeforeTheQuestionIsCalledAgainButNotSentOrRememberedTwice() throws Exception {
        handler.destroy();
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.STREAM_THEN_ASK;
        var runtime = new DurableEndpointHarness.StubRuntime();
        runtime.completes = false;
        var memory = new org.atmosphere.ai.InMemoryConversationMemory();
        var streaming = node.deploy(ParkTestSupport.ParkingEndpoint.class, ParkTestSupport.PARAMETERS, runtime,
                memory, Map.of(org.atmosphere.ai.human.HumanDesk.class,
                        org.atmosphere.ai.human.HumanDesk.of(node.config())), 30_000L);
        var alice = node.connection("alice");
        assertTrue(streaming.dispatchPrompt(alice, "order 7"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);
        assertEquals(1, runtime.calls.get());
        var remembered = memory.getHistory(alice.uuid()).size();
        var turnsBefore = journal.fold(runId).stream().filter(e -> e.kind() == EffectKind.MODEL_TURN
                || e.kind() == EffectKind.MEMORY_WRITE).toList();

        assertTrue(streaming.dispatchPrompt(alice, "/__approval/" + id + "/respond \"ship\""));

        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        assertEquals(2, runtime.calls.get(), "a model turn that did not complete is not recorded: called again");
        assertEquals(remembered, memory.getHistory(alice.uuid()).size(), "nothing remembered twice: "
                + memory.getHistory(alice.uuid()));
        assertTrue(turnsBefore.stream().noneMatch(e -> e.status() == EffectStatus.COMMITTED),
                "no result recorded for the turn that did not complete: " + turnsBefore);
        var text = new StringBuilder();
        for (var event : bufferOf(runId)) {
            if ("streaming-text".equals(event.type())) {
                text.append(event.payload());
            }
        }
        assertEquals(1, text.toString().split("answer to order 7", -1).length - 1,
                "the model's reply reaches the run once: " + text);
        assertTrue(text.toString().contains("ended Given"), text.toString());
    }
}
