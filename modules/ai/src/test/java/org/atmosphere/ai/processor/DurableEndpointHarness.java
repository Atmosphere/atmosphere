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
package org.atmosphere.ai.processor;

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiCapability;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiConversationMemory;
import org.atmosphere.ai.AiInterceptor;
import org.atmosphere.ai.ExecutionHandle;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.filter.AiStreamMessage;
import org.atmosphere.ai.resume.DurableRunConfig;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.RunReattachSupport;
import org.atmosphere.ai.resume.RunRegistries;
import org.atmosphere.ai.resume.RunRegistryHolder;
import org.atmosphere.config.managed.AnnotatedLifecycle;
import org.atmosphere.container.BlockingIOCometSupport;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.DefaultBroadcaster;
import org.atmosphere.cpr.DefaultBroadcasterFactory;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.cpr.RawMessage;
import org.atmosphere.util.ExecutorsFactory;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * One application serving a durable {@code @AiEndpoint} in a test: its
 * configuration with a spine installed over a given journal, its handlers, and
 * real connections whose frames are recorded. The handler's own prompt path
 * runs, the way a deployed endpoint runs it.
 */
// Real AtmosphereResourceImpl connections through the deprecated 6-arg constructor,
// as AiEndpointHandlerRoomRunTest does: no non-deprecated public constructor builds
// a standalone resource for a unit test.
@SuppressWarnings("deprecation")
final class DurableEndpointHarness implements AutoCloseable {

    static final String PATH = "/ai/durable-prompt";

    private final AtmosphereConfig config;
    private final DefaultBroadcasterFactory factory;
    private final Broadcaster room;
    private final List<AiEndpointHandler> handlers = new CopyOnWriteArrayList<>();
    // The node's spine: close() stops the lease renewal of a drive the test left running.
    private final DurableRunSpine spine;
    private final Map<String, List<String>> written = new ConcurrentHashMap<>();

    /**
     * An application whose durable runs are journaled in {@code journal}, the
     * lease held under {@code owner} for {@code leaseTtl}; a successful run's
     * history is kept, so a test can read it afterwards.
     */
    DurableEndpointHarness(EffectJournal journal, String owner, Duration leaseTtl) {
        this(journal, owner, leaseTtl, true);
    }

    /**
     * {@link #DurableEndpointHarness(EffectJournal, String, Duration)} for a node
     * that renews its live drives' leases ({@code renewsLeases}) or, as one
     * that crashed, does not: a drive the test leaves blocked then loses its
     * lease once {@code leaseTtl} passed.
     */
    DurableEndpointHarness(EffectJournal journal, String owner, Duration leaseTtl, boolean renewsLeases) {
        this(journal, owner, leaseTtl, renewsLeases, Map.of());
    }

    /**
     * {@link #DurableEndpointHarness(EffectJournal, String, Duration, boolean)}
     * for an application with {@code initParams}, set before anything of the
     * application reads them.
     */
    DurableEndpointHarness(EffectJournal journal, String owner, Duration leaseTtl, boolean renewsLeases,
                           Map<String, String> initParams) {
        RunRegistryHolder.reset();
        config = frameworkWith(initParams).getAtmosphereConfig();
        factory = new DefaultBroadcasterFactory();
        factory.configure(DefaultBroadcaster.class, "NEVER", config);
        config.framework().setBroadcasterFactory(factory);
        room = factory.get(DefaultBroadcaster.class, PATH + "/" + UUID.randomUUID());
        spine = new DurableRunSpine(journal,
                new DurableRunConfig(true, leaseTtl, true), owner, null,
                renewsLeases ? DurableRunSpine.LeaseTicker.VIRTUAL_THREAD : (tick, period) -> () -> { });
        DurableRuns.of(config).install(spine);
    }

    /** A framework, not initialized, whose configuration reads {@code initParams}. */
    static AtmosphereFramework frameworkWith(Map<String, String> initParams) {
        var params = mock(jakarta.servlet.ServletConfig.class);
        when(params.getServletContext()).thenReturn(mock(jakarta.servlet.ServletContext.class));
        var framework = new AtmosphereFramework() {
            {
                servletConfig(params, true);
            }
        };
        initParams.forEach(framework::addInitParameter);
        return framework;
    }

    AtmosphereConfig config() {
        return config;
    }

    /** The application's spine. */
    DurableRunSpine spine() {
        return DurableRuns.of(config).spine();
    }

