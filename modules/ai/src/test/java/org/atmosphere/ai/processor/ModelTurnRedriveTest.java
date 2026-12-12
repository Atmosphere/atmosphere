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
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A resumed {@code @Prompt} body replays the model turns its run committed,
 * through a deployed endpoint, on a runtime other than BuiltIn: the runtime is
 * not called again. The body re-drive used to send every model call to the
 * runtime again on such runtimes, which record no LLM rounds.
 */
class ModelTurnRedriveTest {

    private EffectJournal journal;
    private DurableEndpointHarness firstNode;
    private DurableEndpointHarness secondNode;

    @BeforeEach
    void setUp() {
        StreamThenHoldEndpoint.reset();
        journal = mock(EffectJournal.class, AdditionalAnswers.delegatesTo(new InMemoryEffectJournal()));
    }

    @AfterEach
    void tearDown() {
        StreamThenHoldEndpoint.release();
        if (secondNode != null) {
            secondNode.close();
        }
        firstNode.close();
    }

    /**
     * The node dies after the model turn committed and before the body
     * returned (so before its drive completed): the resume replays the turn.
     * The conversation memory both nodes share is written by the replayed turn
     * a second time, as by a live one.
     */
    @Test
    void aTurnCommittedBeforeACrashIsReplayedByTheResumedBody() throws Exception {
        firstNode = new DurableEndpointHarness(journal, "node-a", Duration.ofMillis(1), false);
        secondNode = new DurableEndpointHarness(journal, "node-b", Duration.ofMinutes(5));
        StreamThenHoldEndpoint.holdFirst = true;
        var memory = new InMemoryConversationMemory();
        var firstRuntime = new DurableEndpointHarness.StubRuntime();
        var handler = firstNode.deploy(StreamThenHoldEndpoint.class, firstRuntime, memory);
        var prompter = firstNode.connection("alice");
        handler.dispatchPrompt(prompter, "what time is it?");
        var runId = StreamThenHoldEndpoint.awaitFirst();
        DurableEndpointHarness.awaitThat(
                () -> journal.lookupCommitted(runId, EffectKeys.modelTurn(runId, 0)).isPresent(),
                "the first drive committed its model turn");
        // The crashed node's lease (1 ms) lapses.
        Thread.sleep(20);

        var secondRuntime = new DurableEndpointHarness.StubRuntime();
        var resumed = secondNode.deploy(StreamThenHoldEndpoint.class, secondRuntime, memory);
        secondNode.reconnect(resumed, "reconnected-1", "alice", runId);
        verify(journal, timeout(10_000)).markTerminal(runId, EffectStatus.COMMITTED);

        assertEquals(List.of("what time is it?", "what time is it?"), StreamThenHoldEndpoint.MESSAGES,
                "the body ran again");
        assertEquals(1, firstRuntime.calls.get());
        assertEquals(0, secondRuntime.calls.get(), "the committed turn is replayed, not sent to the model again");
        assertEquals(List.of("what time is it?", "answer to what time is it?",
                        "what time is it?", "answer to what time is it?"),
                memory.getHistory(prompter.uuid()).stream().map(ChatMessage::content).toList(),
                "the replayed turn is written to memory a second time");
    }

    /**
     * A run that finished and kept its history, then was forgotten by the run
     * registry (here: another node), runs its body again on a reconnect
     * carrying its id; its committed turns replay, so the model is not called
     * again. Its conversation memory is written again: the replayed turn
     * passes through the memory-capturing layer like a live one.
     */
    @Test
    void aFinishedRunResumedAfterTheRegistryForgotItReplaysItsTurnAndWritesMemoryAgain() throws Exception {
        firstNode = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5));
        secondNode = new DurableEndpointHarness(journal, "node-b", Duration.ofMinutes(5));
        var memory = new InMemoryConversationMemory();
        var firstRuntime = new DurableEndpointHarness.StubRuntime();
        var handler = firstNode.deploy(StreamThenHoldEndpoint.class, firstRuntime, memory);
        var prompter = firstNode.connection("alice");
        handler.dispatchPrompt(prompter, "what time is it?");
        var runId = StreamThenHoldEndpoint.awaitFirst();
        verify(journal, timeout(10_000)).markTerminal(runId, EffectStatus.COMMITTED);
        // The drive releases its lease after marking the run terminal.
        verify(journal, timeout(10_000)).releaseLease(runId, "node-a");

        var secondRuntime = new DurableEndpointHarness.StubRuntime();
        var resumed = secondNode.deploy(StreamThenHoldEndpoint.class, secondRuntime, memory);
        secondNode.reconnect(resumed, "reconnected-2", "alice", runId);
        verify(journal, timeout(10_000).times(2)).markTerminal(runId, EffectStatus.COMMITTED);

        assertEquals(2, StreamThenHoldEndpoint.MESSAGES.size(), "the body ran again");
        assertEquals(0, secondRuntime.calls.get(), "the committed turn is replayed, not sent to the model again");
        assertEquals(List.of("what time is it?", "answer to what time is it?",
                        "what time is it?", "answer to what time is it?"),
                memory.getHistory(prompter.uuid()).stream().map(ChatMessage::content).toList(),
                "the replayed turn is written to memory a second time");
        verify(journal, times(2)).markTerminal(runId, EffectStatus.COMMITTED);
    }

    /** Streams its prompt through the runtime; its first invocation may then hold, as a dead node's does. */
    @AiEndpoint(path = DurableEndpointHarness.PATH)
    static final class StreamThenHoldEndpoint {

        static final List<String> MESSAGES = new CopyOnWriteArrayList<>();
        static final List<String> RUN_IDS = new CopyOnWriteArrayList<>();
        static volatile boolean holdFirst;
        private static volatile CountDownLatch first = new CountDownLatch(1);
        private static volatile CountDownLatch released = new CountDownLatch(1);

        static void reset() {
            released.countDown();
            MESSAGES.clear();
            RUN_IDS.clear();
            holdFirst = false;
            first = new CountDownLatch(1);
            released = new CountDownLatch(1);
        }

        static void release() {
            released.countDown();
        }

        static String awaitFirst() throws InterruptedException {
            if (!first.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("the first run never streamed");
            }
            return RUN_IDS.get(0);
        }

        @Prompt
        public void onPrompt(String message, StreamingSession session) throws InterruptedException {
            MESSAGES.add(message);
            RUN_IDS.add(session.runId().orElseThrow());
            session.stream(message);
            if (MESSAGES.size() == 1) {
                first.countDown();
                if (holdFirst) {
                    released.await(30, TimeUnit.SECONDS);
                }
            }
        }
    }
}
