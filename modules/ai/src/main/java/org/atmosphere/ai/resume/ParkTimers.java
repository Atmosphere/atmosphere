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

import java.time.Instant;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Durable wake-up timers for the runs of one application that parked on a
 * human's question ({@code HumanDesk}): one timer per parked run, firing at
 * the question's deadline, kept across a restart. The host that owns the
 * timer service implements it over that service and
 * {@linkplain DurableRuns#installParkTimers installs} it on the application;
 * an application with none never parks a run, its questions wait live.
 *
 * <p>A timer fires at most once and is not retried: the handler re-arms
 * ({@link #rearm}) whatever it cannot finish yet. Firing hands the work off;
 * the handler must not block the thread it is called on.</p>
 *
 * @since 4.0
 */
public interface ParkTimers {

    /** The timer kind parked runs are woken under. */
    String KIND = "human-input-park";

    /**
     * A wake-up timer of a parked run.
     *
     * @param runId        the parked run
     * @param endpointPath the {@code @AiEndpoint} path its body is re-driven on
     * @param fireAt       when it fires
     * @param attempt      how many times it was re-armed after firing, from 0
     */
    record Armed(String runId, String endpointPath, Instant fireAt, int attempt) {
        public Armed {
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(endpointPath, "endpointPath");
            Objects.requireNonNull(fireAt, "fireAt");
            if (attempt < 0) {
                throw new IllegalArgumentException("attempt must not be negative: " + attempt);
            }
        }
    }

    /** The id of the timer of {@code runId}: one per run, so arming it again replaces it. */
    static String timerId(String runId) {
        return KIND + "/" + Objects.requireNonNull(runId, "runId");
    }

    /**
     * Arm, or replace, the timer of {@code runId} to fire at {@code fireAt},
     * persisted before this returns.
     *
     * @throws RuntimeException when the timer cannot be stored (the store is
     *         full or cannot be written): the run does not park
     */
    void arm(String runId, String endpointPath, Instant fireAt);

    /**
     * Arm the timer {@code fired} again, to fire at {@code fireAt}, its
     * {@linkplain Armed#attempt() attempt} one more.
     */
    void rearm(Armed fired, Instant fireAt);

    /**
     * Cancel the timer of {@code runId}.
     *
     * @return whether a timer was armed
     */
    boolean cancel(String runId);

    /**
     * Whether these timers fire now: the service behind them started and is
     * not closed. A run parks only while they do
     * ({@link DurableRuns#parkingAvailable()}), so a question is never left
     * on a timer that cannot fire.
     */
    boolean running();

    /**
     * Route every fire to {@code handler}, in place of the one routed before;
     * {@code null} removes it. A timer firing with no handler is re-armed
     * shortly after rather than lost.
     */
    void onFire(Consumer<Armed> handler);
}
