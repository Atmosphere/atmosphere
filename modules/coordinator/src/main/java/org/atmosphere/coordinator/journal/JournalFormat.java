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

import java.util.List;

/**
 * Pluggable format for rendering coordination journal events as text.
 * Implement this interface for custom formats (Grafana, OpenTelemetry, etc.).
 */
@FunctionalInterface
public interface JournalFormat {

    /** Renders the given events as a formatted string. */
    String format(List<CoordinationEvent> events);

    /** Plain-text log, one line per event. */
    JournalFormat STANDARD_LOG = new StandardLog();

    /** Markdown table with Event, Agent, Detail, and Duration columns. */
    JournalFormat MARKDOWN = new Markdown();

    /** Plain-text log format using {@link CoordinationEvent#toLogLine()}. */
    class StandardLog implements JournalFormat {
        @Override
        public String format(List<CoordinationEvent> events) {
            var sb = new StringBuilder();
            sb.append(events.size()).append(" events:\n");
            for (var event : events) {
                sb.append("  ").append(event.toLogLine()).append('\n');
            }
            return sb.toString();
        }
    }

    /** Markdown table format. */
    class Markdown implements JournalFormat {
        @Override
        public String format(List<CoordinationEvent> events) {
            var sb = new StringBuilder();
            sb.append("| Event | Agent | Detail | Duration |\n");
            sb.append("|-------|-------|--------|----------|\n");
            for (var event : events) {
                switch (event) {
                    case CoordinationEvent.CoordinationStarted e ->
                            row(sb, "START", "\u2014", e.coordinatorName(), "\u2014");
                    case CoordinationEvent.AgentDispatched e ->
                            row(sb, "DISPATCH", e.agentName(), e.skill(), "\u2014");
                    case CoordinationEvent.AgentCompleted e ->
                            row(sb, "DONE", e.agentName(), e.skill(),
                                    e.duration().toMillis() + "ms");
                    case CoordinationEvent.AgentFailed e ->
                            row(sb, "FAILED", e.agentName(), e.error(),
                                    e.duration().toMillis() + "ms");
                    case CoordinationEvent.AgentSuperseded e ->
                            row(sb, "SUPERSEDED", e.agentName(), e.skill(),
                                    e.duration().toMillis() + "ms");
                    case CoordinationEvent.AgentEvaluated e -> {
                        var detail = e.skipped()
                                ? String.format("[%s] skipped", e.evaluatorName())
                                : String.format("[%s] %.1f", e.evaluatorName(), e.score());
                        if (e.reason() != null && !e.reason().isEmpty()) {
                            var reason = e.reason().length() > 50
                                    ? e.reason().substring(0, 50) + "..." : e.reason();
                            detail += " — " + reason;
                        }
                        row(sb, "EVAL", e.agentName(), detail,
                                e.skipped() ? "SKIPPED" : e.passed() ? "PASS" : "FAIL");
                    }
                    case CoordinationEvent.AgentHandoff e ->
                            row(sb, "HANDOFF", e.fromAgent(),
                                    e.toAgent() + " (" + e.reason() + ")", "\u2014");
                    case CoordinationEvent.RouteEvaluated e ->
                            row(sb, "ROUTE", e.inputAgent(),
                                    e.matched()
                                            ? "route[" + e.matchedRouteIndex() + "] -> " + e.selectedAgent()
                                            : "no match",
                                    "\u2014");
                    case CoordinationEvent.CoordinationCompleted e ->
                            row(sb, "COMPLETE", "\u2014", e.agentCallCount() + " calls",
                                    e.totalDuration().toMillis() + "ms");
                    case CoordinationEvent.AgentActivityChanged e ->
                            row(sb, "ACTIVITY", e.agentName(), e.activityType()
                                    + (e.detail() != null ? ": " + e.detail() : ""), "\u2014");
                    case CoordinationEvent.CircuitStateChanged e ->
                            row(sb, "CIRCUIT", e.agentName(),
                                    e.fromState() + " -> " + e.toState(), "\u2014");
                    case CoordinationEvent.CommitmentRecorded e ->
                            row(sb, "COMMIT", e.record().subject(),
                                    e.record().outcome() + " (" + e.record().proof().scheme()
                                            + " keyId=" + e.record().proof().keyId() + ")",
                                    "\u2014");
                    case CoordinationEvent.ForkCreated e ->
                            row(sb, "FORK", "\u2014",
                                    "from " + e.parentCoordinationId() + "@" + e.parentEventId()
                                            + (e.reason() != null && !e.reason().isEmpty()
                                                    ? " (" + e.reason() + ")" : ""),
                                    "\u2014");
                    case CoordinationEvent.StepEntered e ->
                            row(sb, "STEP", "\u2014", e.stepPath() + " (" + e.kind() + ")", "\u2014");
                    case CoordinationEvent.StepSettled e ->
                            row(sb, "STEP-SETTLED", "\u2014", e.stepPath() + ": " + e.outcome(), "\u2014");
                }
            }
            return sb.toString();
        }

        private static void row(StringBuilder sb, String event, String agent,
                                String detail, String duration) {
            sb.append("| ").append(event)
                    .append(" | ").append(agent)
                    .append(" | ").append(detail)
                    .append(" | ").append(duration)
                    .append(" |\n");
        }
    }
}
