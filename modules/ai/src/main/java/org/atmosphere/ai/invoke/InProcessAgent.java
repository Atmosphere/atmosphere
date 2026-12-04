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

import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.PipelineCaller;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * An agent Java code in the same JVM can send a turn to, governed by the
 * agent's {@link AiPipeline} exactly like the pipeline's protocol surfaces
 * (A2A, AG-UI, OpenAI-compatible): admission, then the dispatch chain.
 *
 * <pre>{@code
 * var support = InProcessAgent.over("support", pipeline);
 * Ticket ticket = support.turn(text).as(Ticket.class).principal(user).call().entityOrThrow();
 * }</pre>
 */
public final class InProcessAgent {

    private final String name;
    private final AiPipeline pipeline;

    private InProcessAgent(String name, AiPipeline pipeline) {
        this.name = name;
        this.pipeline = pipeline;
    }

    /**
     * An agent over a pipeline the caller assembled (channels, tests, plain
     * library use).
     *
     * @param name     the agent's name, used for lineage and thread names
     * @param pipeline the pipeline every turn runs through
     */
    public static InProcessAgent over(String name, AiPipeline pipeline) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name is required");
        }
        if (pipeline == null) {
            throw new IllegalArgumentException("pipeline is required");
        }
        return new InProcessAgent(name, pipeline);
    }

    /** The agent's name. */
    public String name() {
        return name;
    }

    /** The structured type the agent answers with, when it declares one. */
    public Optional<Class<?>> declaredResponseType() {
        return pipeline.declaredResponseType();
    }

    /**
     * The layers of the agent's WebSocket path a turn sent here does not run.
     * An agent over a bare pipeline has none.
     */
    public List<String> skippedLayers() {
        return List.of();
    }

    /** A turn carrying {@code message}. */
    public TurnSpec<String> turn(String message) {
        return TurnSpec.of(this, message);
    }

    /** Send {@code message} and return the answer's text. */
    public String ask(String message) {
        return turn(message).call().textOrThrow();
    }

    /** Send {@code message} and return the answer as a {@code type}. */
    public <T> T ask(String message, Class<T> type) {
        return turn(message).as(type).call().entityOrThrow();
    }

    <T> AiEventCursor<T> dispatch(PipelineCaller caller, String message, Class<T> type, Duration timeout,
                                  Map<String, Object> metadata) {
        var cursor = new AiEventCursor<>(name, pipeline, type, timeout,
                AiEventCursor.DEFAULT_CAPACITY, AiEventCursor.DEFAULT_MAX_CHARS);
        cursor.start(pipeline.environment(),
                session -> pipeline.execute(caller, message, session, metadata));
        return cursor;
    }
}
