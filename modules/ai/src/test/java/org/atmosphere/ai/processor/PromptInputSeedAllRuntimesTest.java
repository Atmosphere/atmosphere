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
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.DurableRunResumer;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.PromptSeeds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A durable {@code @AiEndpoint} run records its {@code @Prompt} input
 * ({@code PROMPT_INPUT}) before the body dispatches, whichever runtime drives
 * it. Only the BuiltIn runtime recorded a seed (its {@code RUN_INPUT}, at its
 * first model round), so a run on any other runtime, or one that crashed
 * before its first model call, left nothing a resume could start from:
 * {@code beginResume} answered "no run seed".
 */
class PromptInputSeedAllRuntimesTest {

    private static final AtomicReference<String> RUN_ID = new AtomicReference<>();
    private static final AtomicReference<Thread> PROMPT_THREAD = new AtomicReference<>();

    private InMemoryEffectJournal journal;
    private DurableEndpointHarness app;

    @BeforeEach
    void setUp() {
        RUN_ID.set(null);
        PROMPT_THREAD.set(null);
        journal = new InMemoryEffectJournal();
        app = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5));
    }

    @AfterEach
    void tearDown() {
        app.close();
    }

    @Test
    void aRunOnAnotherRuntimeRecordsItsPromptInputAndIsResumableFromIt() throws Exception {
        var runtime = new DurableEndpointHarness.StubRuntime();
        var handler = app.deploy(StreamingEndpoint.class, runtime, null);
        var prompter = app.connection("alice");

        assertTrue(handler.dispatchPrompt(prompter, "what time is it?"));
        app.awaitTerminal(prompter);
        DurableEndpointHarness.awaitEnd(PROMPT_THREAD.get());
        var runId = RUN_ID.get();

        var record = journal.lookupCommitted(runId, EffectKeys.promptInput(runId));
        assertTrue(record.isPresent(), "the @Prompt input is recorded for a runtime other than BuiltIn");
        var seed = PromptSeeds.deserialize(record.get().resultPayload());
        assertEquals("what time is it?", seed.message());
        assertEquals("alice", seed.userId(), "the seed carries the run's principal");
        assertEquals(DurableEndpointHarness.PATH, seed.endpointPath());
        assertEquals(prompter.uuid(), seed.memoryKey(), "the memory key is the prompting connection's");
        assertTrue(journal.lookupCommitted(runId, EffectKeys.runInput(runId)).isEmpty(),
                "the stub runtime recorded no runtime request: the prompt seed is the only one");

        var outcome = app.spine().beginResume(runId, "alice");
        var resume = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class, outcome,
                "a run with only a prompt seed is resumable, not 'no run seed'");
        assertNotNull(resume.prompt());
        assertNull(resume.seed());
        assertEquals("what time is it?", resume.prompt().message());
        assertTrue(resume.context().replayMode());
        app.spine().releaseDrive(resume.context());
    }

    @Test
    void anotherPrincipalIsRefusedTheRunsPromptSeed() throws Exception {
        var handler = app.deploy(StreamingEndpoint.class, new DurableEndpointHarness.StubRuntime(), null);
        var prompter = app.connection("alice");
        handler.dispatchPrompt(prompter, "secret plans");
        app.awaitTerminal(prompter);
        DurableEndpointHarness.awaitEnd(PROMPT_THREAD.get());

        assertInstanceOf(DurableRunSpine.ResumeOutcome.Refused.class,
                app.spine().beginResume(RUN_ID.get(), "mallory"),
                "the principal the prompt seed records is checked (Inv #6)");
    }

    /**
     * A run that crashed with only its prompt recorded — its drive begun, the
     * seed committed, never marked terminal, its node's lease gone — resumed
     * with no body to invoke: the runtime is not re-driven from the message
     * alone, and the run is left resumable.
     */
    @Test
    void aCrashedRunWithOnlyAPromptSeedAndNoBodyToInvokeIsLeftResumable() {
        var runId = "run-crashed";
        var crashed = app.spine().beginDrive(runId, "alice", DurableEndpointHarness.PATH).orElseThrow();
        assertTrue(app.spine().recordPromptInput(crashed, seed("hello", "alice")));
        // The node died mid-run: its lease is gone with it, nothing marked the run terminal.
        journal.releaseLease(runId, "node-a");
        var runtime = new DurableEndpointHarness.StubRuntime();

        var status = new DurableRunResumer(app.spine())
                .resume(runId, "alice", List.of(), null, runtime, new DurableEndpointHarness.SinkSession(runId));

        assertEquals(DurableRunResumer.Status.NOT_FOUND, status,
                "the runtime request is not rebuilt from the message alone");
        assertEquals(0, runtime.calls.get(), "the runtime is not re-driven");
        assertTrue(journal.lookupCommitted(runId, EffectKeys.promptInput(runId)).isPresent(),
                "the run keeps its prompt seed");
        assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class, app.spine().beginResume(runId, "alice"),
                "the lease was given back and the run is still resumable");
    }

    @Test
    void aReplayModeScopeRecordsNothing() {
        var replay = new DurableRunContext("run-replay", journal, true, "node-a", "alice", DurableEndpointHarness.PATH);

        assertFalse(app.spine().recordPromptInput(replay, seed("hello", "alice")));
        assertTrue(journal.lookupCommitted("run-replay", EffectKeys.promptInput("run-replay")).isEmpty(),
                "a re-drive never records the prompt again");
    }

    @Test
    void anOversizedPromptRecordsNothing() {
        var context = app.spine().beginDrive("run-big", "alice", DurableEndpointHarness.PATH).orElseThrow();
        // Fewer chars than the cap, more UTF-8 bytes: the cap counts bytes.
        var big = "é".repeat(DurableRunSpine.MAX_PROMPT_INPUT_BYTES / 2 + 1);

        assertFalse(app.spine().recordPromptInput(context, seed(big, "alice")));
        assertTrue(journal.lookupCommitted("run-big", EffectKeys.promptInput("run-big")).isEmpty(),
                "a prompt over the cap is not journaled");
        assertTrue(app.spine().recordPromptInput(context, seed("small", "alice")),
                "one under the cap is");
    }

    @Test
    void aJournalAtItsCapRejectsTheSeedAndTheRunGoesOn() {
        var full = new InMemoryEffectJournal(10, 1);
        var spine = new DurableRunSpine(full, new org.atmosphere.ai.resume.DurableRunConfig(
                true, Duration.ofMinutes(5), true), "node-a", null, (tick, period) -> () -> { });
        var context = spine.beginDrive("run-full", "alice", DurableEndpointHarness.PATH).orElseThrow();
        full.appendPending("run-full", org.atmosphere.ai.resume.EffectKind.TOOL_CALL, "k", "d");

        assertFalse(spine.recordPromptInput(context, seed("hello", "alice")),
                "a rejected seed is reported, not thrown into the turn");
    }

    private static EffectRecord.PromptSeed seed(String message, String user) {
        return new EffectRecord.PromptSeed(message, "conn-1", "conv-1", user,
                DurableEndpointHarness.PATH, null, EffectKeys.sha256Hex());
    }

    @AiEndpoint(path = DurableEndpointHarness.PATH)
    static final class StreamingEndpoint {

        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            PROMPT_THREAD.set(Thread.currentThread());
            RUN_ID.set(session.runId().orElseThrow());
            session.stream(message);
        }
    }

    /** A seed an earlier version recorded says nothing of whose the conversation is, and one recorded now tells it more. */
    @Test
    void aSeedIsReadWithoutTheOwnerItLacksAndWithAFieldItDoesNotKnow() {
        var recorded = "{\"message\":\"hi\",\"memoryKey\":\"conn-1\",\"conversationId\":\"conv-1\","
                + "\"userId\":\"alice\",\"endpointPath\":\"/chat\",\"model\":null,\"toolsDigest\":null";
        assertEquals(new EffectRecord.PromptSeed("hi", "conn-1", "conv-1", "alice", "/chat", null, null),
                PromptSeeds.deserialize(recorded + "}"));
        assertEquals("conn-1", PromptSeeds.deserialize(recorded + ",\"later\":\"x\"}").memoryKey());
    }
}