    /**
     * A handler deployed in this application at {@link #PATH} for
     * {@code endpoint}, whose {@code @Prompt} method is
     * {@code onPrompt(String, StreamingSession)}, driving {@code runtime}.
     */
    AiEndpointHandler deploy(Class<?> endpoint, AgentRuntime runtime, AiConversationMemory memory) throws Exception {
        return deploy(endpoint, runtime, memory, Map.of());
    }

    /** {@link #deploy(Class, AgentRuntime, AiConversationMemory)} with {@code injectables} for its turns. */
    AiEndpointHandler deploy(Class<?> endpoint, AgentRuntime runtime, AiConversationMemory memory,
                             Map<Class<?>, Object> injectables) throws Exception {
        var handler = new AiEndpointHandler(endpoint.getDeclaredConstructor().newInstance(),
                endpoint.getDeclaredMethod("onPrompt", String.class, StreamingSession.class),
                30_000L, "", PATH, runtime, List.<AiInterceptor>of(), memory,
                AnnotatedLifecycle.scan(endpoint), new org.atmosphere.ai.tool.DefaultToolRegistry(),
                List.of(), List.of(), org.atmosphere.ai.AiMetrics.NOOP, List.of(), null, injectables);
        handler.init(config);
        handlers.add(handler);
        return handler;
    }

    /**
     * {@link #deploy(Class, AgentRuntime, AiConversationMemory, Map)} for an
     * endpoint whose {@code @Prompt} method is {@code onPrompt(parameterTypes)}.
     */
    AiEndpointHandler deploy(Class<?> endpoint, Class<?>[] parameterTypes, AgentRuntime runtime,
                             AiConversationMemory memory, Map<Class<?>, Object> injectables) throws Exception {
        return deploy(endpoint, parameterTypes, runtime, memory, injectables, 30_000L);
    }

    /**
     * {@link #deploy(Class, Class[], AgentRuntime, AiConversationMemory, Map)}
     * whose turns time out after {@code timeoutMillis}.
     */
    AiEndpointHandler deploy(Class<?> endpoint, Class<?>[] parameterTypes, AgentRuntime runtime,
                             AiConversationMemory memory, Map<Class<?>, Object> injectables,
                             long timeoutMillis) throws Exception {
        var handler = new AiEndpointHandler(endpoint.getDeclaredConstructor().newInstance(),
                endpoint.getDeclaredMethod("onPrompt", parameterTypes),
                timeoutMillis, "", PATH, runtime, List.<AiInterceptor>of(), memory,
                AnnotatedLifecycle.scan(endpoint), new org.atmosphere.ai.tool.DefaultToolRegistry(),
                List.of(), List.of(), org.atmosphere.ai.AiMetrics.NOOP, List.of(), null, injectables);
        handler.init(config);
        handlers.add(handler);
        return handler;
    }

    /** Every frame {@code r} was written, raw, in order. */
    List<String> written(AtmosphereResource r) {
        return List.copyOf(written.getOrDefault(r.uuid(), List.of()));
    }

    /** A connection authenticated as {@code user}; what it is written is recorded. */
    AtmosphereResourceImpl connection(String user) {
        return connection(user, AtmosphereResponseImpl.newInstance());
    }

    /**
     * A connection authenticated as {@code user} answered through
     * {@code response}: what a reattach writes to its writer is the
     * response's to record.
     */
    AtmosphereResourceImpl connection(String user, org.atmosphere.cpr.AtmosphereResponse response) {
        var request = AtmosphereRequestImpl.newInstance();
        if (user != null) {
            request.setAttribute("ai.userId", user);
        }
        var r = new AtmosphereResourceImpl(config, room, request, response,
                mock(BlockingIOCometSupport.class), new Recorder());
        r.transport(AtmosphereResource.TRANSPORT.WEBSOCKET);
        room.addAtmosphereResource(r);
        return r;
    }

    /**
     * A WebSocket of {@code user} ({@code null} for nobody) that
     * {@code handler} admitted and suspended under the tracking id
     * {@code uuid}: whose it is is recorded on it, as on a deployed
     * endpoint's. What it is written is recorded.
     */
    AtmosphereResourceImpl opened(AiEndpointHandler handler, String user, String uuid) throws Exception {
        var r = open(handler, user, uuid, "websocket");
        assertTrue(r.isSuspended(), "the endpoint must have admitted the connection");
        return r;
    }

