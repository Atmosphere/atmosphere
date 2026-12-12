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
import org.atmosphere.ai.fs.AgentFileSystem;
import org.atmosphere.ai.fs.AgentFileSystemProvider;
import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.PromptSeeds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.AdditionalAnswers;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * A resumed turn goes through the same decorators as a first drive, conversation
 * memory included, keyed as the first drive's was. The resume re-drove the
 * runtime on a bare session, outside the memory-capturing decorator: the
 * resumed turn read no history and wrote nothing to memory. And memory is keyed
 * by the prompting connection's id, which a reconnect changes.
 */
class BodyRedriveMemoryCaptureTest {

    private EffectJournal journal;
    private DurableEndpointHarness crashedNode;
    private DurableEndpointHarness takingOver;

    @BeforeEach
    void setUp() {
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
    void theResumedTurnReadsAndWritesMemoryOnceUnderTheOriginalKey() throws Exception {
        // The conversation's store outlives the node that crashed.
        var memory = new InMemoryConversationMemory();
        var firstNode = crashedNode.deploy(CrashOnceEndpoint.class, new DurableEndpointHarness.StubRuntime(), memory);
        var prompter = crashedNode.connection("alice");
        memory.addMessage(prompter.uuid(), ChatMessage.user("earlier question"));
        memory.addMessage(prompter.uuid(), ChatMessage.assistant("earlier answer"));
        firstNode.dispatchPrompt(prompter, "what time is it?");
        var runId = CrashOnceEndpoint.awaitCrash();
        var seed = PromptSeeds.deserialize(
                journal.lookupCommitted(runId, EffectKeys.promptInput(runId)).orElseThrow().resultPayload());
        assertEquals(prompter.uuid(), seed.memoryKey());
        Thread.sleep(20);

        var runtime = new DurableEndpointHarness.StubRuntime();
        var handler = takingOver.deploy(CrashOnceEndpoint.class, runtime, memory);
        takingOver.reconnect(handler, "reconnected-2", "alice", runId);
        verify(journal, timeout(10_000)).markTerminal(runId, EffectStatus.COMMITTED);

        assertEquals(1, runtime.histories.size(), "the body called the model once");
        assertEquals(List.of("earlier question", "earlier answer"),
                runtime.histories.get(0).stream().map(ChatMessage::content).toList(),
                "the resumed turn read the conversation's history under the first drive's key");
        assertEquals(List.of("earlier question", "earlier answer", "what time is it?", "answer to what time is it?"),
                memory.getHistory(prompter.uuid()).stream().map(ChatMessage::content).toList(),
                "the resumed turn is written to memory once, under the first drive's key");
        assertTrue(memory.getHistory("reconnected-2").isEmpty(),
                "nothing is written under the reconnected connection's id");
    }

    /**
     * The resumed body runs in the first drive's conversation: the request the
     * model gets names it, and the tools are scoped to it, the agent filesystem
     * the first drive's tools wrote to included. The conversation was taken
     * from the reconnected connection, so the tail's tools wrote to a new
     * workspace and the model saw a new conversation.
     */
    @Test
    void theResumedTurnRunsInTheFirstDrivesConversation(@TempDir Path agentRoot) throws Exception {
        var files = new AgentFileSystemProvider(agentRoot, AgentFileSystem.Limits.defaults());
        Map<Class<?>, Object> injectables = Map.of(AgentFileSystemProvider.class, files);
        var firstNode = crashedNode.deploy(CrashOnceEndpoint.class, new DurableEndpointHarness.StubRuntime(),
                null, injectables);
        var prompter = crashedNode.connection("alice");
        firstNode.dispatchPrompt(prompter, "what time is it?");
        var runId = CrashOnceEndpoint.awaitCrash();
        var seed = PromptSeeds.deserialize(
                journal.lookupCommitted(runId, EffectKeys.promptInput(runId)).orElseThrow().resultPayload());
        assertEquals(prompter.uuid(), seed.conversationId());
        Thread.sleep(20);

        var runtime = new DurableEndpointHarness.StubRuntime();
        var handler = takingOver.deploy(CrashOnceEndpoint.class, runtime, null, injectables);
        takingOver.reconnect(handler, "reconnected-5", "alice", runId);
        verify(journal, timeout(10_000)).markTerminal(runId, EffectStatus.COMMITTED);

        var first = CrashOnceEndpoint.INVOCATIONS.get(0);
        var again = CrashOnceEndpoint.INVOCATIONS.get(1);
        assertEquals(List.of(seed.conversationId()), runtime.conversationIds,
                "the model's request names the first drive's conversation");
        assertEquals(seed.conversationId(), again.toolConversation(),
                "the tools are scoped to the first drive's conversation");
        assertNotNull(first.fileSystem());
        assertSame(first.fileSystem(), again.fileSystem(),
                "the tools get the agent filesystem the first drive's tools wrote to");
        assertSame(files.forConversation(seed.conversationId()), again.fileSystem());
    }
}
