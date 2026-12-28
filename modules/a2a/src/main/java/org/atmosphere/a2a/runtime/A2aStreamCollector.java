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
package org.atmosphere.a2a.runtime;

import org.atmosphere.a2a.types.Artifact;
import org.atmosphere.a2a.types.Part;
import org.atmosphere.a2a.types.TaskState;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.AiRequest;
import org.atmosphere.ai.PipelineCaller;
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.StreamingSession;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shared {@link StreamingSession} adapter for A2A task runtimes. Collects
 * streamed text into a thread-safe buffer and writes it as the A2A task
 * result on completion. Extracted from a copy/paste pair that previously
 * lived inline in {@code AgentProcessor} and {@code CoordinatorProcessor};
 * those copies drifted to use {@code StringBuilder} vs {@code StringBuffer}
 * and both used a non-atomic {@code if (!finalized) finalized = true} guard
 * that allowed double-finalization under concurrent send/complete races.
 *
 * <p>Concurrency guarantees:</p>
 * <ul>
 *   <li>{@code send()} is safe under concurrent writes — the backing
 *       {@link StringBuffer} is synchronized.</li>
 *   <li>Completion/error is idempotent via {@link AtomicBoolean#compareAndSet} —
 *       racing {@code complete()} and {@code error()} callers cause exactly
 *       one terminal transition; the later callers are no-ops.</li>
 * </ul>
 */
public class A2aStreamCollector implements StreamingSession {

    private static final ObjectMapper DATA_MAPPER = new ObjectMapper();

    private final TaskContext taskCtx;
    private final AiPipeline pipeline;
    private final Class<?> responseType;
    private final StringBuffer buffer = new StringBuffer();
    private final CountDownLatch completionLatch = new CountDownLatch(1);
    private final AtomicBoolean finalized = new AtomicBoolean(false);
    private final AtomicBoolean errored = new AtomicBoolean(false);

    public A2aStreamCollector(TaskContext taskCtx, AiPipeline pipeline) {
        this(taskCtx, pipeline, null);
    }

    /**
     * A collector whose {@link #stream(String)} asks the pipeline for
     * {@code responseType}: the task's text is the model's JSON and the parsed
     * object is added to the task as an artifact with a data part.
     *
     * @param responseType the structured type, or {@code null} for text
     */
    public A2aStreamCollector(TaskContext taskCtx, AiPipeline pipeline, Class<?> responseType) {
        this.taskCtx = taskCtx;
        this.pipeline = pipeline;
        this.responseType = responseType;
    }

    /**
     * Who a task's turn is for: the task is the conversation, and the answer to
     * an approval it parks, itself a new task, comes from the same A2A context.
     */
    public static PipelineCaller caller(TaskContext taskCtx) {
        return new PipelineCaller(taskCtx.taskId(), null, taskCtx.contextId());
    }

    @Override
    public String sessionId() {
        return taskCtx.taskId();
    }

    @Override
    public void send(String text) {
        buffer.append(text);
        // Forward the token to the task's live streaming sink (SSE) so it is
        // delivered as the model generates it; a no-op on the unary path where
        // no sink is installed. The buffer is still the source of truth for the
        // final task result on complete().
        taskCtx.emitToken(text);
    }

    @Override
    public void stream(String message) {
        if (taskCtx.isCancelled()) {
            // A cancelled task starts no model call.
            completionLatch.countDown();
            return;
        }
        if (pipeline != null) {
            // Delegate to the AI pipeline so the message is processed through
            // the LLM and the response streams back through this collector.
            // Forward the coordinator's tape run id (carried on the incoming A2A
            // task metadata) so this fan-out child records it as parentRunId and
            // the team session replays as a tree — no-op when absent.
            var metadata = new java.util.HashMap<String, Object>();
            Object parentRun = taskCtx.metadata()
                    .get(org.atmosphere.ai.tape.TapeSupport.PARENT_RUN_METADATA_KEY);
            if (parentRun != null) {
                metadata.put(org.atmosphere.ai.tape.TapeSupport.PARENT_RUN_METADATA_KEY, parentRun);
            }
            if (responseType != null) {
                metadata.put(AiRequest.RESPONSE_TYPE_METADATA_KEY, responseType);
            }
            pipeline.execute(caller(taskCtx), message, this, Map.copyOf(metadata));
        } else {
            // Fallback: buffer the message as the response text when no
            // pipeline is available.
            buffer.append(message);
        }
    }

    @Override
    public void sendMetadata(String key, Object value) {
        // A2A Task and TaskStatusUpdateEvent both carry metadata maps —
        // propagate response metadata (model used, cache hit, budget
        // degradation) so an A2A client learns what the direct streaming
        // client learns.
        if (key != null && !key.isBlank()) {
            taskCtx.putMetadata(java.util.Map.of(key, value != null ? value : ""));
        }
    }

    /**
     * The parsed object of a structured turn becomes an artifact with a data
     * part, named after its type. The progress of the parse (the entity's
     * start, carrying its schema prompt, and each field) is not task metadata:
     * the data part carries the result. Every other event keeps its default
     * mapping.
     */
    @Override
    public void emit(AiEvent event) {
        switch (event) {
            case AiEvent.EntityComplete entity -> {
                if (entity.entity() != null) {
                    taskCtx.addArtifact(Artifact.named(entity.typeName(), "Structured response",
                            List.of(Part.data(asData(entity.entity())))));
                }
            }
            case AiEvent.EntityStart ignored -> { }
            case AiEvent.StructuredField ignored -> { }
            default -> StreamingSession.super.emit(event);
        }
    }

    /**
     * A JSON object as a map; any other JSON value under {@code "value"}. A
     * top-level field whose value is null is left out, as an absent field: a
     * data part holds no null value.
     */
    static Map<String, Object> asData(Object entity) {
        Object tree = DATA_MAPPER.convertValue(entity, Object.class);
        var data = new java.util.LinkedHashMap<String, Object>();
        if (tree instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                if (value != null) {
                    data.put(String.valueOf(key), value);
                }
            });
        } else if (tree != null) {
            data.put("value", tree);
        }
        return data;
    }

    @Override
    public void progress(String message) {
        taskCtx.updateStatus(TaskState.WORKING, message);
    }

    @Override
    public void complete() {
        if (finalized.compareAndSet(false, true)) {
            taskCtx.complete(buffer.toString());
            completionLatch.countDown();
        }
    }

    @Override
    public void complete(String summary) {
        if (finalized.compareAndSet(false, true)) {
            taskCtx.complete(summary != null ? summary : buffer.toString());
            completionLatch.countDown();
        }
    }

    @Override
    public void error(Throwable t) {
        errored.set(true);
        if (finalized.compareAndSet(false, true)) {
            if (t instanceof RunCancelledException) {
                // A run the framework cut short is a canceled task, A2A's own
                // terminal state for it, not a failed one.
                taskCtx.cancel(t.getMessage());
            } else {
                taskCtx.fail(t.getMessage());
            }
            completionLatch.countDown();
        }
    }

    @Override
    public boolean isClosed() {
        return finalized.get();
    }

    /**
     * A {@code CancelTask} cancels the turn: no tool runs and no model call
     * starts after it, and a model client streaming into this collector stops.
     */
    @Override
    public boolean isTurnCancelled() {
        return taskCtx.isCancelled() || StreamingSession.super.isTurnCancelled();
    }

    @Override
    public boolean hasErrored() {
        return errored.get();
    }

    /**
     * Wait for async completion and finalize the task if the prompt method
     * returned without calling {@code complete()} (e.g. a synchronous prompt
     * that just wrote to the session). Safe to call after the latch has
     * already counted down — the finalize check is a CAS.
     *
     * @param timeoutMs maximum milliseconds to wait
     */
    public void awaitAndFinalize(long timeoutMs) {
        try {
            completionLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (finalized.compareAndSet(false, true)) {
            taskCtx.complete(buffer.toString());
        }
    }

    /** Exposed for subclasses and tests. */
    protected final String buffer() {
        return buffer.toString();
    }

    /** Exposed for subclasses. */
    protected final TaskContext taskCtx() {
        return taskCtx;
    }

    /** Exposed for subclasses. */
    protected final AiPipeline pipeline() {
        return pipeline;
    }
}
