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
package org.atmosphere.coordinator.fleet;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * How {@link AgentFleet#parallel(Gather, AgentCall...)} gathers a fan-out: the
 * rule that decides when the fan-out is done, after which every branch still
 * running is cancelled.
 *
 * <ul>
 *   <li>{@link All} — every branch must succeed; the first failed branch makes
 *       the rule unsatisfiable and cancels the others.</li>
 *   <li>{@link FirstSuccess} — the first successful branch wins.</li>
 *   <li>{@link FirstWhere} — the first branch whose result passes a predicate
 *       wins.</li>
 *   <li>{@link AtLeast} — {@code n} successful branches are enough; the rule is
 *       unsatisfiable once fewer than {@code n} branches can still succeed.</li>
 * </ul>
 *
 * <p>Each rule carries an optional {@link #deadline()}: {@code null} means the
 * gather waits as long as the per-agent timeouts let the branches run; a
 * deadline makes the gather give up, unsatisfied, when it expires. Rules are
 * immutable; {@link #within(Duration)} returns a copy with a deadline.</p>
 */
public sealed interface Gather
        permits Gather.All, Gather.FirstSuccess, Gather.FirstWhere, Gather.AtLeast {

    /** How long the gather waits, or {@code null} for the per-agent timeouts only. */
    Duration deadline();

    /**
     * A copy of this rule that gives up after {@code deadline}.
     *
     * @param deadline a positive duration, or {@code null} for no gather deadline
     * @return the copy
     * @throws IllegalArgumentException if {@code deadline} is zero or negative
     */
    Gather within(Duration deadline);

    /** Every branch must succeed. */
    record All(Duration deadline) implements Gather {
        public All {
            checkDeadline(deadline);
        }

        @Override
        public Gather within(Duration deadline) {
            return new All(deadline);
        }
    }

    /** The first successful branch wins. */
    record FirstSuccess(Duration deadline) implements Gather {
        public FirstSuccess {
            checkDeadline(deadline);
        }

        @Override
        public Gather within(Duration deadline) {
            return new FirstSuccess(deadline);
        }
    }

    /**
     * The first branch whose result passes {@code condition} wins. The
     * predicate sees every result a branch returns, failed ones included, so
     * it can require {@link AgentResult#success()} itself; a predicate that
     * throws counts as not passing. This form takes a Java predicate; a
     * serializable condition string arrives with the orchestration IR.
     */
    record FirstWhere(Predicate<AgentResult> condition, Duration deadline) implements Gather {
        public FirstWhere {
            Objects.requireNonNull(condition, "condition");
            checkDeadline(deadline);
        }

        @Override
        public Gather within(Duration deadline) {
            return new FirstWhere(condition, deadline);
        }
    }

    /**
     * At least {@code n} successful branches. {@code n} must be at least 1 and,
     * when the gather runs, no more than the number of calls.
     */
    record AtLeast(int n, Duration deadline) implements Gather {
        public AtLeast {
            if (n < 1) {
                throw new IllegalArgumentException("AtLeast needs n >= 1, got: " + n);
            }
            checkDeadline(deadline);
        }

        @Override
        public Gather within(Duration deadline) {
            return new AtLeast(n, deadline);
        }
    }

    /** Every branch must succeed, no gather deadline. */
    static Gather all() {
        return new All(null);
    }

    /** The first successful branch wins, no gather deadline. */
    static Gather first() {
        return new FirstSuccess(null);
    }

    /** The first branch whose result passes {@code condition} wins, no gather deadline. */
    static Gather firstWhere(Predicate<AgentResult> condition) {
        return new FirstWhere(condition, null);
    }

    /** At least {@code n} successful branches, no gather deadline. */
    static Gather atLeast(int n) {
        return new AtLeast(n, null);
    }

    private static void checkDeadline(Duration deadline) {
        if (deadline != null && (deadline.isNegative() || deadline.isZero())) {
            throw new IllegalArgumentException("deadline must be positive, got: " + deadline);
        }
    }
}
