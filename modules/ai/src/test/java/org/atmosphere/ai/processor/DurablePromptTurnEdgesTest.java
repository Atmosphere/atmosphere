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

import org.atmosphere.ai.MultiModalInput;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.facts.FactResolver;
import org.atmosphere.ai.resume.DurableRunResumer;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * The edges of a durable {@code @Prompt} turn on the handler: a multi-modal
 * prompt records no prompt seed, a journal that rejects the seed does not stop
 * the turn, and a re-driven turn that fails before its drive begins still ends
 * the resume, the run finished once as failed.
 */
class DurablePromptTurnEdgesTest {

    private static final AtomicReference<String> RUN_ID = new AtomicReference<>();

    private EffectJournal journal;
    private DurableEndpointHarness crashedNode;
    private DurableEndpointHarness takingOver;

    @BeforeEach
    void setUp() {
        RUN_ID.set(null);
        CrashOnceEndpoint.reset();
        journal = mock(EffectJournal.class, AdditionalAnswers.delegatesTo(new InMemoryEffectJournal()));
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
    void aMultiModalPromptRecordsNoPromptSeed() throws Exception {
        var prior = System.getProperty(MultiModalInput.ENABLED_PROPERTY);
        System.setProperty(MultiModalInput.ENABLED_PROPERTY, "true");
        try {
            var handler = takingOver.deploy(RecordingEndpoint.class, new DurableEndpointHarness.StubRuntime(), null);
            var prompter = takingOver.connection("alice");
            var frame = "{\"type\":\"content\",\"contentType\":\"image\",\"mimeType\":\"image/png\",\"data\":\""
                    + Base64.getEncoder().encodeToString(new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A,
                            0x1A, 0x0A})
                    + "\",\"text\":\"describe this\"}";

            assertTrue(handler.dispatchPrompt(prompter, frame));
            takingOver.awaitTerminal(prompter);
            var runId = RUN_ID.get();

            verify(journal, timeout(10_000)).markTerminal(runId, EffectStatus.COMMITTED);
            assertTrue(journal.lookupCommitted(runId, EffectKeys.promptInput(runId)).isEmpty(),
                    "the text alone of a multi-modal prompt is not recorded as its input");
            verify(journal, never()).appendPending(eq(runId), eq(EffectKind.PROMPT_INPUT), anyString(), anyString());
        } finally {
            if (prior == null) {
                System.clearProperty(MultiModalInput.ENABLED_PROPERTY);
            } else {
                System.setProperty(MultiModalInput.ENABLED_PROPERTY, prior);
            }
        }
    }

    @Test
    void aJournalThatRejectsThePromptSeedLetsTheTurnComplete() throws Exception {
        doThrow(new RejectedExecutionException("per-run cap reached"))
                .when(journal).appendPending(anyString(), eq(EffectKind.PROMPT_INPUT), anyString(), anyString());
        var runtime = new DurableEndpointHarness.StubRuntime();
        var handler = takingOver.deploy(RecordingEndpoint.class, runtime, null);
        var prompter = takingOver.connection("alice");

        assertTrue(handler.dispatchPrompt(prompter, "what time is it?"));
        takingOver.awaitTerminal(prompter);

        var frames = takingOver.frames(prompter);
        assertEquals("complete", frames.get(frames.size() - 1), "the turn streamed and completed");
        assertEquals(1, runtime.calls.get());
        var runId = RUN_ID.get();
        verify(journal).appendPending(eq(runId), eq(EffectKind.PROMPT_INPUT), anyString(), anyString());
        assertTrue(journal.lookupCommitted(runId, EffectKeys.promptInput(runId)).isEmpty());
        verify(journal, timeout(10_000)).markTerminal(runId, EffectStatus.COMMITTED);
    }

    /**
     * The re-driven turn fails setting itself up, before its drive begins: the
     * resume waits for the run's end, so without that end reported it would
     * wait forever.
     */
    @Test
    void aRedrivenTurnThatFailsBeforeItsDriveBeginsEndsTheResumeOnceAsFailed() throws Exception {
        var runId = PromptBodyRedriveTest.crashRun(crashedNode, journal);
        takingOver.config().properties().put(FactResolver.FACT_RESOLVER_PROPERTY,
                (FactResolver) request -> {
                    throw new FactsUnavailable();
                });
        var runtime = new DurableEndpointHarness.StubRuntime();
        takingOver.deploy(CrashOnceEndpoint.class, runtime, null);
        var redriver = DurableRuns.of(takingOver.config()).endpoint(DurableEndpointHarness.PATH)
                .orElseThrow().redriver();
        var status = new AtomicReference<DurableRunResumer.Status>();
        var connection = takingOver.connection("alice");

        var resuming = Thread.startVirtualThread(() -> status.set(DurableRuns.of(takingOver.config()).resumer()
                .resume(runId, "alice", List.of(), null, runtime, new DurableEndpointHarness.SinkSession(runId),
                        redriver, connection)));

        assertTrue(resuming.join(Duration.ofSeconds(10)), "the resume returns: the run's end was reported");
        assertEquals(DurableRunResumer.Status.RESUMED, status.get());
        assertEquals(1, CrashOnceEndpoint.INVOCATIONS.size(), "the body was never reached");
        assertEquals(0, runtime.calls.get());
        verify(journal, times(1)).markTerminal(runId, EffectStatus.FAILED);
        verify(journal, times(1)).markTerminal(eq(runId), any());
        assertTrue(journal.claimLease(runId, "probe", Duration.ofMinutes(1)), "the lease was released");
    }

    /** An {@link Error} the turn's setup throws, which no fact-resolver guard catches. */
    static final class FactsUnavailable extends Error {
        FactsUnavailable() {
            super("facts unavailable");
        }
    }

    @AiEndpoint(path = DurableEndpointHarness.PATH)
    static final class RecordingEndpoint {

        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            RUN_ID.set(session.runId().orElseThrow());
            session.stream(message);
        }
    }
}
