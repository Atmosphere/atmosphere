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

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.PipelineCaller;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.TokenUsage;
import org.atmosphere.ai.approval.ApprovalRegistry;
import org.atmosphere.ai.processor.PromptMethodInvoker;

import java.lang.reflect.InvocationTargetException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * An agent Java code in the same JVM can send a turn to, governed by the
 * agent's {@link AiPipeline} exactly like the pipeline's protocol surfaces
 * (A2A, AG-UI, OpenAI-compatible): admission, then the dispatch chain.
 *
 * <p>An agent the framework registered in its application's
 * {@link AgentDirectory} runs the developer's {@code @Prompt} method, as the
 * A2A bridge does: an approval answer resolves the waiting tool call, the
 * agent's scope admits the message, then the method runs with a session whose
 * {@code stream(...)} goes through the pipeline, and with the agent's own
 * injectables. An agent {@link #over(String, AiPipeline) over a bare pipeline}
 * sends the message straight to the pipeline.</p>
 *
 * <pre>{@code
 * var support = InProcessAgent.over("support", pipeline);
 * Ticket ticket = support.turn(text).as(Ticket.class).principal(user).call().entityOrThrow();
 * }</pre>
 */
public final class InProcessAgent {

    private final String name;
    private final AiPipeline pipeline;
    private final PromptMethodInvoker promptInvoker;
    private final Map<Class<?>, Object> injectables;
    private final Class<?> declaredType;
    private final List<String> skippedLayers;

    private InProcessAgent(String name, AiPipeline pipeline, PromptMethodInvoker promptInvoker,
                           Map<Class<?>, Object> injectables, Class<?> declaredType, List<String> skippedLayers) {
        this.name = name;
        this.pipeline = pipeline;
        this.promptInvoker = promptInvoker;
        this.injectables = injectables;
        this.declaredType = declaredType;
        this.skippedLayers = skippedLayers;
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
        return new InProcessAgent(name, pipeline, null, Map.of(), null, List.of());
    }

    /**
     * An agent whose turns run the developer's {@code @Prompt} method over
     * {@code pipeline}. Used by the framework's processors.
     *
     * @param name        the agent's name
     * @param pipeline    the pipeline the method's {@code stream(...)} goes through
     * @param invoker     the agent's {@code @Prompt} method
     * @param injectables  what the method may declare besides its message and session
     * @param declaredType the agent's {@code responseAs}, or {@code null}; a turn
     *                     asks the pipeline for it with {@link TurnSpec#as(Class)}
     */
    public static InProcessAgent forPrompt(String name, AiPipeline pipeline, PromptMethodInvoker invoker,
                                           Map<Class<?>, Object> injectables, Class<?> declaredType) {
        return forPrompt(name, pipeline, invoker, injectables, declaredType, List.of());
    }

    /**
     * {@link #forPrompt(String, AiPipeline, PromptMethodInvoker, Map, Class)}
     * for an agent whose WebSocket path runs layers a turn sent here does not.
     *
     * @param skippedLayers what the in-process path does not run, as reported
     *                      by {@link #skippedLayers()}
     */
    public static InProcessAgent forPrompt(String name, AiPipeline pipeline, PromptMethodInvoker invoker,
                                           Map<Class<?>, Object> injectables, Class<?> declaredType,
                                           List<String> skippedLayers) {
        over(name, pipeline);
        if (invoker == null) {
            throw new IllegalArgumentException("invoker is required");
        }
        return new InProcessAgent(name, pipeline, invoker,
                injectables != null ? Map.copyOf(injectables) : Map.of(), declaredType,
                skippedLayers != null ? List.copyOf(skippedLayers) : List.of());
    }

    /** The agent's name. */
    public String name() {
        return name;
    }

    /** The structured type the agent answers with, when it declares one. */
    public Optional<Class<?>> declaredResponseType() {
        return declaredType != null ? Optional.of(declaredType) : pipeline.declaredResponseType();
    }

    /**
     * The layers of the agent's WebSocket path a turn sent here does not run:
     * an {@code @AiEndpoint}'s {@code AiInterceptor}s, which need an
     * {@code AtmosphereResource}. None for an agent over a bare pipeline or an
     * {@code @Agent} / {@code @Coordinator}.
     */
    public List<String> skippedLayers() {
        return skippedLayers;
    }

    /** Whether the pipeline leaves a turn free to name its own structured type. */
    boolean pipelineDeclaresNoType() {
        return pipeline.declaredResponseType().isEmpty();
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
        if (promptInvoker == null) {
            cursor.start(pipeline.environment(), session -> {
                if (!answeredHumanInput(caller, message, session)) {
                    pipeline.execute(caller, message, session, metadata);
                }
            });
        } else {
            cursor.start(pipeline.environment(), session -> runPrompt(caller, message, metadata, session));
        }
        return cursor;
    }

    /**
     * Take {@code message} as a human's answer to a question a turn asked, when
     * it is one: never a prompt, whatever becomes of it; answered as the caller.
     *
     * @return whether {@code message} was a human-input answer, the turn then
     *         complete
     */
    private boolean answeredHumanInput(PipelineCaller caller, String message, StreamingSession session) {
        if (!org.atmosphere.ai.human.HumanInputs.isHumanInputMessage(message)) {
            return false;
        }
        pipeline.tryResolveApproval(message, caller);
        session.complete();
        return true;
    }

    /** The A2A bridge's turn, on the cursor's session. */
    private void runPrompt(PipelineCaller caller, String message, Map<String, Object> metadata,
                           StreamingSession session) {
        if (answeredHumanInput(caller, message, session)) {
            return;
        }
        if (ApprovalRegistry.isApprovalMessage(message)) {
            if (pipeline.tryResolveApproval(message, caller)) {
                session.complete();
            } else {
                // Answered already, expired, or parked by another conversation: not a prompt either.
                session.error(new IllegalStateException("No approval of this id is waiting in this conversation"));
            }
            return;
        }
        var promptSession = new PromptSession(session, caller, metadata);
        var admission = pipeline.admitScope(caller.conversationId(), message);
        try {
            if (admission.isEmpty()) {
                // A scope breach: streaming the message renders the redirect or the denial.
                promptSession.stream(message);
            } else {
                promptInvoker.invoke(message, promptSession, null, injectables);
            }
            awaitEnd(session);
        } catch (InvocationTargetException e) {
            session.error(e.getCause() != null ? e.getCause() : e);
        } catch (IllegalAccessException e) {
            session.error(e);
        } finally {
            admission.ifPresent(AiPipeline.AdmittedScope::close);
        }
    }

    /**
     * A {@code @Prompt} method may return before its session ends (it streams
     * on another thread): wait for the end, within the turn's bound.
     */
    private static void awaitEnd(StreamingSession session) {
        var deadline = session.turnDeadline().orElse(Instant.now().plus(TurnSpec.DEFAULT_TIMEOUT));
        try {
            while (!session.isClosed() && Instant.now().isBefore(deadline)) {
                Thread.sleep(20);
            }
        } catch (InterruptedException e) {
            // The turn was cancelled; the cursor ends it.
            Thread.currentThread().interrupt();
        }
    }

    /** The session a {@code @Prompt} method sees: the cursor's, whose {@code stream} runs the pipeline. */
    private final class PromptSession implements StreamingSession {

        private final StreamingSession target;
        private final PipelineCaller caller;
        private final Map<String, Object> metadata;

        PromptSession(StreamingSession target, PipelineCaller caller, Map<String, Object> metadata) {
            this.target = target;
            this.caller = caller;
            this.metadata = metadata;
        }

        @Override
        public void stream(String message) {
            pipeline.execute(caller, message, target, metadata);
        }

        @Override public String sessionId() { return target.sessionId(); }
        @Override public void send(String text) { target.send(text); }
        @Override public void sendMetadata(String key, Object value) { target.sendMetadata(key, value); }
        @Override public void usage(TokenUsage usage) { target.usage(usage); }
        @Override public void emit(AiEvent event) { target.emit(event); }
        @Override public void progress(String message) { target.progress(message); }
        @Override public void complete() { target.complete(); }
        @Override public void complete(String summary) { target.complete(summary); }
        @Override public void error(Throwable t) { target.error(t); }
        @Override public boolean isClosed() { return target.isClosed(); }
        @Override public boolean hasErrored() { return target.hasErrored(); }
        @Override public Optional<Instant> turnDeadline() { return target.turnDeadline(); }
        @Override public boolean isTurnCancelled() { return target.isTurnCancelled(); }

        /** Who the turn is for: the principal a {@code HumanDesk} question of the turn belongs to. */
        @Override
        public Map<Class<?>, Object> injectables() {
            return Map.of(PipelineCaller.class, caller);
        }
    }
}