    /**
     * A long-polling client of {@code user} ({@code null} for nobody) under the
     * tracking id {@code uuid}, between two polls: its poll was suspended by
     * {@code handler} and has returned.
     */
    void polled(AiEndpointHandler handler, String user, String uuid) throws Exception {
        var poll = open(handler, user, uuid, "long-polling");
        assertTrue(poll.isSuspended(), "the endpoint must have admitted the poll");
        poll.resume();
        assertTrue(handler.liveConnection(uuid).isEmpty(), "no poll is suspended");
        // As the end of its request does.
        config.resourcesFactory().remove(uuid);
        assertTrue(handler.usesTrackingId(uuid), "the client is between two polls");
    }

    /** A connection {@code handler} was asked to open, admitted or not. */
    AtmosphereResourceImpl open(AiEndpointHandler handler, String user, String uuid, String transport)
            throws Exception {
        var r = connecting(user, uuid, transport);
        handler.onRequest(r);
        return r;
    }

    /** A connection of {@code user} ({@code null} for nobody) under {@code uuid} no endpoint was given yet. */
    AtmosphereResourceImpl connecting(String user, String uuid, String transport) {
        var request = new AtmosphereRequestImpl.Builder().method("GET").pathInfo(PATH)
                .headers(new java.util.HashMap<>(Map.of(HeaderConfig.X_ATMOSPHERE_TRANSPORT, transport,
                        HeaderConfig.X_ATMOSPHERE_TRACKING_ID, uuid)))
                .build();
        if (user != null) {
            request.setAttribute("ai.userId", user);
        }
        return new AtmosphereResourceImpl(config, room, request, AtmosphereResponseImpl.newInstance(),
                mock(BlockingIOCometSupport.class), new Recorder());
    }

    /**
     * A client of this application reconnecting over WebSocket under the new
     * tracking id {@code uuid}, authenticated as {@code user}, with the id of
     * {@code runId}: driven through {@code handler}'s connect path, which
     * resumes a run it does not have from the journal.
     */
    AtmosphereResource reconnect(AiEndpointHandler handler, String uuid, String user, String runId)
            throws Exception {
        return reconnect(handler, uuid, user, runId, new StringWriter());
    }

    /** {@link #reconnect(AiEndpointHandler, String, String, String)}, what it is written kept in {@code into}. */
    AtmosphereResource reconnect(AiEndpointHandler handler, String uuid, String user, String runId,
                                 StringWriter into) throws Exception {
        var resource = mock(AtmosphereResource.class);
        var request = mock(AtmosphereRequest.class);
        var response = mock(AtmosphereResponse.class);
        when(resource.uuid()).thenReturn(uuid);
        when(resource.getRequest()).thenReturn(request);
        when(resource.getResponse()).thenReturn(response);
        when(response.getWriter()).thenReturn(new PrintWriter(into));
        when(resource.getAtmosphereConfig()).thenReturn(config);
        when(resource.getBroadcaster()).thenReturn(room);
        when(resource.transport()).thenReturn(AtmosphereResource.TRANSPORT.WEBSOCKET);
        when(resource.isSuspended()).thenReturn(true);
        doAnswer(invocation -> resource).when(resource).addEventListener(any());
        doAnswer(invocation -> resource).when(resource).removeEventListener(any());
        when(request.getMethod()).thenReturn("GET");
        when(request.getAttribute("ai.userId")).thenReturn(user);
        when(request.getAttribute(RunReattachSupport.RUN_ID_ATTRIBUTE)).thenReturn(runId);
        var attributes = new ConcurrentHashMap<String, Object>();
        doAnswer(invocation -> attributes.put(invocation.getArgument(0), invocation.getArgument(1)))
                .when(request).setAttribute(anyString(), any());
        when(request.getAttribute(RunReattachSupport.ROOM_JOIN_MARK_ATTRIBUTE))
                .thenAnswer(invocation -> attributes.get(RunReattachSupport.ROOM_JOIN_MARK_ATTRIBUTE));
        handler.onRequest(resource);
        return resource;
    }

    /** The text and terminal frames {@code r} was written, as {@code type:data}, in order. */
    List<String> frames(AtmosphereResource r) {
        var out = new ArrayList<String>();
        for (var frame : written.getOrDefault(r.uuid(), List.of())) {
            AiStreamMessage msg;
            try {
                msg = AiStreamMessage.parse(frame);
            } catch (RuntimeException notJson) {
                continue;
            }
            if (msg == null) {
                continue;
            }
            var type = msg.type();
            if ("streaming-text".equals(type) || "complete".equals(type)
                    || "cancelled".equals(type) || "error".equals(type)) {
                out.add(msg.data() == null || msg.data().isEmpty() ? type : type + ":" + msg.data());
            }
        }
        return out;
    }

