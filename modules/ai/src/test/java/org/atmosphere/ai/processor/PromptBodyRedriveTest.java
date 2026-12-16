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

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.ai.resume.DurableRunResumer;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.PromptRedriver;
import org.atmosphere.ai.resume.RunSeeds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A durable run that crashed before its first model call, on a runtime other
 * than BuiltIn, is resumed by invoking its {@code @Prompt} body again. The
 * resume used to re-drive the runtime from the BuiltIn-only request seed, so
 * such a run had nothing to resume from: a reconnect carrying its id was
 * answered NOT_FOUND and the body never ran again.
 */
class PromptBodyRedriveTest {

    private EffectJournal journal;
    private DurableEndpointHarness crashedNode;
    private DurableEndpointHarness takingOver;

    @BeforeEach
    void setUp() {
        CrashOnceEndpoint.reset();
        journal = mock(EffectJournal.class, AdditionalAnswers.delegatesTo(new InMemoryEffectJournal()));
        // The node the run started on: its lease lapses at once, as a dead node's does.
        crashedNode = new DurableEndpointHarness(journal, "node-a", Duration.ofMillis(1), false);
        takingOver = new DurableEndpointHarness(journal, "node-b", Duration.ofMinutes(5));
    }

    @AfterEach
    void tearDown() {
        CrashOnceEndpoint.release();
        takingOver.close();
        crashedNode.close();
    }

    @Test
    void aRunThatCrashedBeforeItsFirstModelCallRunsItsBodyAgainOnReconnect() throws Exception {
        var runId = crashRun(crashedNode, journal);
        var runtime = new DurableEndpointHarness.StubRuntime();
        var handler = takingOver.deploy(CrashOnceEndpoint.class, runtime, null);

        takingOver.reconnect(handler, "reconnected-1", "alice", runId);

        DurableEndpointHarness.awaitThat(() -> CrashOnceEndpoint.INVOCATIONS.size() == 2,
                "the reconnect invoked the @Prompt body again");
        verify(journal, timeout(10_000)).markTerminal(runId, EffectStatus.COMMITTED);
        var again = CrashOnceEndpoint.INVOCATIONS.get(1);
        assertEquals(runId, again.runId(), "the body runs again under the crashed run's id");
        assertEquals("what time is it?", again.message());
        assertTrue(again.scope() != null && again.scope().replayMode(),
                "its session carries the run's replay-mode scope");
        assertEquals(1, runtime.calls.get(), "the model call the crash never reached is made");
        verify(journal, times(1)).markTerminal(eq(runId), any());
        DurableEndpointHarness.awaitThat(() -> journal.claimLease(runId, "probe", Duration.ofMinutes(1)),
                "the resumed run's drive released its lease");
    }

    @Test
    void aBodyThatFailsAgainCompletesTheDriveOnceAsFailed() throws Exception {
        var runId = crashRun(crashedNode, journal);
        CrashOnceEndpoint.failAgain = true;
        var runtime = new DurableEndpointHarness.StubRuntime();
        var handler = takingOver.deploy(CrashOnceEndpoint.class, runtime, null);

        takingOver.reconnect(handler, "reconnected-4", "alice", runId);

        verify(journal, timeout(10_000)).markTerminal(runId, EffectStatus.FAILED);
        assertEquals(2, CrashOnceEndpoint.INVOCATIONS.size(), "the body ran again");
        verify(journal, times(1)).markTerminal(eq(runId), any());
        DurableEndpointHarness.awaitThat(() -> journal.claimLease(runId, "probe", Duration.ofMinutes(1)),
                "the failed resume released its lease");
    }

    @Test
    void aRedriverThatThrowsCompletesTheDriveOnceAsFailed() {
        var runId = recordedRun(true, false);
        var runtime = new DurableEndpointHarness.StubRuntime();

        var status = DurableRuns.of(takingOver.config()).resumer().resume(runId, "alice", List.of(), null,
                runtime, new DurableEndpointHarness.SinkSession(runId),
                (seed, session, resource) -> {
                    throw new java.io.IOException("could not start");
                }, null);

        assertEquals(DurableRunResumer.Status.RESUMED, status);
        verify(journal, times(1)).markTerminal(runId, EffectStatus.FAILED);
        verify(journal, never()).markTerminal(runId, EffectStatus.COMMITTED);
        assertEquals(0, runtime.calls.get(), "the runtime is not re-driven after the body was tried");
        assertTrue(journal.claimLease(runId, "probe", Duration.ofMinutes(1)), "the lease was released");
    }

    @Test
    void theBodyIsPreferredToTheRuntimeWhenBothSeedsAreRecorded() {
        var runId = recordedRun(true, true);
        var runtime = new DurableEndpointHarness.StubRuntime();
        var redriven = new AtomicInteger();

        var status = DurableRuns.of(takingOver.config()).resumer().resume(runId, "alice", List.of(), null,
                runtime, new DurableEndpointHarness.SinkSession(runId),
                (seed, session, resource) -> {
                    redriven.incrementAndGet();
                    return PromptRedriver.Outcome.COMPLETED;
                }, null);

        assertEquals(DurableRunResumer.Status.RESUMED, status);
        assertEquals(1, redriven.get(), "the @Prompt body is invoked again");
        assertEquals(0, runtime.calls.get(), "the runtime request is not re-driven as well");
        verify(journal, times(1)).markTerminal(runId, EffectStatus.COMMITTED);
    }

