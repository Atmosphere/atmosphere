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
package org.atmosphere.ai;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A {@link StreamingSession} decorator that captures timing information and
 * streaming text counts, then reports them to an {@link AiMetrics} implementation
 * when the session completes or errors.
 *
 * <p>This decorator tracks:</p>
 * <ul>
 *   <li>Start time (set when the session is created)</li>
 *   <li>Time of first streaming text (set on the first {@link #send(String)} call)</li>
 *   <li>Streaming text count (number of {@link #send(String)} calls)</li>
 *   <li>End time (set on {@link #complete()} or {@link #error(Throwable)})</li>
 *   <li>Active session lifecycle (via {@link AiMetrics#sessionStarted} / {@link AiMetrics#sessionEnded})</li>
 * </ul>
 *
 * <p>Follows the same wrapping pattern as {@link MemoryCapturingSession} and
 * {@link MetricsCapturingSession}.</p>
 *
 * <p>It meters the whole {@code @Prompt} turn: the prompt count, the latency
 * timers, the streaming text count and the error are recorded here once per
 * turn, whether the turn reached a runtime or not. A
 * {@link MetricsCapturingSession} composed above it for a model call of the
 * same turn finds it with {@link #under(StreamingSession)} and leaves those
 * meters to it, so a turn is not counted twice.</p>
 */
public class TracingCapturingSession extends DelegatingStreamingSession {

    private final AiMetrics metrics;
    private final String model;
    private final Instant startTime;
    private volatile Instant firstStreamingTextTime;
    private int streamingTextCount;
    /** Set when the turn ended without a model call (an intent-routed handler or human route). */
    private volatile boolean withoutModel;
    /**
     * Set by the first terminal call: a turn can be ended twice (the
     * {@code @Prompt} watchdog's timeout, then the error the interrupted
     * {@code @Prompt} throws), and its end is recorded once, so
     * {@link AiMetrics#sessionStarted} stays balanced and the error is counted once.
     */
    private final AtomicBoolean ended = new AtomicBoolean();

    public TracingCapturingSession(StreamingSession delegate, AiMetrics metrics, String model) {
        super(delegate);
        this.metrics = metrics;
        this.model = model != null ? model : "unknown";
        this.startTime = Instant.now();
        metrics.sessionStarted(this.model);
    }

    @Override
    public void send(String text) {
        if (firstStreamingTextTime == null) {
            firstStreamingTextTime = Instant.now();
        }
        streamingTextCount++;
        delegate.send(text);
    }

    @Override
    public void complete() {
        if (ended.compareAndSet(false, true)) {
            reportMetrics();
        }
        delegate.complete();
    }

    @Override
    public void complete(String summary) {
        if (ended.compareAndSet(false, true)) {
            reportMetrics();
        }
        delegate.complete(summary);
    }

    @Override
    public void error(Throwable t) {
        if (ended.compareAndSet(false, true)) {
            if (!withoutModel) {
                metrics.recordError(model, classifyError(t));
            }
            metrics.sessionEnded(model);
        }
        delegate.error(t);
    }

    @Override
    public void emit(AiEvent event) {
        if (event instanceof AiEvent.TextDelta) {
            if (firstStreamingTextTime == null) {
                firstStreamingTextTime = Instant.now();
            }
            streamingTextCount++;
        }
        delegate.emit(event);
    }

    /**
     * Return the number of streaming text chunks sent so far.
     *
     * @return streaming text count
     */
    int streamingTextCount() {
        return streamingTextCount;
    }

    /**
     * Return the time of the first streaming text, or {@code null} if no text has been sent.
     *
     * @return first streaming text time, or null
     */
    Instant firstStreamingTextTime() {
        return firstStreamingTextTime;
    }

    /**
     * Return the start time of this session.
     *
     * @return session start time
     */
    Instant startTime() {
        return startTime;
    }

    /**
     * Mark this turn as answered without calling the model — intent routing
     * sent it to a deterministic handler or the human route, or cancelled it.
     * Its latency, text usage and error are then not recorded under the model
     * tag, as {@link AiPipeline} records none for such a turn; the session is
     * still counted as ended, so {@link AiMetrics#sessionStarted} stays balanced.
     */
    void noModelCall() {
        this.withoutModel = true;
    }

    /**
     * The tracing session metering the turn {@code session} writes to, when
     * one sits under it: the walk goes through the delegating decorators and
     * the turn's {@link AiStreamingSession}.
     *
     * @param session the session a dispatch writes to
     * @return the turn's tracing session, or empty when none meters the turn
     */
    static Optional<TracingCapturingSession> under(StreamingSession session) {
        var current = session;
        // Bounded walk: a decorator chain is a handful of layers deep.
        for (var depth = 0; current != null && depth < 32; depth++) {
            if (current instanceof TracingCapturingSession tracing) {
                return Optional.of(tracing);
            }
            current = switch (current) {
                case AiStreamingSession streaming -> streaming.delegate();
                case DelegatingStreamingSession delegating -> delegating.delegate;
                default -> null;
            };
        }
        return Optional.empty();
    }

    private void reportMetrics() {
        if (withoutModel) {
            metrics.sessionEnded(model);
            return;
        }
        var now = Instant.now();
        var ttft = firstStreamingTextTime != null
                ? Duration.between(startTime, firstStreamingTextTime)
                : Duration.between(startTime, now);
        var total = Duration.between(startTime, now);
        metrics.recordLatency(model, ttft, total);

        if (streamingTextCount > 0) {
            metrics.recordStreamingTextUsage(model, 0, streamingTextCount);
        }
        metrics.sessionEnded(model);
    }

    private static String classifyError(Throwable t) {
        // Same delegation as MetricsCapturingSession.classifyError — one
        // classifier feeds metrics, retry, and routing (Mode Parity).
        return ProviderErrorClassifier.errorType(t);
    }
}
