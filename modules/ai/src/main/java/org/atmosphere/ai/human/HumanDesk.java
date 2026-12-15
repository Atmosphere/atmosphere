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

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.TurnScoped;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.cpr.AtmosphereConfig;

import java.util.Objects;
import java.util.Set;

/**
 * Asks a human a typed question from a {@code @Prompt} body and waits for the
 * answer. {@code @AiEndpoint}, {@code @Agent} and {@code @Coordinator} methods
 * declare it as a parameter and receive the desk of their turn:
 *
 * <pre>{@code
 * @Prompt
 * public void onPrompt(String message, StreamingSession session, HumanDesk desk) {
 *     var answer = desk.ask(HumanQuestion.of("confirm", "Ship order 42?", Boolean.class));
 *     if (answer instanceof HumanAnswer.Given<Boolean>(var yes, var by) && yes) {
 *         session.stream("Ship order 42");
 *     }
 * }
 * }</pre>
 *
 * <p>The client receives a {@code human-input-required} event and answers on
 * the approval wire, {@code /__approval/<requestId>/respond <json>} or
 * {@code /__approval/<requestId>/deny [reason]}. The answer must come from the
 * run's principal or a holder of one of the question's reviewer roles; see
 * {@link HumanInputs#answer}. The wait ends with the answer, at the
 * question's deadline, or when the turn is cancelled; {@link HumanAnswer}
 * tells which. A question asked by a turn that already ended is not asked: it
 * is {@link HumanAnswer.Expired} at once.</p>
 *
 * <p>In a durable run the answer is recorded as an
 * {@link EffectKind#HUMAN_INPUT} step, so a resumed run receives the recorded
 * answer without asking again.</p>
 *
 * @since 4.0
 */
public interface HumanDesk extends TurnScoped {

    /**
     * Ask {@code question} and wait for its answer, on the calling thread.
     *
     * @param question what to ask
     * @param <T>      the answer's type
     * @return how the question ended, never {@code null}
     * @throws java.util.concurrent.RejectedExecutionException when the
     *         application already holds {@link HumanInputs#capacity()} pending
     *         questions; nothing was asked
     * @throws IllegalStateException on a desk not bound to a turn (the
     *         application's own desk, which a turn receives through
     *         {@link #forTurn})
     */
    <T> HumanAnswer<T> ask(HumanQuestion<T> question);

    /** The desk of the turn {@code session} runs, asking through the same application. */
    @Override
    HumanDesk forTurn(StreamingSession session);

    /**
     * The desk the {@code @Prompt} method of the turn {@code session} runs
     * receives, bound to that method's thread. Asked on that thread, in a
     * drive of a durable run that may park (its first drive, or the wake or
     * restore drive of a run that parked), a question that outlives the turn
     * parks the run instead of waiting (see {@link HumanInputParked}); asked
     * from any other thread it waits live, as a desk of {@link #forTurn} does.
     */
    @Override
    default HumanDesk forPromptTurn(StreamingSession session) {
        return forTurn(session);
    }

    /** A desk records its answers as {@link EffectKind#HUMAN_INPUT} steps of a durable run. */
    @Override
    default Set<EffectKind> durableSteps() {
        return Set.of(EffectKind.HUMAN_INPUT);
    }

    /**
     * The desk of the application {@code config} belongs to; its questions are
     * pending in {@link HumanInputs#of(AtmosphereConfig)}, resolved when a turn
     * first asks.
     *
     * @param config the application's configuration
     * @return the application's desk, to be bound to a turn
     */
    static HumanDesk of(AtmosphereConfig config) {
        Objects.requireNonNull(config, "config");
        return new DefaultHumanDesk(() -> HumanInputs.of(config));
    }

    /**
     * A desk asking through {@code inputs}: for code with no application (tests,
     * plain library use), whose owner closes {@code inputs}.
     *
     * @param inputs where the desk's questions are pending
     * @return the desk, to be bound to a turn
     */
    static HumanDesk of(HumanInputs inputs) {
        Objects.requireNonNull(inputs, "inputs");
        return new DefaultHumanDesk(() -> inputs);
    }
}
