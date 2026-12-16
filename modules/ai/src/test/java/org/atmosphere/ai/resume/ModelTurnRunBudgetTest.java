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
package org.atmosphere.ai.resume;

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiMetrics;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.StreamingSession;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * A run's model-turn records are bounded in all ({@link ModelTurnMemo#MAX_RUN_BYTES}),
 * and a resumed drive counts what the run committed before it: a resume's
 * scope starts from the bytes in the run's history, not from zero, so a run
 * crashed and resumed again and again cannot outgrow the bound.
 */
class ModelTurnRunBudgetTest {

    private static final String RUN = "run-budget";
    private static final String USER = "alice";

    @Test
    void aResumedDriveCountsTheModelTurnsTheRunCommittedBefore() {
        var journal = new InMemoryEffectJournal();
        var config = new DurableRunConfig(true, Duration.ofMinutes(5), true);
        var firstNode = new DurableRunSpine(journal, config, "node-a", null, (tick, period) -> () -> { });
        var first = firstNode.beginDrive(RUN, USER, "/chat").orElseThrow();
        firstNode.recordPromptInput(first, new EffectRecord.PromptSeed("hi", "m", "c", USER, "/chat", null, null));
        var committed = "y".repeat((int) ModelTurnMemo.MAX_RUN_BYTES - 100);
        var key = EffectKeys.modelTurn(RUN, 7);
        journal.appendPending(RUN, EffectKind.MODEL_TURN, key, "digest");
        journal.commit(RUN, key, committed);
        // The node dies: its lease is gone, the run is not finished.
        journal.releaseLease(RUN, "node-a");

        var outcome = new DurableRunSpine(journal, config, "node-b", null, (tick, period) -> () -> { }).beginResume(RUN, USER);
        var resumed = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class, outcome).context();

        assertEquals(committed.length(), resumed.modelTurnBytes(), "the resume starts from the run's history");

        // A turn of the resumed drive that does not fit what is left runs, and is not recorded.
        var answer = "z".repeat(500);
        var pipeline = new AiPipeline(new AnsweringRuntime(answer), "sys", "model", null, null,
                List.of(), List.of(), AiMetrics.NOOP);
        var sink = new ScopedSink(resumed);
        pipeline.execute("client-1", "hi", sink);

        assertEquals(answer, sink.text.toString(), "the turn ran");
        var record = journal.fold(RUN).stream()
                .filter(e -> e.idempotencyKey().equals(EffectKeys.modelTurn(RUN, 0)))
                .findFirst().orElseThrow();
        assertEquals(EffectStatus.FAILED, record.status(), "the turn past the run's bound is not committed");
        assertEquals(committed.length(), resumed.modelTurnBytes(), "nothing was reserved for it");
    }

    /** A runtime answering every message with the same text. */
    private record AnsweringRuntime(String answer) implements AgentRuntime {
        @Override
        public String name() {
            return "answering";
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
            session.send(answer);
            session.complete();
        }
    }

    /** A client session carrying a run's durable scope. */
    private static final class ScopedSink implements StreamingSession {
        private final DurableRunContext context;
        private final StringBuilder text = new StringBuilder();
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
            closed = true;
        }

        @Override
        public void complete(String summary) {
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
