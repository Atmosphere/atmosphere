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
package org.atmosphere.agui.runtime;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.atmosphere.agui.event.AgUiEvent;
import org.atmosphere.agui.event.AgUiEventMapper;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.Content;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.protocol.SseEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * {@link AtmosphereHandler} implementation for the AG-UI protocol. Handles
 * POST requests containing {@link RunContext} payloads, sets up SSE streaming,
 * and delegates to the {@link org.atmosphere.agui.annotation.AgUiAction @AgUiAction}
 * method on a virtual thread.
 *
 * <p>Uses Atmosphere's {@code resource.write()} for SSE delivery so that each
 * event is flushed immediately through the async I/O pipeline to the browser.</p>
 */
public final class AgUiHandler implements AtmosphereHandler {

    private static final Logger logger = LoggerFactory.getLogger(AgUiHandler.class);

    /** What the key of an AG-UI thread's conversation starts with, before its thread id. */
    static final String CONVERSATION_PREFIX = "agui.";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Cap on the request-body read so an unauthenticated caller cannot exhaust
     * the heap with an unbounded payload (Correctness Invariant #3). 1 MiB is
     * well above any legitimate AG-UI RunContext.
     */
    private static final int MAX_BODY_CHARS = 1 << 20;

    private final Object endpoint;
    private final Method actionMethod;
    private final org.atmosphere.ai.AiPipeline pipeline;
    private volatile org.atmosphere.protocol.ProtocolTracing tracing;

    public AgUiHandler(Object endpoint, Method actionMethod) {
        this(endpoint, actionMethod, null);
    }

    public AgUiHandler(Object endpoint, Method actionMethod,
                       org.atmosphere.ai.AiPipeline pipeline) {
        this.endpoint = endpoint;
        this.actionMethod = actionMethod;
        this.pipeline = pipeline;
    }

    /**
     * Installs OpenTelemetry tracing for AG-UI action execution. Pass {@code null}
     * to disable.
     */
    public void setTracing(AgUiTracing t) {
        this.tracing = (t == null) ? null : t.tracing();
    }

    /**
     * Returns the underlying {@link org.atmosphere.protocol.ProtocolTracing} instance,
     * or {@code null} if tracing is disabled.
     */
    public org.atmosphere.protocol.ProtocolTracing tracing() {
        return tracing;
    }

    @Override
    public void onRequest(AtmosphereResource resource) throws IOException {
        var method = resource.getRequest().getMethod();

        if ("POST".equalsIgnoreCase(method)) {
            handlePost(resource);
        } else if ("GET".equalsIgnoreCase(method)) {
            handleGet(resource);
        } else {
            resource.getResponse().setStatus(405);
            resource.getResponse().getWriter().write("{\"error\":\"Method not allowed\"}");
        }
    }

    private void handlePost(AtmosphereResource resource) throws IOException {
        var request = resource.getRequest();
        var response = resource.getResponse();

        var reader = request.getReader();
        var sb = new StringBuilder();
        var buf = new char[8192];
        int total = 0;
        int n;
        while ((n = reader.read(buf)) != -1) {
            total += n;
            if (total > MAX_BODY_CHARS) {
                response.setStatus(413);
                response.getWriter().write(
                        "{\"error\":\"Request body exceeds " + MAX_BODY_CHARS + " characters\"}");
                return;
            }
            sb.append(buf, 0, n);
        }

        if (sb.isEmpty()) {
            response.setStatus(400);
            response.getWriter().write("{\"error\":\"Empty body\"}");
            return;
        }

        RunContext runContext;
        try {
            runContext = MAPPER.readValue(sb.toString(), RunContext.class);
        } catch (JacksonException e) {
            // Do not reflect the parser's exception text to the caller; log it.
            logger.warn("Failed to parse AG-UI RunContext", e);
            response.setStatus(400);
            response.getWriter().write("{\"error\":\"Invalid request body\"}");
            return;
        }

        // A run with no thread gets one of its own: the client learns it from
        // RUN_STARTED and presents it to answer an approval the run parks.
        var threadless = runContext.threadId() == null || runContext.threadId().isBlank();
        var runless = runContext.runId() == null || runContext.runId().isBlank();
        if (threadless || runless) {
            runContext = new RunContext(
                    threadless ? UUID.randomUUID().toString() : runContext.threadId(),
                    runless ? UUID.randomUUID().toString() : runContext.runId(),
                    runContext.messages(), runContext.state(),
                    runContext.forwardedProps(), runContext.tools());
        }

        // Get the raw servlet response — bypass Atmosphere's response wrapper
        // so SSE frames flush directly to the browser's ReadableStream
        var servletResponse = (jakarta.servlet.http.HttpServletResponse) response.getResponse();
        servletResponse.setContentType("text/event-stream");
        servletResponse.setCharacterEncoding("UTF-8");
        servletResponse.setHeader("Cache-Control", "no-cache");
        servletResponse.setHeader("Connection", "keep-alive");
        servletResponse.setHeader("X-Accel-Buffering", "no");

        var servletWriter = servletResponse.getWriter();
        var sseWriter = new SseWriter(servletWriter);

        // Emit RunStarted immediately and flush
        sseWriter.write(new AgUiEvent.RunStarted(runContext.runId(), runContext.threadId()));
        // MESSAGES_SNAPSHOT gives the client the authoritative conversation
        // state at run start (registre#29 — this event type was advertised
        // but never constructed). Only sent when the run carries history.
        if (runContext.messages() != null && !runContext.messages().isEmpty()) {
            sseWriter.write(new AgUiEvent.MessagesSnapshot(withMessageIds(runContext.messages())));
        }

        // Execute on virtual thread
        var finalRunContext = runContext;
        var session = new ResourceAgUiStreamingSession(
                new NoOpStreamingSession(), sseWriter, finalRunContext, pipeline);
        var runThread = Thread.ofVirtual().name("agui-run-" + runContext.runId()).start(() -> {
            try {
                var localTracing = tracing;
                if (localTracing != null) {
                    localTracing.traced("action", actionMethod.getName(),
                            actionMethod.getParameterCount(), () -> {
                                actionMethod.invoke(endpoint, finalRunContext, session);
                                if (!session.isClosed()) {
                                    session.complete();
                                }
                                return null;
                            });
                } else {
                    actionMethod.invoke(endpoint, finalRunContext, session);
                    if (!session.isClosed()) {
                        session.complete();
                    }
                }
            } catch (Exception e) {
                logger.error("AG-UI action failed", e);
                // Through the session, so a run the action already finished or
                // errored gets no second terminal frame.
                session.error(e.getCause() != null ? e.getCause() : e);
            } finally {
                try {
                    servletWriter.close();
                } catch (Exception ex) {
                    logger.trace("Failed to close servlet writer", ex);
                }
            }
        });
        // Keep the container thread in handlePost (response open) until the run
        // completes — otherwise the response is recycled when this method returns
        // and the virtual thread's async SSE writes hit a null OutputBuffer.
        try {
            runThread.join();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            runThread.interrupt();
        }
    }

    /**
     * The client's messages as a MESSAGES_SNAPSHOT carries them. The AG-UI
     * schema requires an {@code id} on every message; a client that sent none
     * gets one minted here, and an id the client sent is kept.
     */
    static List<Map<String, Object>> withMessageIds(List<Map<String, Object>> messages) {
        var snapshot = new ArrayList<Map<String, Object>>(messages.size());
        for (var message : messages) {
            if (message.get("id") instanceof String id && !id.isEmpty()) {
                snapshot.add(message);
            } else {
                var withId = new LinkedHashMap<String, Object>();
                withId.put("id", "msg-" + UUID.randomUUID());
                message.forEach((key, value) -> {
                    if (!"id".equals(key)) {
                        withId.put(key, value);
                    }
                });
                snapshot.add(withId);
            }
        }
        return snapshot;
    }

    private void handleGet(AtmosphereResource resource) {
        var response = resource.getResponse();
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        resource.suspend();
    }

    @Override
    public void onStateChange(AtmosphereResourceEvent event) throws IOException {
        if (event.isCancelled() || event.isClosedByClient() || event.isClosedByApplication()) {
            logger.debug("AG-UI connection closed: {}", event.getResource().uuid());
            return;
        }
        // A message delivered to a suspended GET stream reaches the client as
        // one SSE event whatever the Accept list; a WebSocket gets it unchanged.
        var message = event.getMessage();
        if (message instanceof String text) {
            SseEvents.deliver(event.getResource(), text);
        }
    }

    @Override
    public void destroy() {
        logger.debug("AgUiHandler destroyed");
    }

    /**
     * Writes SSE frames directly to the raw servlet response writer,
     * bypassing Atmosphere's async I/O to ensure immediate browser delivery.
     */
    static final class SseWriter {
        private final java.io.PrintWriter writer;
        private final ReentrantLock lock = new ReentrantLock();

        SseWriter(java.io.PrintWriter writer) {
            this.writer = writer;
        }

        void write(AgUiEvent event) {
            lock.lock();
            try {
                var json = MAPPER.writeValueAsString(event);
                writer.write("event: " + event.type() + "\ndata: " + json + "\n\n");
                writer.flush();
            } catch (Exception e) {
                logger.debug("Failed to write AG-UI SSE event: {}", event.type(), e);
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * AG-UI streaming session that uses {@link SseWriter} for proper browser delivery.
     *
     * <p>RUN_FINISHED and RUN_ERROR are terminal, whichever path reaches one
     * first ({@link #complete()}, {@link #error(Throwable)}, or an
     * {@link AiEvent.Complete} or {@link AiEvent.Error} passed to
     * {@link #emit(AiEvent)}): nothing is
     * written after it, later terminal calls are no-ops, and the wrapped
     * session is completed or errored exactly once. The state check and the
     * frames it guards run under one lock, so a concurrent emission cannot
     * land after the terminal frame.</p>
     */
    static final class ResourceAgUiStreamingSession implements StreamingSession {
        private final StreamingSession delegate;
        private final SseWriter writer;
        private final RunContext runContext;
        private final org.atmosphere.ai.AiPipeline pipeline;
        private final org.atmosphere.agui.event.AgUiEventMapper eventMapper =
                new org.atmosphere.agui.event.AgUiEventMapper();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final ReentrantLock stateLock = new ReentrantLock();
        private volatile boolean errored;

        ResourceAgUiStreamingSession(StreamingSession delegate, SseWriter writer,
                                     RunContext runContext) {
            this(delegate, writer, runContext, null);
        }

        ResourceAgUiStreamingSession(StreamingSession delegate, SseWriter writer,
                                     RunContext runContext,
                                     org.atmosphere.ai.AiPipeline pipeline) {
            this.delegate = delegate;
            this.writer = writer;
            this.runContext = runContext;
            this.pipeline = pipeline;
        }

        @Override public String sessionId() { return delegate.sessionId(); }

        @Override
        public void send(String text) {
            emit(new AiEvent.TextDelta(text));
        }

        @Override
        public void sendMetadata(String key, Object value) {
            // AG-UI's CUSTOM event is the protocol's app-specific escape
            // hatch — response metadata (model used, cache hit, budget
            // degradation, binary-drop breadcrumbs) rides it so the client
            // actually learns what happened instead of the frame vanishing.
            // CUSTOM.value is any JSON value: JSON-native values keep their
            // structure, anything else travels as its string form.
            stateLock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                writer.write(new AgUiEvent.Custom(key, jsonValue(value)));
            } finally {
                stateLock.unlock();
            }
        }

        private static Object jsonValue(Object value) {
            return switch (value) {
                case null -> null;
                case String s -> s;
                case Number n -> n;
                case Boolean b -> b;
                case Map<?, ?> m -> m;
                case Collection<?> c -> c;
                default -> String.valueOf(value);
            };
        }

        @Override public void progress(String message) { emit(new AiEvent.Progress(message, null)); }

        @Override
        public void complete() {
            complete(null);
        }

        @Override
        public void complete(String summary) {
            stateLock.lock();
            try {
                if (!closed.compareAndSet(false, true)) {
                    return;
                }
                // Close any in-flight tool call first (innermost scope): a
                // ToolStart with no ToolResult/ToolError before complete()
                // would leave TOOL_CALL_START dangling, and the mapper reset
                // below would silently drop the tracked id. The mapper emits
                // TOOL_CALL_END only while a tool call is open, so this is
                // close-once like the text close below.
                for (var agUiEvent : eventMapper.closeOpenToolCall()) {
                    writer.write(agUiEvent);
                }
                // Pipeline-routed dispatches (runtime → DispatchDecorators →
                // this session) finish with complete() and never emit a
                // terminal AiEvent.TextComplete, which used to leave the AG-UI
                // text message dangling (TEXT_MESSAGE_START with no
                // TEXT_MESSAGE_END). Route a TextComplete through the mapper:
                // it emits TEXT_MESSAGE_END only while a message is open, so
                // legacy emitters that already closed the message with an
                // explicit TextComplete don't get a duplicate END.
                for (var agUiEvent : eventMapper.toAgUi(
                        new AiEvent.TextComplete(summary != null ? summary : ""))) {
                    writer.write(agUiEvent);
                }
                writer.write(new AgUiEvent.RunFinished(runContext.runId(), runContext.threadId()));
                eventMapper.reset();
            } finally {
                stateLock.unlock();
            }
            delegate.complete(summary);
        }

        @Override
        public void error(Throwable t) {
            if (terminateWithError(AgUiEventMapper.runErrorMessage(t.getMessage(), t),
                AgUiEventMapper.runErrorCode(t))) {
                delegate.error(t);
            }
        }

        /**
         * Writes RUN_ERROR and closes the session, unless a terminal frame was
         * already written.
         *
         * @return whether this call ended the run
         */
        private boolean terminateWithError(String message, String code) {
            stateLock.lock();
            try {
                if (!closed.compareAndSet(false, true)) {
                    return false;
                }
                errored = true;
                // No TEXT_MESSAGE_END here: the AG-UI protocol permits
                // RUN_ERROR as a terminal hard-abort while a text message is
                // open, and fabricating an END would signal normal completion
                // of a message that failed mid-stream. The mapper reset drops
                // the open-message state.
                writer.write(new AgUiEvent.RunError(runContext.runId(), message, code));
                eventMapper.reset();
                return true;
            } finally {
                stateLock.unlock();
            }
        }

        @Override public boolean isClosed() { return closed.get(); }

        @Override public boolean hasErrored() { return errored; }
        // sendContent intentionally NOT overridden: the StreamingSession
        // default routes Content.Text through send() (a TextDelta on the
        // wire) and drops binary variants with a content.binary.dropped
        // metadata breadcrumb — the empty override here used to swallow
        // code-execution artifacts with no event and no breadcrumb.

        @Override
        public void emit(AiEvent event) {
            if (event instanceof AiEvent.Complete done) {
                // RUN_FINISHED ends the run: an emitted Complete finishes it
                // exactly like complete(), as StreamingSession#emit routes it.
                complete(done.summary());
                return;
            }
            if (event instanceof AiEvent.Error error) {
                // RUN_ERROR ends the run: route it through the terminal path,
                // as StreamingSession#emit routes an Error to error(Throwable).
                var message = AgUiEventMapper.runErrorMessage(error.message(), null);
                if (terminateWithError(message, error.code())) {
                    delegate.error(new IllegalStateException(message));
                }
                return;
            }
            stateLock.lock();
            try {
                if (closed.get()) {
                    // Frames after RUN_FINISHED / RUN_ERROR are AG-UI protocol
                    // violations — drop late emissions once the run is terminal.
                    return;
                }
                for (var agUiEvent : eventMapper.toAgUi(event)) {
                    writer.write(agUiEvent);
                }
            } finally {
                stateLock.unlock();
            }
        }

        @Override
        public void stream(String message) {
            streamThroughPipeline(pipeline, runContext, message, this);
        }
    }

    /**
     * Runs {@code message} through {@code pipeline} with {@code session} as
     * the session it streams into, so the run reaches the AG-UI wire. Shared
     * by both AG-UI session types, which must stream the same way.
     *
     * @throws UnsupportedOperationException when there is no pipeline: the
     *         prompt would otherwise produce no AG-UI frame at all
     */
    static void streamThroughPipeline(org.atmosphere.ai.AiPipeline pipeline, RunContext runContext,
                                      String message, StreamingSession session) {
        streamThroughPipeline(pipeline, runContext, message, session, java.util.Map.of());
    }

    /**
     * {@link #streamThroughPipeline(org.atmosphere.ai.AiPipeline, RunContext, String, StreamingSession)}
     * with request metadata for the pipeline turn, such as
     * {@link org.atmosphere.ai.AiRequest#RESPONSE_TYPE_METADATA_KEY} for an
     * agent whose AG-UI surface answers with a structured type.
     *
     * @param metadata the turn's request metadata; empty for none
     * @throws UnsupportedOperationException when there is no pipeline
     */
    public static void streamThroughPipeline(org.atmosphere.ai.AiPipeline pipeline, RunContext runContext,
                                             String message, StreamingSession session,
                                             java.util.Map<String, Object> metadata) {
        if (pipeline == null) {
            throw new UnsupportedOperationException(
                    "stream(String) requires an AiPipeline. "
                            + "Ensure the AG-UI handler is registered with a pipeline.");
        }
        // Fast-path: route @RequiresApproval protocol responses
        // ("/__approval/<id>/approve") through the pipeline's
        // ApprovalRegistry before treating them as new prompts. AG-UI
        // surfaces tool approval UIs via client state-deltas; the
        // client sends the approval outcome back as a STREAM input
        // message that must land on the parked VT rather than being
        // dispatched to the LLM as a literal user prompt.
        if (org.atmosphere.ai.approval.ApprovalRegistry.isApprovalMessage(message)
                && (pipeline.tryResolveApproval(message,
                                new org.atmosphere.ai.PipelineCaller(runContext.threadId(), null))
                        || org.atmosphere.ai.human.HumanInputs.isHumanInputMessage(message))) {
            return;
        }
        if (org.atmosphere.ai.approval.ApprovalRegistry.isApprovalMessage(message)) {
            // Answered already, expired, or parked by another thread: not a prompt either.
            session.error(new IllegalStateException("No approval of this id is waiting in this thread"));
            return;
        }
        pipeline.execute(new org.atmosphere.ai.PipelineCaller(
                        conversationId(runContext), null, runContext.threadId()),
                message, session, metadata == null ? java.util.Map.of() : metadata);
    }

    /**
     * The key a run's conversation is kept under. The thread id is the client's:
     * as it is, it could be the tracking id another client's conversation is kept
     * under in the same memory. No tracking id contains a dot, and the key can
     * name a file wherever the thread id can.
     *
     * @param runContext the run
     * @return the conversation id its pipeline runs under
     */
    public static String conversationId(RunContext runContext) {
        return CONVERSATION_PREFIX + runContext.threadId();
    }

    /**
     * The session a {@code @Prompt} method sees on an AG-UI surface that
     * answers with {@code responseType}: its {@code stream} asks the pipeline
     * for that type, so the parsed fields and object reach the client as state
     * events. Without a type or a pipeline, {@code wireSession} itself.
     *
     * @param responseType the structured type, or {@code null} for text
     */
    public static StreamingSession typedSession(org.atmosphere.ai.AiPipeline pipeline, RunContext runContext,
                                                StreamingSession wireSession, Class<?> responseType) {
        if (responseType == null || pipeline == null) {
            return wireSession;
        }
        var metadata = java.util.Map.<String, Object>of(
                org.atmosphere.ai.AiRequest.RESPONSE_TYPE_METADATA_KEY, responseType);
        return new org.atmosphere.ai.DelegatingStreamingSession(wireSession) {
            @Override
            public void stream(String message) {
                streamThroughPipeline(pipeline, runContext, message, delegate, metadata);
            }
        };
    }

    private static final class NoOpStreamingSession implements StreamingSession {
        private final String id = UUID.randomUUID().toString();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        @Override public String sessionId() { return id; }
        @Override public void send(String text) { }
        @Override public void sendMetadata(String key, Object value) { }
        @Override public void progress(String message) { }
        @Override public void complete() { closed.set(true); }
        @Override public void complete(String summary) { closed.set(true); }
        @Override public void error(Throwable t) { closed.set(true); }
        @Override public boolean isClosed() { return closed.get(); }
        @Override public void emit(AiEvent event) { }
        @Override public void sendContent(Content content) { }
    }
}
