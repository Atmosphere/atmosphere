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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Verified-plan AST root. A {@code Workflow} is a list of
 * {@link WorkflowStep}s executed in order; downstream steps may reference
 * the bound results of earlier steps via {@link SymRef}.
 *
 * <p>The {@code goal} field carries the user-facing intent that produced
 * this plan (a one-line summary of the user's prompt). Verifiers ignore
 * it; it surfaces in execution traces and audit logs to make plans
 * grep-friendly.</p>
 *
 * <p>The binding head {@value #INPUT_BINDING} is reserved for the caller's
 * input: a reference such as {@code @input.company} is always in scope, and
 * no step may bind {@value #INPUT_BINDING}.</p>
 *
 * <p>{@link #of(String)} builds a workflow in code:</p>
 * <pre>{@code
 * Workflow plan = Workflow.of("Assess a company")
 *         .fanOut("research", FanOutNode.Rule.all(),
 *                 Workflow.branch("market", "analyze", Map.of("company", Workflow.ref("input.company")), "market"),
 *                 Workflow.branch("finance", "analyze", Map.of("company", Workflow.ref("input.company")), "finance"))
 *         .delegate("risk", "score", Map.of("findings", Workflow.ref("research")), "risk", null)
 *         .when("risk.score >= 80", then -> then.approve("Proceed with a high-risk company?", null))
 *         .build();
 * }</pre>
 *
 * @param goal  short description of what this workflow is meant to
 *              accomplish; non-blank.
 * @param steps the ordered list of steps; defensively copied.
 */
public record Workflow(String goal, List<WorkflowStep> steps) {

    /** The reserved binding head that names the caller's input. */
    public static final String INPUT_BINDING = "input";

    public Workflow {
        Objects.requireNonNull(goal, "goal");
        if (goal.isBlank()) {
            throw new IllegalArgumentException("goal must not be blank");
        }
        Objects.requireNonNull(steps, "steps");
        steps = List.copyOf(steps);
    }

    /** Start building a workflow for {@code goal}. */
    public static Builder of(String goal) {
        Objects.requireNonNull(goal, "goal");
        return new Builder(goal, new HashSet<>());
    }

    /** A symbolic reference to a binding or a path into one, e.g. {@code risk.score}. */
    public static SymRef ref(String path) {
        return new SymRef(path);
    }

    /** A fan-out branch: one delegate keyed by {@code binding}. */
    public static DelegateNode branch(String agent, String skill, Map<String, ?> arguments, String binding) {
        return branch(agent, skill, arguments, binding, null);
    }

    /** A fan-out branch whose agent returns {@code outputType}. */
    public static DelegateNode branch(String agent, String skill, Map<String, ?> arguments,
                                      String binding, Class<?> outputType) {
        return new DelegateNode(agent, skill, copy(arguments), binding,
                outputType == null ? null : outputType.getName());
    }

    private static Map<String, Object> copy(Map<String, ?> arguments) {
        return arguments == null ? Map.of() : new LinkedHashMap<>(arguments);
    }

    /**
     * Fluent factory over the record: each method appends one step. A step
     * without an explicit label is labelled after its binding, or
     * {@code step-<n>} when it binds nothing; labels are unique across the
     * whole workflow, nested arms included.
     */
    public static final class Builder {

        private final String goal;
        private final Set<String> labels;
        private final List<WorkflowStep> steps = new ArrayList<>();

        private Builder(String goal, Set<String> labels) {
            this.goal = goal;
            this.labels = labels;
        }

        /** Append a tool call. */
        public Builder call(String tool, Map<String, ?> arguments, String binding) {
            return call(null, tool, arguments, binding);
        }

        /** Append a tool call with an explicit label. */
        public Builder call(String label, String tool, Map<String, ?> arguments, String binding) {
            return step(label, binding, new ToolCallNode(tool, copy(arguments), binding));
        }

        /** Append a delegate whose output is text. */
        public Builder delegate(String agent, String skill, Map<String, ?> arguments, String binding) {
            return delegate(null, agent, skill, arguments, binding, null);
        }

        /** Append a delegate; {@code outputType} may be {@code null}. */
        public Builder delegate(String agent, String skill, Map<String, ?> arguments,
                                String binding, Class<?> outputType) {
            return delegate(null, agent, skill, arguments, binding, outputType);
        }

        /** Append a delegate with an explicit label; {@code outputType} may be {@code null}. */
        public Builder delegate(String label, String agent, String skill, Map<String, ?> arguments,
                                String binding, Class<?> outputType) {
            return step(label, binding, branch(agent, skill, arguments, binding, outputType));
        }

        /** Append a fan-out over {@code branches} (see {@link Workflow#branch}). */
        public Builder fanOut(String binding, FanOutNode.Rule rule, DelegateNode... branches) {
            return step(null, binding, new FanOutNode(List.of(branches), rule, binding));
        }

        /** Append a conditional with no {@code otherwise} arm. */
        public Builder when(String predicate, Consumer<Builder> then) {
            return when(predicate, then, otherwise -> { });
        }

        /** Append a conditional; each arm is built on its own builder. */
        public Builder when(String predicate, Consumer<Builder> then, Consumer<Builder> otherwise) {
            Objects.requireNonNull(then, "then");
            Objects.requireNonNull(otherwise, "otherwise");
            String label = autoLabel(null);
            var thenArm = new Builder(goal, labels);
            then.accept(thenArm);
            var elseArm = new Builder(goal, labels);
            otherwise.accept(elseArm);
            steps.add(new WorkflowStep(label,
                    new ConditionalNode(predicate, thenArm.steps, elseArm.steps)));
            return this;
        }

        /** Append an approve/deny gate; {@code timeout} {@code null} uses the desk default. */
        public Builder approve(String prompt, Duration timeout, String... reviewers) {
            return step(null, null, new HumanGateNode(prompt, timeout, List.of(reviewers)));
        }

        /**
         * Append any node under {@code label}, or a generated label when
         * {@code null}. The labels of a hand-built {@link ConditionalNode}'s
         * steps, at any depth, are registered too, so they stay unique across
         * the workflow.
         *
         * @throws IllegalArgumentException when {@code label}, or a label
         *         nested in {@code node}, is already taken
         */
        public Builder step(String label, PlanNode node) {
            return step(label, null, node);
        }

        /** Build the workflow. */
        public Workflow build() {
            return new Workflow(goal, steps);
        }

        private Builder step(String label, String binding, PlanNode node) {
            Objects.requireNonNull(node, "node");
            String resolved;
            if (label != null) {
                if (!labels.add(label)) {
                    throw new IllegalArgumentException("duplicate step label '" + label + "'");
                }
                resolved = label;
            } else {
                resolved = autoLabel(binding);
            }
            if (node instanceof ConditionalNode conditional) {
                var nested = new ArrayList<String>();
                nestedLabels(conditional, nested);
                var seen = new HashSet<String>();
                for (String n : nested) {
                    if (labels.contains(n) || !seen.add(n)) {
                        labels.remove(resolved);
                        throw new IllegalArgumentException("duplicate step label '" + n + "'");
                    }
                }
                labels.addAll(nested);
            }
            steps.add(new WorkflowStep(resolved, node));
            return this;
        }

        private static void nestedLabels(ConditionalNode conditional, List<String> out) {
            for (var arm : List.of(conditional.thenSteps(), conditional.elseSteps())) {
                for (WorkflowStep step : arm) {
                    out.add(step.label());
                    if (step.node() instanceof ConditionalNode inner) {
                        nestedLabels(inner, out);
                    }
                }
            }
        }

        private String autoLabel(String binding) {
            String base = binding != null && !binding.isBlank()
                    ? binding
                    : "step-" + (labels.size() + 1);
            String candidate = base;
            for (int n = 2; !labels.add(candidate); n++) {
                candidate = base + "-" + n;
            }
            return candidate;
        }
    }
}