    @Test
    void aDecliningRedriverFallsBackToTheRuntimeRequest() {
        var runId = recordedRun(true, true);
        var runtime = new DurableEndpointHarness.StubRuntime();

        var status = DurableRuns.of(takingOver.config()).resumer().resume(runId, "alice", List.of(), null,
                runtime, new DurableEndpointHarness.SinkSession(runId),
                (seed, session, resource) -> PromptRedriver.Outcome.DECLINED, null);

        assertEquals(DurableRunResumer.Status.RESUMED, status);
        assertEquals(1, runtime.calls.get(), "the recorded runtime request is re-driven");
        verify(journal, times(1)).markTerminal(eq(runId), any());
    }

    /**
     * A body that returns leaving its session open ends its run when the
     * session ends: the resume waits for that end and completes the drive
     * once, then, as succeeded.
     */
    @Test
    void aBodyLeftOpenCompletesTheDriveOnceAtTheRunsRealEnd() throws Exception {
        LeftOpenEndpoint.reset();
        var runId = recordedRun(true, false);
        var runtime = new DurableEndpointHarness.StubRuntime();
        takingOver.deploy(LeftOpenEndpoint.class, runtime, null);
        var redriver = DurableRuns.of(takingOver.config()).endpoint(DurableEndpointHarness.PATH)
                .orElseThrow().redriver();
        var connection = takingOver.connection("alice");
        var status = new AtomicReference<DurableRunResumer.Status>();

        var resuming = Thread.startVirtualThread(() -> status.set(DurableRuns.of(takingOver.config()).resumer()
                .resume(runId, "alice", List.of(), null, runtime, new DurableEndpointHarness.SinkSession(runId),
                        redriver, connection)));
        assertTrue(LeftOpenEndpoint.returned.await(10, TimeUnit.SECONDS), "the body ran again and returned");
        Thread.sleep(200);

        assertTrue(resuming.isAlive(), "the resume waits for the run's real end");
        verify(journal, never()).markTerminal(eq(runId), any());
        LeftOpenEndpoint.finish.countDown();
        assertTrue(resuming.join(Duration.ofSeconds(10)), "the resume returns once the session ended");
        assertEquals(DurableRunResumer.Status.RESUMED, status.get());
        verify(journal, times(1)).markTerminal(runId, EffectStatus.COMMITTED);
    }

    /** A run of {@code alice} at the endpoint with a prompt seed and/or a runtime request, its node gone. */
    private String recordedRun(boolean prompt, boolean request) {
        var runId = "run-" + java.util.UUID.randomUUID();
        var spine = takingOver.spine();
        var context = spine.beginDrive(runId, "alice", DurableEndpointHarness.PATH).orElseThrow();
        if (prompt) {
            assertTrue(spine.recordPromptInput(context, new EffectRecord.PromptSeed("hello", "conn-1", "conv-1",
                    "alice", DurableEndpointHarness.PATH, null, EffectKeys.sha256Hex())));
        }
        if (request) {
            var key = EffectKeys.runInput(runId);
            journal.appendPending(runId, EffectKind.RUN_INPUT, key, "digest");
            journal.commit(runId, key, RunSeeds.serialize(new EffectRecord.RunSeed("model",
                    List.of(ChatMessage.user("hello")), "", null, "conv-1", "alice", DurableEndpointHarness.PATH)));
        }
        // The node died: its lease is gone with it.
        journal.releaseLease(runId, "node-b");
        return runId;
    }

    /**
     * A run of {@code alice} started on {@code node} through its handler,
     * whose body blocked before its first model call: the journal holds what
     * a node that crashed there leaves.
     */
    static String crashRun(DurableEndpointHarness node, EffectJournal journal) throws Exception {
        var handler = node.deploy(CrashOnceEndpoint.class, new DurableEndpointHarness.StubRuntime(), null);
        assertTrue(handler.dispatchPrompt(node.connection("alice"), "what time is it?"));
        var runId = CrashOnceEndpoint.awaitCrash();
        assertTrue(journal.lookupCommitted(runId, EffectKeys.promptInput(runId)).isPresent(),
                "the prompt was recorded before the body ran");
        assertFalse(journal.lookupCommitted(runId, EffectKeys.runInput(runId)).isPresent(),
                "the crash came before any model call");
        // Past the crashed node's lease.
        Thread.sleep(20);
        return runId;
    }

    /** Returns leaving its session open; a thread of its own streams the answer once released. */
    @AiEndpoint(path = DurableEndpointHarness.PATH)
    static final class LeftOpenEndpoint {

        static volatile CountDownLatch returned = new CountDownLatch(1);
        static volatile CountDownLatch finish = new CountDownLatch(1);

        static void reset() {
            returned = new CountDownLatch(1);
            finish = new CountDownLatch(1);
        }

        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            var prompt = Thread.currentThread();
            Thread.startVirtualThread(() -> {
                try {
                    prompt.join(10_000);
                    finish.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                session.stream(message);
            });
            returned.countDown();
        }
    }
}
