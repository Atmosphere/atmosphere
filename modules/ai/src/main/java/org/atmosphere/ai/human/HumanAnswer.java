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
package org.atmosphere.ai.human;

import org.atmosphere.ai.RunCancelledException;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * How a {@link HumanQuestion} ended. A body switches over it:
 *
 * <pre>{@code
 * switch (desk.ask(question)) {
 *     case HumanAnswer.Given<Refund>(var refund, var by) -> issue(refund);
 *     case HumanAnswer.Declined<Refund> d -> session.send("Not refunded: " + d.reason());
 *     case HumanAnswer.Expired<Refund> e -> session.send("No answer in time");
 *     case HumanAnswer.Withdrawn<Refund> w -> { } // the turn was cancelled
 * }
 * }</pre>
 *
 * <p>{@link Given}, {@link Declined} and {@link Expired} are a human's (or the
 * clock's) answer, and a durable run records them; {@link Withdrawn} means
 * nobody was left to answer — the turn was cancelled, its thread interrupted,
 * or the application shut down — and a resume asks again.</p>
 *
 * @param <T> the answer's type
 * @since 4.0
 */
public sealed interface HumanAnswer<T> {

    /** The given answer, when there is one. */
    default Optional<T> value() {
        return Optional.empty();
    }

    /**
     * An answer was given.
     *
     * @param answer     the answer, read as the question's answer type; never {@code null}
     * @param answeredBy the principal who answered
     */
    record Given<T>(T answer, String answeredBy) implements HumanAnswer<T> {
        public Given {
            Objects.requireNonNull(answer, "answer");
        }

        @Override
        public Optional<T> value() {
            return Optional.of(answer);
        }
    }

    /**
     * The human declined to answer.
     *
     * @param answeredBy the principal who declined
     * @param reason     why, as they wrote it (trimmed and capped), or {@code null}
     */
    record Declined<T>(String answeredBy, String reason) implements HumanAnswer<T> {
    }

    /**
     * Nobody answered before the question's deadline: the earlier of its timeout
     * and its turn's deadline less a margin.
     *
     * @param deadline when the question expired
     */
    record Expired<T>(Instant deadline) implements HumanAnswer<T> {
        public Expired {
            Objects.requireNonNull(deadline, "deadline");
        }
    }

    /**
     * Nobody is left to answer: the turn was cancelled (its prompter gone after
     * the reattach grace, an operator, the idle sweep, the endpoint or the
     * application shutting down), or the asking thread was interrupted
     * ({@link RunCancelledException.Reason#CALLER}). Never a human's "no".
     *
     * @param reason why the question was withdrawn
     */
    record Withdrawn<T>(RunCancelledException.Reason reason) implements HumanAnswer<T> {
        public Withdrawn {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
