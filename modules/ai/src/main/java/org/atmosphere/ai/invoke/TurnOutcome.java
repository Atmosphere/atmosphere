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
package org.atmosphere.ai.invoke;

import org.atmosphere.ai.AiException;
import org.atmosphere.ai.StructuredOutputParser;
import org.atmosphere.ai.TokenUsage;

import java.time.Duration;
import java.util.Optional;

/**
 * The result of one in-process turn.
 *
 * @param status    how the turn ended
 * @param entity    the typed answer, present only for a {@link TurnStatus#COMPLETED} typed turn
 * @param text      the text the turn streamed, possibly partial when it did not complete
 * @param usage     the token counts the runtime reported, when it reported any
 * @param duration  from dispatch to the terminal
 * @param failure   why the turn did not complete; empty for {@link TurnStatus#COMPLETED}
 * @param sessionId the in-process session id, as recorded in logs and lineage
 * @param <T>       the requested type; {@link String} for an untyped turn
 */
public record TurnOutcome<T>(TurnStatus status, Optional<T> entity, String text,
                             Optional<TokenUsage> usage, Duration duration,
                             Optional<Throwable> failure, String sessionId) {

    public TurnOutcome {
        entity = entity != null ? entity : Optional.empty();
        text = text != null ? text : "";
        usage = usage != null ? usage : Optional.empty();
        failure = failure != null ? failure : Optional.empty();
    }

    /**
     * The typed answer.
     *
     * @return the entity of a completed turn
     * @throws RuntimeException the turn's own failure ({@code RequestDeniedException},
     *         {@code RunCancelledException}, a provider error), or a
     *         {@link StructuredOutputParser.StructuredOutputException} when the
     *         answer could not be parsed
     */
    public T entityOrThrow() {
        if (status == TurnStatus.COMPLETED && entity.isPresent()) {
            return entity.get();
        }
        throw failureOrElse("the turn produced no entity (" + status + ")");
    }

    /**
     * The text the turn streamed.
     *
     * @return the text of a completed turn
     * @throws RuntimeException the turn's own failure when it did not complete
     */
    public String textOrThrow() {
        if (status == TurnStatus.COMPLETED || status == TurnStatus.UNPARSED) {
            return text;
        }
        throw failureOrElse("the turn did not complete (" + status + ")");
    }

    private RuntimeException failureOrElse(String message) {
        var cause = failure.orElse(null);
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause != null) {
            return new AiException(message, cause);
        }
        if (status == TurnStatus.UNPARSED) {
            return new StructuredOutputParser.StructuredOutputException(message);
        }
        return new AiException(message);
    }
}
