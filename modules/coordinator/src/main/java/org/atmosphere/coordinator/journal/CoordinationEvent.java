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
package org.atmosphere.coordinator.journal;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * Sealed event hierarchy for coordination execution journaling. Each variant
 * captures a distinct lifecycle moment in an agent coordination.
 */
public sealed interface CoordinationEvent {

    String coordinationId();

    Instant timestamp();

    /** Returns a single-line human-readable log representation of this event. */
    String toLogLine();

    record CoordinationStarted(
            String coordinationId,
            String coordinatorName,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "START  " + coordinatorName;
        }
    }

    record AgentDispatched(
            String coordinationId,
            String agentName,
            String skill,
            Map<String, Object> args,
            Instant timestamp
    ) implements CoordinationEvent {
        public AgentDispatched {
            args = args != null ? Map.copyOf(args) : Map.of();
        }

        @Override
        public String toLogLine() {
            return "DISPATCH  " + agentName + " -> " + skill;
        }
    }

    record AgentCompleted(
            String coordinationId,
            String agentName,
            String skill,
            String resultText,
            Duration duration,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "DONE  " + agentName + " (" + duration.toMillis() + "ms)";
        }
    }

    record AgentFailed(
            String coordinationId,
            String agentName,
            String skill,
            String error,
            Duration duration,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "FAILED  " + agentName + ": " + error;
        }
    }

    /**
     * A dispatch its coordinator cancelled while it was still running, and
     * whose cancel reached it: a loser of a gathered fan-out
     * ({@code AgentFleet.parallel(Gather, ...)}) or a
     * {@code parallelCancellable} handle the coordinator cancelled. Its result,
     * if the agent still produced one, was discarded. Recorded as a child of
     * the branch's {@link AgentDispatched}.
     */
    record AgentSuperseded(
            String coordinationId,
            String agentName,
            String skill,
            Duration duration,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "SUPERSEDED  " + agentName + " (" + duration.toMillis() + "ms)";
        }
    }

    /**
     * An agent result was evaluated. {@code skipped} marks an evaluation that
     * did not take place (no judge, a failed judge call, an answer without a
     * score): its {@code score} carries no information and renders as skipped.
     */
    record AgentEvaluated(
            String coordinationId,
            String agentName,
            String evaluatorName,
            double score,
            boolean passed,
            String reason,
            Instant timestamp,
            boolean skipped
    ) implements CoordinationEvent {
        /** An evaluation that took place (journals written before {@code skipped} existed). */
        public AgentEvaluated(String coordinationId, String agentName, String evaluatorName,
                              double score, boolean passed, String reason, Instant timestamp) {
            this(coordinationId, agentName, evaluatorName, score, passed, reason, timestamp, false);
        }

        @Override
        public String toLogLine() {
            var detail = skipped ? "skipped" : String.format("%.1f", score);
            if (reason != null && !reason.isEmpty()) {
                detail += " — " + (reason.length() > 60
                        ? reason.substring(0, 60) + "..." : reason);
            }
            return "EVAL  " + agentName + " [" + evaluatorName + "] " + detail;
        }
    }

    record AgentHandoff(
            String coordinationId,
            String fromAgent,
            String toAgent,
            String reason,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "HANDOFF  " + fromAgent + " -> " + toAgent
                    + (reason != null ? " (" + reason + ")" : "");
        }
    }

    record RouteEvaluated(
            String coordinationId,
            String inputAgent,
            int matchedRouteIndex,
            String selectedAgent,
            boolean matched,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return matched
                    ? "ROUTE  " + inputAgent + " -> route[" + matchedRouteIndex + "] -> " + selectedAgent
                    : "ROUTE  " + inputAgent + " -> no match (fallback)";
        }
    }

    record CoordinationCompleted(
            String coordinationId,
            Duration totalDuration,
            int agentCallCount,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "COMPLETE  " + agentCallCount + " calls in " + totalDuration.toMillis() + "ms";
        }
    }

    /**
     * An agent's activity state changed (e.g., thinking, executing, retrying).
     * Provides observability into what agents are doing during a coordination.
     */
    record AgentActivityChanged(
            String coordinationId,
            String agentName,
            String activityType,
            String detail,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "ACTIVITY  " + agentName + " -> " + activityType
                    + (detail != null && !detail.isEmpty() ? " (" + detail + ")" : "");
        }
    }

    /**
     * An agent's circuit breaker state changed (e.g., CLOSED to OPEN).
     */
    record CircuitStateChanged(
            String coordinationId,
            String agentName,
            String fromState,
            String toState,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "CIRCUIT  " + agentName + " " + fromState + " -> " + toState;
        }
    }

    /**
     * Signed commitment record — emitted on cross-agent dispatch when a
     * {@link org.atmosphere.coordinator.commitment.CommitmentSigner} is
     * installed. The signed record is the verifiable trace-of-dispatch
     * downstream consumers (admin console, SIEM, audit pipelines) use to
     * confirm the coordinator's decision was produced by the expected
     * key. Drops back to unsigned if no signer is installed (no event is
     * emitted — callers test for the signer before recording).
     *
     * <p><b>Schema stability:</b> the record schema may migrate by 2026-Q4
     * after standards-track convergence with W3C CCG + AP2 + Visa TAP.</p>
     */
    record CommitmentRecorded(
            String coordinationId,
            org.atmosphere.coordinator.commitment.CommitmentRecord record,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "COMMIT  " + record.subject() + " (" + record.outcome()
                    + ", " + record.proof().scheme() + " keyId=" + record.proof().keyId()
                    + ")";
        }
    }

    /**
     * A new coordination forked off an existing one at a specific event.
     * {@link #parentCoordinationId} and {@link #parentEventId} identify the
     * branch point; {@link #coordinationId} is the new (forked) coordination.
     * Emitted by {@code CoordinationFork} when a what-if branch is created
     * from a prior decision point.
     */
    record ForkCreated(
            String coordinationId,
            String parentCoordinationId,
            String parentEventId,
            String reason,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "FORK  from " + parentCoordinationId + "@" + parentEventId
                    + (reason != null && !reason.isEmpty() ? " (" + reason + ")" : "");
        }
    }

    /**
     * A step of a plan run by {@code AgentFleet.execute} started.
     * {@code stepPath} is the step's label path ({@code label}, or
     * {@code conditional/then/label} inside a conditional's arm);
     * {@code kind} is {@code delegate}, {@code fan-out}, {@code conditional}
     * or {@code human-gate}.
     */
    record StepEntered(
            String coordinationId,
            String stepPath,
            String kind,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "STEP  " + stepPath + " (" + kind + ")";
        }
    }

    /**
     * A step of a plan run by {@code AgentFleet.execute} settled.
     * {@code outcome} is {@code completed}, the arm a conditional took
     * ({@code then} / {@code else}), {@code approved}, or {@code failed: }
     * followed by why the step stopped the plan.
     */
    record StepSettled(
            String coordinationId,
            String stepPath,
            String outcome,
            Instant timestamp
    ) implements CoordinationEvent {
        @Override
        public String toLogLine() {
            return "STEP-SETTLED  " + stepPath + ": " + outcome;
        }
    }
}
