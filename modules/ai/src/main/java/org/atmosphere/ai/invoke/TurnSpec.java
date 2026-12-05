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
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.governance.scope.ScopePolicy;
import org.atmosphere.ai.intent.IntentRouting;
import org.atmosphere.ai.tape.TapeSupport;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * One turn to send to an {@link InProcessAgent}, built step by step; each step
 * returns a new spec. {@link #call()}, {@link #submit()} and {@link #open()}
 * run the same dispatch and classify its end the same way: {@code call()} is
 * {@code open().outcome()}, and {@code submit()} is {@code call()} on a
 * virtual thread.
 *
 * @param <T> the type the turn produces; {@link String} for an untyped turn
 */
public final class TurnSpec<T> {

    /** How long a turn may run when {@link #timeout(Duration)} is not set. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(120);

    /** The request-metadata key naming a turn's structured type. */
    static final String RESPONSE_TYPE_METADATA_KEY = org.atmosphere.ai.AiRequest.RESPONSE_TYPE_METADATA_KEY;

    /**
     * Metadata keys a caller may not set through {@link #metadata(String, Object)}:
     * the pipeline consumes them to shape the turn (history, intent routing,
     * request scope, tape parent, structured type), so they are set only
     * through the spec's own steps or not at all.
     */
    public static final Set<String> RESERVED_METADATA_KEYS = Set.of(
            AiPipeline.REQUEST_HISTORY_METADATA_KEY,
            IntentRouting.METADATA_KEY,
            ScopePolicy.REQUEST_SCOPE_METADATA_KEY,
            TapeSupport.PARENT_RUN_METADATA_KEY,
            RESPONSE_TYPE_METADATA_KEY);

    private final InProcessAgent agent;
    private final String message;
    private final Class<T> type;
    private final String conversationId;
    private final String userId;
    private final Duration timeout;
    private final Map<String, Object> metadata;

    private TurnSpec(InProcessAgent agent, String message, Class<T> type, String conversationId,
                     String userId, Duration timeout, Map<String, Object> metadata) {
        this.agent = agent;
        this.message = message;
        this.type = type;
        this.conversationId = conversationId;
        this.userId = userId;
        this.timeout = timeout;
        this.metadata = metadata;
    }

    static TurnSpec<String> of(InProcessAgent agent, String message) {
        if (message == null) {
            throw new IllegalArgumentException("message is required");
        }
        return new TurnSpec<>(agent, message, String.class, null, null, DEFAULT_TIMEOUT, Map.of());
    }

    /**
     * Ask for a typed answer. {@link String} asks for the text.
     *
     * @throws IllegalArgumentException when the agent declares a type that is
     *         not a {@code type} (the declared type wins in the pipeline)
     */
    public <R> TurnSpec<R> as(Class<R> responseType) {
        if (responseType == null) {
            throw new IllegalArgumentException("responseType is required");
        }
        var declared = agent.declaredResponseType();
        if (responseType != String.class && declared.isPresent()
                && !responseType.isAssignableFrom(declared.get())) {
            throw new IllegalArgumentException("agent '" + agent.name() + "' answers with "
                    + declared.get().getName() + ", not " + responseType.getName());
        }
        return new TurnSpec<>(agent, message, responseType, conversationId, userId, timeout, metadata);
    }

    /** The conversation the turn belongs to, for memory and lineage; a fresh one when not set. */
    public TurnSpec<T> conversation(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("conversation id is required");
        }
        return new TurnSpec<>(agent, message, type, id, userId, timeout, metadata);
    }

    /**
     * The user the turn acts for, recorded by lineage and audit as given. It is
     * asserted by the calling code, not authenticated.
     */
    public TurnSpec<T> principal(String user) {
        return new TurnSpec<>(agent, message, type, conversationId, user, timeout, metadata);
    }

    /** How long the turn may run before it is cancelled; {@link #DEFAULT_TIMEOUT} when not set. */
    public TurnSpec<T> timeout(Duration bound) {
        if (bound == null || bound.isNegative() || bound.isZero()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        return new TurnSpec<>(agent, message, type, conversationId, userId, bound, metadata);
    }

    /**
     * Request metadata for the turn ({@code CacheHint}, {@code AiBudget},
     * {@code AiStructuredRetry}, …).
     *
     * @throws IllegalArgumentException for a key in {@link #RESERVED_METADATA_KEYS}
     */
    public TurnSpec<T> metadata(String key, Object value) {
        if (key == null || value == null) {
            throw new IllegalArgumentException("metadata key and value are required");
        }
        if (RESERVED_METADATA_KEYS.contains(key)) {
            throw new IllegalArgumentException("'" + key + "' is set by the turn itself, not as metadata");
        }
        var copy = new LinkedHashMap<>(metadata);
        copy.put(key, value);
        return new TurnSpec<>(agent, message, type, conversationId, userId, timeout, Map.copyOf(copy));
    }

    /**
     * Run the turn and wait for it to end. An interrupt while waiting cancels
     * the turn and returns it {@link TurnStatus#CANCELLED}, with the interrupt
     * status restored.
     */
    public TurnOutcome<T> call() {
        var cursor = open();
        try {
            return cursor.outcome();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return cursor.abandoned(TurnStatus.CANCELLED,
                    new RunCancelledException(RunCancelledException.Reason.CALLER));
        } finally {
            // Cancels a turn still running (an interrupted wait); a no-op once it ended.
            cursor.close();
        }
    }

    /**
     * Run the turn on a virtual thread. Cancelling the future cancels the turn.
     */
    public CompletableFuture<TurnOutcome<T>> submit() {
        var cursor = open();
        var future = new CompletableFuture<TurnOutcome<T>>();
        future.whenComplete((outcome, error) -> {
            if (future.isCancelled()) {
                cursor.close();
            }
        });
        try {
            Thread.ofVirtual().name("atmosphere-in-process-wait-" + agent.name()).start(() -> {
                try {
                    future.complete(cursor.outcome());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    cursor.close();
                    future.complete(cursor.abandoned(TurnStatus.CANCELLED,
                            new RunCancelledException(RunCancelledException.Reason.CALLER)));
                } catch (RuntimeException e) {
                    cursor.close();
                    future.completeExceptionally(e);
                }
            });
        } catch (RuntimeException e) {
            cursor.close();
            future.complete(cursor.abandoned(TurnStatus.FAILED, e));
        }
        return future;
    }

    /** Run the turn and read its events as they come. Close the cursor when done with it. */
    public AiEventCursor<T> open() {
        var conversation = conversationId != null ? conversationId : "in-process-" + UUID.randomUUID();
        var turnMetadata = new LinkedHashMap<>(metadata);
        if (type != String.class && agent.pipelineDeclaresNoType()) {
            turnMetadata.put(RESPONSE_TYPE_METADATA_KEY, type);
        }
        return agent.dispatch(new PipelineCaller(conversation, userId), message, type, timeout,
                Map.copyOf(turnMetadata));
    }

}
