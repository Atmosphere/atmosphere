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

import org.atmosphere.verifier.policy.Condition;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * Runs several delegates concurrently and gathers their outputs under one
 * binding. Each branch is a single {@link DelegateNode}; its
 * {@code resultBinding} is the branch key and is required and distinct.
 *
 * <p><strong>Scope.</strong> Every branch reads the scope in force before
 * the fan-out, and no branch sees another's output. Only the fan-out's own
 * {@code resultBinding} enters scope after it; branch bindings never do.</p>
 *
 * <p><strong>Bound value.</strong> The runner binds a map from branch
 * binding to output text for the branches the {@link Rule} accepted, and
 * only those. {@code @research.market} reads the {@code market} branch's
 * text; when that text is JSON, a longer path navigates into it.</p>
 *
 * <p><strong>Verification.</strong> Branches may run in any order and a
 * rule that settles early may cancel the rest, so the verifiers check every
 * branch against the incoming state and treat any subset, in any order, as
 * possible.</p>
 *
 * <p>The {@code WorkflowExecutor} does not run fan-outs; a plan holding one
 * runs through {@code AgentFleet.execute} in {@code atmosphere-coordinator}.</p>
 *
 * @param branches      the delegates to run; at least one; defensively copied.
 * @param rule          when the gather settles and which branches it accepts.
 * @param resultBinding the binding the gathered map is bound to; non-blank.
 */
public record FanOutNode(List<DelegateNode> branches, Rule rule, String resultBinding) implements PlanNode {

    public FanOutNode {
        Objects.requireNonNull(branches, "branches");
        Objects.requireNonNull(rule, "rule");
        Objects.requireNonNull(resultBinding, "resultBinding");
        if (resultBinding.isBlank()) {
            throw new IllegalArgumentException("resultBinding must not be blank");
        }
        branches = List.copyOf(branches);
        if (branches.isEmpty()) {
            throw new IllegalArgumentException("a fan-out needs at least one branch");
        }
        var keys = new HashSet<String>();
        for (DelegateNode branch : branches) {
            if (!branch.hasResultBinding()) {
                throw new IllegalArgumentException("fan-out branch '" + branch.toolName()
                        + "' needs a resultBinding: it is the branch key");
            }
            if (!keys.add(branch.resultBinding())) {
                throw new IllegalArgumentException("fan-out branches share the binding '"
                        + branch.resultBinding() + "'");
            }
        }
        if (rule instanceof Rule.AtLeast atLeast && atLeast.n() > branches.size()) {
            throw new IllegalArgumentException("atLeast(" + atLeast.n() + ") exceeds the "
                    + branches.size() + " branches of the fan-out");
        }
    }

    /**
     * When a fan-out settles and which branches it accepts. Every rule may
     * carry a {@link #deadline()}: {@code null} for none, otherwise positive
     * and at most {@value #MAX_DEADLINE_DAYS} days, the longest a human gate
     * may wait; branches still running at the deadline are cancelled and do
     * not count.
     */
    public sealed interface Rule permits Rule.All, Rule.FirstSuccess, Rule.FirstWhere, Rule.AtLeast {

        /** Longest deadline a rule may declare, in days. */
        int MAX_DEADLINE_DAYS = HumanGateNode.MAX_TIMEOUT_DAYS;

        /** The gather deadline; {@code null} for none. */
        Duration deadline();

        /** A copy of this rule with {@code deadline}. */
        Rule within(Duration deadline);

        /** Every branch must succeed; all are accepted. */
        static Rule all() {
            return new All(null);
        }

        /** The first branch to succeed is accepted; the others are cancelled. */
        static Rule first() {
            return new FirstSuccess(null);
        }

        /**
         * The first branch whose outcome satisfies {@code condition} is
         * accepted; the others are cancelled.
         *
         * @see FirstWhere
         */
        static Rule firstWhere(String condition) {
            return new FirstWhere(condition, null);
        }

        /** Settles once {@code n} branches succeed; those are accepted. */
        static Rule atLeast(int n) {
            return new AtLeast(n, null);
        }

        /** Every branch must succeed. */
        record All(Duration deadline) implements Rule {
            public All {
                requireDeadline(deadline);
            }

            @Override
            public Rule within(Duration deadline) {
                return new All(deadline);
            }
        }

        /** The first successful branch wins. */
        record FirstSuccess(Duration deadline) implements Rule {
            public FirstSuccess {
                requireDeadline(deadline);
            }

            @Override
            public Rule within(Duration deadline) {
                return new FirstSuccess(deadline);
            }
        }

        /**
         * The first branch whose outcome satisfies {@code condition} wins.
         * The condition uses the {@link Condition} grammar and is parsed
         * here, so a malformed one fails when the plan is built. It is
         * evaluated over one branch outcome, which exposes {@code success}
         * (boolean), {@code text} (the output text), {@code agent} and
         * {@code skill}; when the text is JSON its fields are reached with a
         * dotted name such as {@code text.score >= 80}.
         */
        record FirstWhere(String condition, Duration deadline) implements Rule {

            /** The names a {@code firstWhere} condition may read. */
            public static final List<String> OUTCOME_NAMES = List.of("success", "text", "agent", "skill");

            public FirstWhere {
                Objects.requireNonNull(condition, "condition");
                Condition.parse(condition);
                requireDeadline(deadline);
            }

            @Override
            public Rule within(Duration deadline) {
                return new FirstWhere(condition, deadline);
            }
        }

        /** Settles once {@code n} branches succeed; {@code n >= 1}. */
        record AtLeast(int n, Duration deadline) implements Rule {
            public AtLeast {
                if (n < 1) {
                    throw new IllegalArgumentException("atLeast needs n >= 1: " + n);
                }
                requireDeadline(deadline);
            }

            @Override
            public Rule within(Duration deadline) {
                return new AtLeast(n, deadline);
            }
        }

        private static void requireDeadline(Duration deadline) {
            if (deadline == null) {
                return;
            }
            if (deadline.isNegative() || deadline.isZero()) {
                throw new IllegalArgumentException("deadline must be positive: " + deadline);
            }
            if (deadline.compareTo(Duration.ofDays(MAX_DEADLINE_DAYS)) > 0) {
                throw new IllegalArgumentException(
                        "deadline must be at most " + MAX_DEADLINE_DAYS + " days: " + deadline);
            }
        }
    }
}