    /** Waits for {@code r} to have been written a terminal frame. */
    void awaitTerminal(AtmosphereResource r) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var frames = frames(r);
            if (!frames.isEmpty()) {
                var last = frames.get(frames.size() - 1);
                if (last.startsWith("complete") || last.startsWith("cancelled") || last.startsWith("error")) {
                    return;
                }
            }
            Thread.sleep(10);
        }
        throw new AssertionError("no terminal frame for " + r.uuid() + ": " + written.get(r.uuid()));
    }

    /** Waits for the run {@code runId} to have left this application's live registry. */
    void awaitRunEnd(String runId) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (RunRegistries.of(config).lookup(runId).isPresent() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(RunRegistries.of(config).lookup(runId).isEmpty(), "the run must have ended");
    }

    /** Waits for {@code thread} (a {@code @Prompt} thread) to have ended, its durable drive with it. */
    static void awaitEnd(Thread thread) throws InterruptedException {
        assertTrue(thread != null, "the @Prompt method must have run");
        assertTrue(thread.join(Duration.ofSeconds(10)), "the @Prompt thread must have ended");
    }

    /** Waits up to ten seconds for {@code condition}. */
    static void awaitThat(java.util.function.BooleanSupplier condition, String what) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    @Override
    public void close() {
        handlers.forEach(AiEndpointHandler::destroy);
        spine.close();
        RunRegistryHolder.reset();
        room.destroy();
        factory.destroy();
        ExecutorsFactory.reset(config);
    }

    private final class Recorder implements AtmosphereHandler {
        @Override
        public void onRequest(AtmosphereResource r) {
        }

        @Override
        public void onStateChange(AtmosphereResourceEvent e) {
            var msg = e.getMessage();
            var text = msg instanceof RawMessage raw ? String.valueOf(raw.message()) : String.valueOf(msg);
            written.computeIfAbsent(e.getResource().uuid(), k -> new CopyOnWriteArrayList<>()).add(text);
        }

        @Override
        public void destroy() {
        }
    }

    /**
     * A runtime other than BuiltIn: it answers {@code "answer to <message>"}
     * and completes, records no request in the journal, and counts its calls.
     */
    static final class StubRuntime implements AgentRuntime {
        final AtomicInteger calls = new AtomicInteger();
        /** The conversation history each call was given. */
        final List<List<org.atmosphere.ai.llm.ChatMessage>> histories = new CopyOnWriteArrayList<>();
        /** The conversation each call named. */
        final List<String> conversationIds = new CopyOnWriteArrayList<>();
        /** Whether a call completes the session; a model turn inside a longer turn leaves it open. */
        volatile boolean completes = true;

        @Override
        public String name() {
            return "stub";
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public void configure(AiConfig.LlmSettings settings) {
        }

        @Override
        public Set<AiCapability> capabilities() {
            return Set.of(AiCapability.TEXT_STREAMING);
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            calls.incrementAndGet();
            histories.add(context.history() != null ? List.copyOf(context.history()) : List.of());
            conversationIds.add(String.valueOf(context.conversationId()));
            session.send("answer to " + context.message());
            if (completes) {
                session.complete();
            }
        }

        @Override
        public ExecutionHandle executeWithHandle(AgentExecutionContext context, StreamingSession session) {
            execute(context, session);
            return ExecutionHandle.completed();
        }
    }

    /** An output sink for a resume that names its run and records what it is sent. */
    static final class SinkSession implements StreamingSession {
        private final String runId;
        final StringBuilder text = new StringBuilder();
        volatile boolean closed;

        SinkSession(String runId) {
            this.runId = runId;
        }

        @Override
        public java.util.Optional<String> runId() {
            return java.util.Optional.of(runId);
        }

        @Override
        public String sessionId() {
            return "sink-" + runId;
        }

        @Override
        public void send(String chunk) {
            text.append(chunk);
        }

        @Override
        public void sendMetadata(String key, Object value) {
        }

        @Override
        public void progress(String message) {
        }

        @Override
        public void complete() {
            closed = true;
        }

        @Override
        public void complete(String summary) {
            closed = true;
        }

        @Override
        public void error(Throwable t) {
            closed = true;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }
    }
}
