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
package org.atmosphere.verifier.ast;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Approve/deny gate: the plan stops until a human answers {@code prompt}.
 * The gate fails closed: a denial, a declined question, a timeout or a
 * cancellation all stop the plan, and only an explicit approval lets it
 * continue. It binds nothing.
 *
 * <p>The {@code WorkflowExecutor} does not run gates; a plan holding one
 * runs through {@code AgentFleet.execute} in {@code atmosphere-coordinator},
 * which asks the application's human desk.</p>
 *
 * @param prompt    the question put to the reviewer; non-blank.
 * @param timeout   how long to wait for an answer; {@code null} for the
 *                  desk's default, otherwise positive and at most
 *                  {@value #MAX_TIMEOUT_DAYS} days.
 * @param reviewers who may answer; empty for anyone the desk allows;
 *                  {@code null} reads as empty; defensively copied.
 */
public record HumanGateNode(String prompt, Duration timeout, List<String> reviewers) implements PlanNode {

    /** Longest timeout a gate may declare, in days. */
    public static final int MAX_TIMEOUT_DAYS = 30;

    public HumanGateNode {
        Objects.requireNonNull(prompt, "prompt");
        if (prompt.isBlank()) {
            throw new IllegalArgumentException("prompt must not be blank");
        }
        if (timeout != null) {
            if (timeout.isNegative() || timeout.isZero()) {
                throw new IllegalArgumentException("timeout must be positive: " + timeout);
            }
            if (timeout.compareTo(Duration.ofDays(MAX_TIMEOUT_DAYS)) > 0) {
                throw new IllegalArgumentException(
                        "timeout must be at most " + MAX_TIMEOUT_DAYS + " days: " + timeout);
            }
        }
        reviewers = reviewers == null ? List.of() : List.copyOf(reviewers);
        for (String reviewer : reviewers) {
            if (reviewer.isBlank()) {
                throw new IllegalArgumentException("reviewer must not be blank");
            }
        }
    }
}
