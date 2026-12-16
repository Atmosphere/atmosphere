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
package org.atmosphere.checkpoint;

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiMetrics;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.InMemoryConversationMemory;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.ai.resume.DurableRunConfig;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A model turn recorded in the crash-durable SQLite effect journal survives
 * the process: a resume on another node, after the journal is reopened,
 * replays the turn without calling the model.
 */
class ModelTurnSqliteJournalTest {

    private static final String RUN = "run-sqlite-turn";
    private static final String USER = "alice";

    @TempDir
    Path tempDir;

    @Test
    void aModelTurnCommittedInSqliteIsReplayedAfterARestart() {
        var path = tempDir.resolve("runs.db");
        var config = new DurableRunConfig(true, Duration.ofMinutes(5), true);
        // Close to the 1 MiB bound per turn, in several frames.
        var chunk = "a model answer of some length ".repeat(1_000);
        var runtime = new CountingRuntime(chunk, 30);
        var expected = chunk.repeat(30);

        try (var journal = new SqliteEffectJournal(path)) {
            var spine = new DurableRunSpine(journal, config, "node-a", null, (tick, period) -> () -> { });
            var first = spine.beginDrive(RUN, USER, "/chat").orElseThrow();
            spine.recordPromptInput(first, new EffectRecord.PromptSeed("hi", "m", "c", USER, "/chat", null, null));
            var sink = new ScopedSink(first);
            pipeline(runtime).execute("client-1", "hi", sink);
            assertEquals(expected, sink.text.toString());
            var record = journal.fold(RUN).stream()
                    .filter(e -> e.kind() == EffectKind.MODEL_TURN).findFirst().orElseThrow();
            assertEquals(EffectStatus.COMMITTED, record.status(), "the turn is committed in SQLite");
            // The node dies: its lease is gone, the run is not finished.
            journal.releaseLease(RUN, "node-a");
        }

        try (var reopened = new SqliteEffectJournal(path)) {
            var outcome = new DurableRunSpine(reopened, config, "node-b", null, (tick, period) -> () -> { })
                    .beginResume(RUN, USER);
            var resumed = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class, outcome).context();
            var committed = reopened.lookupCommitted(RUN, EffectKeys.modelTurn(RUN, 0)).orElseThrow();
            assertEquals(committed.resultPayload().getBytes(StandardCharsets.UTF_8).length,
                    resumed.modelTurnBytes(), "the resume counts the run's recorded turns");
            var sink = new ScopedSink(resumed);

            pipeline(runtime).execute("client-1", "hi", sink);

            assertEquals(1, runtime.calls.get(), "the turn is replayed, the model is not called again");
            assertEquals(expected, sink.text.toString());
            assertTrue(sink.completed, "the replay ends the turn as the live one did");
        }
    }

    /**
     * A turn whose drive failed keeps, in SQLite too, the request it was
     * recorded for: a resume after a restart that sends another message runs
     * live without committing that answer under the failed record, so a later
     * drive sending the first message is not answered with it.
     */
    @Test
    void aFailedTurnReDrivenWithAnotherMessageIsNotCommittedUnderTheFirstRequest() {
        var path = tempDir.resolve("runs.db");
        var config = new DurableRunConfig(true, Duration.ofMinutes(5), true);
        var runtime = new EchoRuntime(1);
        var key = EffectKeys.modelTurn(RUN, 0);

        try (var journal = new SqliteEffectJournal(path)) {
            var spine = new DurableRunSpine(journal, config, "node-a", null, (tick, period) -> () -> { });
            var first = spine.beginDrive(RUN, USER, "/chat").orElseThrow();
            spine.recordPromptInput(first, new EffectRecord.PromptSeed("hi", "m", "c", USER, "/chat", null, null));
            try {
                pipeline(runtime).execute("client-1", "what time is it?", new ScopedSink(first));
            } catch (RuntimeException expected) {
                // The pipeline rethrows what failed its turn.
            }
            assertEquals(EffectStatus.FAILED, modelTurn(journal, key).status());
            journal.releaseLease(RUN, "node-a");
        }

        try (var reopened = new SqliteEffectJournal(path)) {
            var spine = new DurableRunSpine(reopened, config, "node-b", null, (tick, period) -> () -> { });
            var resumed = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                    spine.beginResume(RUN, USER)).context();
            var other = new ScopedSink(resumed);
            pipeline(runtime).execute("client-1", "what day is it?", other);
            assertEquals("answer to what day is it?", other.text.toString());
            var record = modelTurn(reopened, key);
            assertEquals(EffectStatus.FAILED, record.status(),
                    "the answer to another message is not committed under the failed turn's record");
            assertEquals(EffectKeys.sha256Hex("model", "what time is it?", USER), record.requestDigest());

            reopened.releaseLease(RUN, "node-b");
            var nodeC = new DurableRunSpine(reopened, config, "node-c", null, (tick, period) -> () -> { });
            var again = new ScopedSink(assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                    nodeC.beginResume(RUN, USER)).context());
            pipeline(runtime).execute("client-1", "what time is it?", again);
            assertEquals(3, runtime.calls.get(), "the first message is not answered from another one's record");
            assertEquals("answer to what time is it?", again.text.toString());
        }
    }

    /**
     * The memory writes of a turn are recorded in SQLite too: a resume on
     * another node, after the journal is reopened, replays the turn without
     * writing its exchange to the conversation memory again.
     */
    @Test
    void aTurnsMemoryWritesRecordedInSqliteAreNotWrittenAgainAfterARestart() {
        var path = tempDir.resolve("runs.db");
        var config = new DurableRunConfig(true, Duration.ofMinutes(5), true);
        var runtime = new EchoRuntime(0);
        // The conversation store the nodes share.
        var memory = new InMemoryConversationMemory();

        try (var journal = new SqliteEffectJournal(path)) {
            var spine = new DurableRunSpine(journal, config, "node-a", null, (tick, period) -> () -> { });
            var first = spine.beginDrive(RUN, USER, "/chat").orElseThrow();
            spine.recordPromptInput(first, new EffectRecord.PromptSeed("hi", "m", "c", USER, "/chat", null, null));
            pipeline(runtime, memory).execute("client-1", "what time is it?", new ScopedSink(first));
            assertEquals(2, journal.fold(RUN).stream()
                    .filter(e -> e.kind() == EffectKind.MEMORY_WRITE && e.status() == EffectStatus.COMMITTED)
                    .count(), "both writes are committed in SQLite");
            journal.releaseLease(RUN, "node-a"); // the node dies
        }

        try (var reopened = new SqliteEffectJournal(path)) {
            var spine = new DurableRunSpine(reopened, config, "node-b", null, (tick, period) -> () -> { });
            var resumed = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                    spine.beginResume(RUN, USER)).context();
            var sink = new ScopedSink(resumed);

            pipeline(runtime, memory).execute("client-1", "what time is it?", sink);

            assertEquals(1, runtime.calls.get(), "the turn is replayed");
            assertEquals("answer to what time is it?", sink.text.toString());
            assertEquals(List.of("what time is it?", "answer to what time is it?"),
                    memory.getHistory("client-1").stream().map(ChatMessage::content).toList(),
                    "the exchange is in the memory once");
        }
    }

    private static EffectRecord modelTurn(SqliteEffectJournal journal, String key) {
        return journal.fold(RUN).stream()
                .filter(e -> e.kind() == EffectKind.MODEL_TURN && e.idempotencyKey().equals(key))
                .findFirst().orElseThrow();
    }

    private static AiPipeline pipeline(AgentRuntime runtime) {
        return pipeline(runtime, null);
    }

    private static AiPipeline pipeline(AgentRuntime runtime, InMemoryConversationMemory memory) {
        return new AiPipeline(runtime, "sys", "model", memory, null, List.of(), List.of(), AiMetrics.NOOP);
    }

    /** Streams {@code chunk} {@code times} times, counting its model calls. */
    private static final class CountingRuntime implements AgentRuntime {
        private final String chunk;
        private final int times;
        final AtomicInteger calls = new AtomicInteger();

        CountingRuntime(String chunk, int times) {
            this.chunk = chunk;
            this.times = times;
        }

        @Override
        public String name() {
            return "counting";
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public void configure(AiConfig.LlmSettings settings) {
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            calls.incrementAndGet();
            for (int i = 0; i < times; i++) {
                session.send(chunk);
            }
            session.complete();
        }
    }

    /** Answers with the message it is sent, after failing its first {@code failures} calls. */
    private static final class EchoRuntime implements AgentRuntime {
        private final AtomicInteger failures;
        final AtomicInteger calls = new AtomicInteger();

        EchoRuntime(int failures) {
            this.failures = new AtomicInteger(failures);
        }

        @Override
        public String name() {
            return "echo";
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public void configure(AiConfig.LlmSettings settings) {
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            calls.incrementAndGet();
            if (failures.getAndDecrement() > 0) {
                session.error(new IllegalStateException("provider down"));
                return;
            }
            session.send("answer to " + context.message());
            session.complete();
        }
    }

    /** A client session carrying a run's durable scope. */
    private static final class ScopedSink implements StreamingSession {
        private final DurableRunContext context;
        private final StringBuilder text = new StringBuilder();
        private volatile boolean completed;
        private volatile boolean closed;

        ScopedSink(DurableRunContext context) {
            this.context = context;
        }

        @Override
        public Map<Class<?>, Object> injectables() {
            return Map.of(DurableRunContext.class, context);
        }

        @Override
        public Optional<String> runId() {
            return Optional.of(context.runId());
        }

        @Override
        public String sessionId() {
            return "sink";
        }

        @Override
        public void send(String chunk) {
            text.append(chunk);
        }

        @Override
        public void sendMetadata(String key, Object value) {
        }

        @Override
        public void progress(String message) {
        }

        @Override
        public void complete() {
            completed = true;
            closed = true;
        }

        @Override
        public void complete(String summary) {
            completed = true;
            closed = true;
        }

        @Override
        public void error(Throwable t) {
            closed = true;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }
    }
}
