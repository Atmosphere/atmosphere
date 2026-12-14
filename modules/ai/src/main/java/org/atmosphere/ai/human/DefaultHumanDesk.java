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

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiStreamingSession;
import org.atmosphere.ai.PipelineCaller;
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.resume.DurableRunContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * The application's {@link HumanDesk}: it asks nothing itself, and binds to a
 * turn ({@link #forTurn}), whose desk asks through the application's
 * {@link HumanInputs}.
 */
final class DefaultHumanDesk implements HumanDesk {

    private static final Logger logger = LoggerFactory.getLogger(DefaultHumanDesk.class);

    /**
     * How much earlier than its turn's deadline a question expires, so the turn
     * ends with the answer it waited for rather than its generic timeout; the
     * margin a tool approval keeps.
     */
    static final Duration TURN_MARGIN = Duration.ofSeconds(2);

    /** How often a wait looks whether its turn was cancelled by a session it cannot hook. */
    private static final long CANCEL_POLL_MILLIS = 250;

    private final Supplier<HumanInputs> inputs;

    DefaultHumanDesk(Supplier<HumanInputs> inputs) {
        this.inputs = inputs;
    }

    /** The registry this desk's turns ask through. */
    HumanInputs inputs() {
        return inputs.get();
    }

    @Override
    public <T> HumanAnswer<T> ask(HumanQuestion<T> question) {
        throw new IllegalStateException("This HumanDesk is not bound to a turn: declare HumanDesk as a "
                + "parameter of the @Prompt method, which receives the desk of its turn");
    }

    @Override
    public HumanDesk forTurn(StreamingSession session) {
        Objects.requireNonNull(session, "session");
        return new TurnDesk(this, session);
    }

    /** The desk of one turn. */
    static final class TurnDesk implements HumanDesk {

        private final DefaultHumanDesk desk;
        private final StreamingSession session;
        /** Where the question's card is emitted: the turn's session, or what a tool call writes to. */
        private final StreamingSession emitTo;

        TurnDesk(DefaultHumanDesk desk, StreamingSession session) {
            this(desk, session, session);
        }

        private TurnDesk(DefaultHumanDesk desk, StreamingSession session, StreamingSession emitTo) {
            this.desk = desk;
            this.session = session;
            this.emitTo = emitTo;
        }

        /**
         * This turn's desk emitting its question's card on {@code dispatch}, the
         * session a tool call of the turn writes to: a recorder of the model turn
         * wrapping the turn's session sees the question and does not memoize the
         * turn. Cancellation, deadline, principal and durability stay the turn's.
         */
        TurnDesk via(StreamingSession dispatch) {
            return dispatch == null || dispatch == emitTo ? this : new TurnDesk(desk, session, dispatch);
        }

        HumanInputs inputs() {
            return desk.inputs();
        }

        @Override
        public HumanDesk forTurn(StreamingSession other) {
            return desk.forTurn(other);
        }

        @Override
        public <T> HumanAnswer<T> ask(HumanQuestion<T> question) {
            return askTracked(question).answer();
        }

        /**
         * How {@link #ask} ended, and whether that ending is one a durable run
         * may record: not an expiry the turn had no time left to show.
         *
         * @param answer     the ending
         * @param recordable {@code false} only for an {@code Expired} nobody saw
         */
        record Asked<T>(HumanAnswer<T> answer, boolean recordable) {
        }

        /** {@link #ask}, telling an expiry nobody saw from one that was shown. */
        <T> Asked<T> askTracked(HumanQuestion<T> question) {
            Objects.requireNonNull(question, "question");
            var inputs = desk.inputs();
            if (inputs.isClosed()) {
                return new Asked<>(new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.OPERATOR), true);
            }
            var cancelled = cancelReason();
            if (cancelled.isPresent()) {
                return new Asked<>(new HumanAnswer.Withdrawn<>(cancelled.get()), true);
            }
            if (Thread.currentThread().isInterrupted()) {
                return new Asked<>(new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.CALLER), true);
            }
            var durable = DurableHumanInput.begin(session, question);
            if (durable != null) {
                var replayed = durable.replay(question.answerType());
                if (replayed.isPresent()) {
                    return new Asked<>(replayed.get(), true);
                }
            }
            var requestId = durable != null ? durable.requestId() : HumanInputs.randomRequestId();
            var deadline = deadline(question);
            if (!deadline.isAfter(Instant.now())) {
                // No time left in the turn to ask: expired without asking. Not
                // recorded: nobody saw the question, so a resume with time left
                // asks it rather than replaying an expiry.
                return new Asked<>(new HumanAnswer.Expired<>(deadline), false);
            }
            if (durable != null) {
                durable.record();
            }
            HumanInputs.Pending<T> entry;
            try {
                entry = inputs.register(requestId, question, asker(), deadline);
            } catch (IllegalStateException closed) {
                if (durable != null) {
                    durable.abandon("the application's human input registry is closed");
                }
                return new Asked<>(new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.OPERATOR), true);
            } catch (RuntimeException rejected) {
                if (durable != null) {
                    durable.abandon("not asked: " + rejected.getMessage());
                }
                throw rejected;
            }
            HumanAnswer<T> answer;
            Runnable unhook = () -> { };
            try {
                if (session instanceof AiStreamingSession ai) {
                    var cancelHook = ai.onTurnCancelled(entry::withdraw);
                    var pendingNote = ai.awaitingHumanInput(requestId);
                    unhook = () -> {
                        cancelHook.run();
                        pendingNote.run();
                    };
                }
                // Registered before the re-check: a cancel between the first check
                // and the hook is seen here, one after it reaches the hook.
                cancelled = cancelReason();
                if (cancelled.isPresent()) {
                    entry.withdraw(cancelled.get());
                } else if (!entry.answer.isDone()) {
                    // Registered, then emitted: an answer to the card finds the question.
                    emitTo.emit(new AiEvent.HumanInputRequired(requestId, question.key(), question.prompt(),
                            AnswerCodec.jsonSchema(question.answerType()), question.context(),
                            expiresIn(deadline)));
                }
                answer = await(entry, deadline);
            } catch (RuntimeException | Error e) {
                entry.withdraw(RunCancelledException.Reason.CALLER);
                if (durable != null) {
                    durable.abandon("the question failed: " + e);
                }
                throw e;
            } finally {
                unhook.run();
                inputs.remove(entry);
            }
            if (durable != null) {
                durable.settle(answer);
            }
            return new Asked<>(answer, true);
        }

        private <T> HumanAnswer<T> await(HumanInputs.Pending<T> entry, Instant deadline) {
            while (true) {
                var remaining = Duration.between(Instant.now(), deadline).toMillis();
                if (remaining <= 0) {
                    entry.complete(new HumanAnswer.Expired<>(deadline));
                    return entry.answer.getNow(new HumanAnswer.Expired<>(deadline));
                }
                try {
                    return entry.answer.get(Math.min(remaining, CANCEL_POLL_MILLIS), TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    if (session.isTurnCancelled()) {
                        entry.withdraw(cancelReason().orElse(RunCancelledException.Reason.OPERATOR));
                    }
                } catch (InterruptedException e) {
                    entry.withdraw(RunCancelledException.Reason.CALLER);
                    Thread.currentThread().interrupt();
                    return entry.answer.getNow(new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.CALLER));
                } catch (ExecutionException e) {
                    // Never completed exceptionally; treated as withdrawn should it be.
                    logger.warn("Human input {} ended abnormally: {}", entry.requestId, e.toString(), e);
                    return new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.CALLER);
                }
            }
        }

        /** Why the turn was cancelled, when it was; a session that cannot tell reads as an operator's. */
        private Optional<RunCancelledException.Reason> cancelReason() {
            if (session instanceof AiStreamingSession ai) {
                return ai.turnCancelReason();
            }
            return session.isTurnCancelled()
                    ? Optional.of(RunCancelledException.Reason.OPERATOR) : Optional.empty();
        }

        /** The earlier of the question's timeout and the turn's deadline less {@link #TURN_MARGIN}. */
        private Instant deadline(HumanQuestion<?> question) {
            var deadline = Instant.now().plus(question.timeout());
            var bound = session.turnDeadline().map(d -> d.minus(TURN_MARGIN));
            return bound.isPresent() && bound.get().isBefore(deadline) ? bound.get() : deadline;
        }

        private static long expiresIn(Instant deadline) {
            var millis = Duration.between(Instant.now(), deadline).toMillis();
            return Math.max(1, (millis + 999) / 1000);
        }

        /**
         * Who asks: the run's principal (its durable run's, else the one the
         * surface declared, else the pipeline caller's, else
         * {@link HumanInputs#ANONYMOUS}) and where the turn is reached.
         */
        private HumanInputs.Asker asker() {
            var context = DurableRunContext.of(session);
            String principal = context != null ? context.userId() : null;
            if (session instanceof AiStreamingSession ai) {
                if (principal == null) {
                    principal = ai.runPrincipal().orElse(HumanInputs.ANONYMOUS);
                }
                return new HumanInputs.Asker(principal, uuid -> AiStreamingSession.servesConnection(uuid, ai));
            }
            if (principal == null) {
                principal = session.injectables().get(PipelineCaller.class) instanceof PipelineCaller caller
                        && caller.userId() != null ? caller.userId() : HumanInputs.ANONYMOUS;
            }
            return new HumanInputs.Asker(principal, null);
        }
    }
}
