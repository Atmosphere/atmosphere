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

import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiConversationMemory;
import org.atmosphere.ai.AiGuardrail;
import org.atmosphere.ai.AiInterceptor;
import org.atmosphere.ai.AiMetrics;
import org.atmosphere.ai.AiStreamingSession;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.ContextProvider;
import org.atmosphere.ai.DefaultStreamingSession;
import org.atmosphere.ai.LongPollingReplies;
import org.atmosphere.ai.LongPollingRoomReplies;
import org.atmosphere.ai.PostPromptHook;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.StreamingSessionSweeper;
import org.atmosphere.ai.StreamingSessions;
import org.atmosphere.ai.TracingCapturingSession;
import org.atmosphere.ai.cache.AiResponseCacheInspector;
import org.atmosphere.ai.approval.ApprovalRegistry;
import org.atmosphere.ai.tool.DefaultToolRegistry;
import org.atmosphere.ai.tool.ToolRegistry;
import org.atmosphere.config.managed.AnnotatedLifecycle;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.cpr.AtmosphereHandler;
import java.security.Principal;

import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.AtmosphereResourceHeartbeatEventListener;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceEventImpl;
import org.atmosphere.cpr.AtmosphereResourceEventListenerAdapter;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.BroadcastFilter;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.cpr.RawMessage;
import org.atmosphere.util.IOUtils;
import org.atmosphere.util.PayloadTooLargeException;
import org.atmosphere.util.Utils;
import org.atmosphere.handler.AbstractReflectorAtmosphereHandler;
import org.atmosphere.interceptor.InvokationOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;

/**
 * {@link AtmosphereHandler} for {@link org.atmosphere.ai.annotation.AiEndpoint @AiEndpoint}
 * classes. Handles connect, disconnect, and message events, dispatching prompt handling
 * to the {@code @Prompt} method on a virtual thread. Broadcast responses flow through
 * the standard {@code AsyncIOWriter} interceptor chain.
 */
public class AiEndpointHandler extends AbstractReflectorAtmosphereHandler
        implements AtmosphereResourceHeartbeatEventListener, org.atmosphere.ai.HandoffTarget {

    /**
     * Request attribute key for the system prompt configured on the {@code @AiEndpoint}.
     * The {@code @Prompt} method can retrieve this via
     * {@code resource.getRequest().getAttribute(AiEndpointHandler.SYSTEM_PROMPT_ATTRIBUTE)}.
     */
    public static final String SYSTEM_PROMPT_ATTRIBUTE = "org.atmosphere.ai.systemPrompt";

    /**
     * Request attribute naming the handler that suspended a connection. A prompt
     * is dispatched only to a connection of the endpoint it was posted to: the
     * tracking id resolves framework-wide, and another endpoint's connection
     * would get this endpoint's {@code @Prompt} and reply settings.
     */
    static final String ENDPOINT_HANDLER_ATTRIBUTE = "org.atmosphere.ai.endpointHandler";

    /**
     * Request attribute holding the identity a connection was suspended under:
     * the {@link FrameworkConfig#AUTH_PRINCIPAL} name, else the servlet
     * principal's name, else an {@code ai.userId} set before this handler ran.
     * Absent for an anonymous connection. Recorded at suspend time, before
     * {@code @Ready} code or {@link #resolveRunOwner} write {@code ai.userId}
     * onto the request, so it holds what the auth layer established. A prompt
     * runs only on a connection whose identity is its sender's.
     */
    static final String CONNECTION_OWNER_ATTRIBUTE = LongPollingReplies.CONNECTION_OWNER_ATTRIBUTE;

    /**
     * Request attribute marking a connection this handler is still setting up:
     * set before it is suspended, removed once {@code @Ready} ran and it carries
     * its path params and system prompt. Suspending it writes the protocol
     * handshake, so its client knows its tracking id, and may post a prompt,
     * before {@code @Ready} runs; such a prompt waits for the set-up to end
     * instead of running without what {@code @Ready} sets.
     */
    static final String CONNECTION_SETTING_UP_ATTRIBUTE = "org.atmosphere.ai.connectionSettingUp";

    /**
     * Request attribute: the broadcaster of the {@code broadcastReply} room a
     * WebSocket, SSE or streaming connection joined, held from its suspend so
     * its departure reaches that room, not one the resource recreates.
     */
    static final String ROOM_BROADCASTER_ATTRIBUTE = "org.atmosphere.ai.roomBroadcaster";

    /**
     * Init-param: the largest prompt body, in bytes, an SSE, streaming or
     * long-polling POST may carry; a larger one is answered {@code 413} without
     * being read past the limit. WebSocket frames are bounded by the
     * container's WebSocket message size instead.
     */
    public static final String MAX_PROMPT_BYTES_PARAM = "org.atmosphere.ai.prompt.maxBytes";

    /** Default {@link #MAX_PROMPT_BYTES_PARAM}: 1 MiB. */
    static final int DEFAULT_MAX_PROMPT_BYTES = 1024 * 1024;

    /**
     * Identity of a request whose servlet principal could not be read: equal to
     * no identity, so a connection or a prompt carrying it is never matched.
     */
    private static final Object UNRESOLVED_IDENTITY = new Object();

    private static final Logger logger = LoggerFactory.getLogger(AiEndpointHandler.class);

    /**
     * Request attribute prefix for path parameters extracted from the
     * {@code @AiEndpoint} path template. For example, a path template
     * {@code /atmosphere/chat/{room}} sets the attribute
     * {@code org.atmosphere.ai.pathParam.room} on each request.
     */
    public static final String PATH_PARAM_ATTRIBUTE_PREFIX = "org.atmosphere.ai.pathParam.";

    private final Object target;
    private final Method promptMethod;
    private final long suspendTimeout;
    private final String systemPrompt;
    private final String pathTemplate;
    /** The application this endpoint was deployed in ({@link #init}), or {@code null}. */
    private volatile AtmosphereConfig durableConfig;
    private final AgentRuntime runtime;
    /** The AI environment last seen on a request ({@link #environmentFor}). */
    private volatile org.atmosphere.ai.AiEnvironment environment;
    private final List<AiInterceptor> interceptors;
    private final AiConversationMemory memory;
    private final AnnotatedLifecycle lifecycle;
    private final ToolRegistry toolRegistry;
    private final List<AiGuardrail> guardrails;
    private final List<ContextProvider> contextProviders;
    private final AiMetrics metrics;
    private final List<BroadcastFilter> broadcastFilters;
    private final String endpointModel;
    private final Map<Class<?>, Object> injectables;
    private final PromptMethodInvoker promptInvoker;
    private final PromptRepollGate repollGate;
    /**
     * Runs the reattach of a WebSocket connection (its run's replay, then the
     * rest of the run): never on the thread that opened the connection. A
     * container may open it on its I/O event loop (Quarkus opens a JSR 356
     * WebSocket on a Vert.x event loop), where a write waits for the previous
     * send to complete and that completion runs on the same loop: the replay's
     * writes would block the loop until the write timeout, then fail.
     */
    private volatile java.util.concurrent.Executor webSocketReattach = Thread::startVirtualThread;
    /**
     * Run between an accepted answer to a parked run's question and the
     * answering connection following the woken run; a test that has the woken
     * run end first sets it. Nothing by default.
     */
    private volatile java.util.function.Consumer<String> beforeFollowingWokenRun = runId -> { };
    /**
     * Tracking id of a lost connection -> the release of its conversation memory
     * and tape state, waiting for the runs its loss detached to end. Bounded by
     * those runs: an entry is removed when the last of them ends.
     */
    private final ConcurrentHashMap<String, DeferredRelease> deferredReleases = new ConcurrentHashMap<>();

    /**
     * The runs a lost connection's state waits for, and whether a connection
     * came back under its tracking id meanwhile — atmosphere.js reconnects
     * under the id it holds, and that connection then owns the state.
     */
    private record DeferredRelease(int runs, boolean back) {
    }

    /**
     * Tracking id -> the WebSocket, SSE, streaming or long-polling connection
     * suspended under it last. atmosphere.js reconnects, or polls again, under the id it
     * holds, often before the server notices the connection it replaces is gone
     * (an idle timeout, a failed write, a poll the client gave up on): the late
     * departure of the replaced connection then leaves the state keyed by the
     * id to the live one. An entry is removed when its connection ends: a
     * departure, a suspend timeout or a resume, which is how a poll ends once
     * its reply is written.
     */
    private final ConcurrentHashMap<String, AtmosphereResource> liveConnections = new ConcurrentHashMap<>();

    /**
     * The identity each tracking id belongs to here: the one of the first
     * authenticated connection opened under it. A client may name any tracking
     * id, and what is kept by id (the conversation memory, the runs, the
     * replies waiting for a poll) goes on with the next connection under it,
     * so a connection of another identity is refused the id
     * ({@link #admitConnection}). Held for as long as that state is: released
     * with it ({@link #releaseConnectionState}, {@link #releaseKeptMemory}),
     * so the id of a connection that left is not free while its conversation
     * is kept for a run or a reconnect. A client that stops without a
     * departure (a suspend timeout, a long-polling client that polls no more)
     * releases nothing: its id expires instead ({@link #expireTrackingId}).
     * A connection nobody authenticated
     * holds no id: the tracking id is then the only credential, and any
     * client that names it carries the connection on. At most
     * {@link #MAX_TRACKING_ID_OWNERS} ids.
     */
    private final ConcurrentHashMap<String, TrackingIdClaim> trackingIdOwners = new ConcurrentHashMap<>();

    /**
     * Whose a tracking id is.
     *
     * @param owner     the identity, as {@link #requestIdentity} gives it
     * @param admitting the connections of the owner admitted under the id and
     *                  not yet tracked as live or given up: the id is not
     *                  released under them
     * @param seenNanos when a connection of the owner was last admitted, or
     *                  stopped being live
     * @param expiring  what the id holds is being released
     *                  ({@link #expireTrackingId}): no connection is admitted
     *                  under it until that ends
     * @param told      the interceptors were told of the owner's departure,
     *                  with its history, and no connection of the owner was
     *                  admitted since: a release that is tried again does not
     *                  tell them twice
     */
    private record TrackingIdClaim(Object owner, int admitting, long seenNanos, boolean expiring, boolean told) {

        TrackingIdClaim(Object owner, int admitting, long seenNanos) {
            this(owner, admitting, seenNanos, false, false);
        }

        /** The claim with {@code seenNanos} as its last sign of its owner. */
        TrackingIdClaim seen(long seenNanos) {
            return new TrackingIdClaim(owner, admitting, seenNanos, expiring, told);
        }
    }

    /** What {@link #admitConnection} decided for a connection. */
    enum Admission {
        /** Admitted under an id its identity holds; {@link #admissionSettled} ends the admission. */
        HOLDING,
        /** Admitted under an id nobody holds: the connection has no identity to hold it by. */
        UNCLAIMED,
        /** Refused: the id is another identity's, or in use at another AI endpoint of the application. */
        REFUSED,
        /** Refused: no room to record the id as its identity's. */
        FULL,
        /** Refused for now: what the id held is being released. */
        EXPIRING,
        /** Refused for now: whose the conversation stored under the id is could not be read. */
        UNREADABLE
    }

    /**
     * How many tracking ids {@link #trackingIdOwners} holds at most. The idle
     * ids expire at each pass of the sweeper ({@link #sweepIdleTrackingIds}),
     * and at the bound a connecting thread expires a few itself
     * ({@link #pruneTrackingIdOwners}); when none is idle an authenticated
     * connection under a new id is refused rather than left without an owner.
     * The bound is checked before the id is recorded, so the map can exceed it
     * by the number of threads recording a new id at the same time.
     */
    static final int MAX_TRACKING_ID_OWNERS = 100_000;

    /** How many idle ids a connecting thread expires at the bound before it goes on. */
    static final int PRUNE_BATCH = 8;

    /** The bound in effect: {@link #MAX_TRACKING_ID_OWNERS} unless a test set another. */
    private volatile int maxTrackingIdOwners = MAX_TRACKING_ID_OWNERS;

    /** Set the bound on the tracking ids held at once; for tests. */
    void maxTrackingIdOwners(int max) {
        this.maxTrackingIdOwners = max;
    }

    /** Set while one connecting thread makes room at the bound: the others do not scan too. */
    private final java.util.concurrent.atomic.AtomicBoolean pruningTrackingIds =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * How long an id stays its owner's with no connection of the owner under
     * it and no run going on for it: longer than a long-polling client is
     * between polls. Past it the id expires ({@link #expireTrackingId}). Read
     * from the application's environment when first needed
     * ({@code atmosphere.ai.tracking-id.idle}).
     */
    private volatile Duration trackingIdIdle;

    /** Set how long an idle tracking id stays its owner's; for tests. */
    void trackingIdIdle(Duration idle) {
        this.trackingIdIdle = idle;
    }

    private Duration trackingIdIdle() {
        var idle = trackingIdIdle;
        if (idle == null) {
            idle = environment().resolveTrackingIdIdle();
            trackingIdIdle = idle;
        }
        return idle;
    }

    /**
     * When a connecting thread last scanned {@link #trackingIdOwners} at the
     * bound and found no idle id, so a map full of ids in use is not scanned
     * for every connection.
     */
    private final java.util.concurrent.atomic.AtomicLong trackingIdOwnersPrunedAt =
            new java.util.concurrent.atomic.AtomicLong();

    /** Whether a pass of {@link #sweepIdleTrackingIds} is running: one at a time. */
    private final java.util.concurrent.atomic.AtomicBoolean sweepingTrackingIds =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** This endpoint's task on the sweeper, from its construction until {@link #destroy()}. */
    private final Runnable trackingIdSweep = this::sweepIdleTrackingIds;

    /** When a refused connection was last logged at WARN: a client decides how often it is refused. */
    private final java.util.concurrent.atomic.AtomicLong refusalWarnedAt =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * The sessions of the runs this endpoint left open after their
     * {@code @Prompt} returned, until each run ends: {@link #destroy()} ends
     * them. Bounded by the run registry's cap on such runs
     * ({@link org.atmosphere.ai.resume.RunRegistry#keepOpenAfterPrompt}),
     * each entry leaving when its run ends (Correctness Invariant #3).
     */
    private final java.util.Set<AiStreamingSession> leftOpenSessions = ConcurrentHashMap.newKeySet();

    /**
     * The sessions of the runs this endpoint started, by run id, until each
     * run ends: {@link #destroy()} cancels those still waiting out a reattach
     * grace, and no other endpoint's. As bounded as the live runs of the run
     * registry, each entry leaving when its run ends (Correctness
     * Invariant #3).
     */
    private final ConcurrentHashMap<String, AiStreamingSession> startedRuns = new ConcurrentHashMap<>();

    /**
     * The turns of this endpoint's runs parked on a human's question, kept so
     * a wake on this node drives the body on into the same run: its
     * registration, its execution handle, its {@code @Prompt} thread's slot
     * and what its request held. One per run the application's
     * {@link org.atmosphere.ai.resume.ParkedRuns} holds, so within its cap;
     * each leaves when its run ends or is forgotten
     * ({@link org.atmosphere.ai.resume.ParkDriver#forget}).
     */
    private final ConcurrentHashMap<String, ParkedTurn> parkedTurns = new ConcurrentHashMap<>();

    /**
     * The connections whose conversation memory was kept when they left, for
     * the runs parked on a question that go on with it: cleared when the last
     * of those runs ends. One per parked run at most.
     */
    private final java.util.Set<String> keptMemory = ConcurrentHashMap.newKeySet();

    /**
     * The parked runs whose wake or restore drive ended here, still held until
     * their wakes let them go: they use their conversation memory no more. One
     * per parked run at most, each removed once its drive's end is handed on.
     * Read and written under {@link #keptMemoryLock}.
     */
    private final java.util.Set<String> endedParkedRuns = new java.util.HashSet<>();

    /**
     * Decides, one at a time, whether a conversation memory still has a
     * parked run going on with it: kept for it, or cleared.
     */
    private final Object keptMemoryLock = new Object();

    /** What drives this endpoint's parked runs on again ({@link EndpointParkDriver}). */
    private final org.atmosphere.ai.resume.ParkDriver parkDriver = new EndpointParkDriver();

    /** Guards {@link #sweeperHeld} and {@link #destroyed}. */
    private final Object lifecycleLock = new Object();

    /**
     * Whether this endpoint holds the streaming-session sweeper
     * ({@link StreamingSessionSweeper#acquire()}) and the reattach grace timer
     * ({@link org.atmosphere.ai.resume.RunDisconnectGrace#acquire()}): from
     * its construction until {@link #destroy()}.
     */
    private boolean sweeperHeld;

    /** Set by {@link #destroy()}: the endpoint holds the sweeper no more, and ends the runs it leaves open. */
    private volatile boolean destroyed;

    /** The long-polling clients whose connection is open: {@code @Ready} runs once per client. */
    private final LongPollingClients longPollingClients = new LongPollingClients(this::replacedByALiveConnection);

    /**
     * @param target       the user's @AiEndpoint instance
     * @param promptMethod the @Prompt-annotated method
     * @param timeout      per-resource suspend timeout in milliseconds
     * @param systemPrompt the system prompt from the @AiEndpoint annotation (may be empty)
     * @param runtime    the resolved AI support implementation
     * @param interceptors the interceptor chain
     */
    public AiEndpointHandler(Object target, Method promptMethod, long timeout,
                             String systemPrompt, AgentRuntime runtime,
                             List<AiInterceptor> interceptors) {
        this(target, promptMethod, timeout, systemPrompt, null, runtime, interceptors,
                null, AnnotatedLifecycle.scan(target.getClass()),
                new DefaultToolRegistry(), List.of(), List.of(), AiMetrics.NOOP, List.of(), null);
    }

    /**
     * @param target       the user's @AiEndpoint instance
     * @param promptMethod the @Prompt-annotated method
     * @param timeout      per-resource suspend timeout in milliseconds
     * @param systemPrompt the system prompt from the @AiEndpoint annotation (may be empty)
     * @param pathTemplate the path template from the @AiEndpoint annotation (e.g. "/chat/{room}")
     * @param runtime    the resolved AI support implementation
     * @param interceptors the interceptor chain
     * @param memory       conversation memory (may be null if disabled)
     * @param lifecycle    the shared lifecycle descriptor from {@link AnnotatedLifecycle#scan}
     */
    public AiEndpointHandler(Object target, Method promptMethod, long timeout,
                             String systemPrompt, String pathTemplate,
                             AgentRuntime runtime,
                             List<AiInterceptor> interceptors,
                             AiConversationMemory memory,
                             AnnotatedLifecycle lifecycle) {
        this(target, promptMethod, timeout, systemPrompt, pathTemplate, runtime,
                interceptors, memory, lifecycle,
                new DefaultToolRegistry(), List.of(), List.of(), AiMetrics.NOOP, List.of(), null);
    }

    /**
     * Full constructor with tools, guardrails, context providers, and metrics.
     */
    public AiEndpointHandler(Object target, Method promptMethod, long timeout,
                             String systemPrompt, String pathTemplate,
                             AgentRuntime runtime,
                             List<AiInterceptor> interceptors,
                             AiConversationMemory memory,
                             AnnotatedLifecycle lifecycle,
                             ToolRegistry toolRegistry,
                             List<AiGuardrail> guardrails,
                             List<ContextProvider> contextProviders,
                             AiMetrics metrics) {
        this(target, promptMethod, timeout, systemPrompt, pathTemplate, runtime,
                interceptors, memory, lifecycle, toolRegistry, guardrails,
                contextProviders, metrics, List.of(), null);
    }

    /**
     * Full constructor with broadcast filters.
     */
    public AiEndpointHandler(Object target, Method promptMethod, long timeout,
                             String systemPrompt, String pathTemplate,
                             AgentRuntime runtime,
                             List<AiInterceptor> interceptors,
                             AiConversationMemory memory,
                             AnnotatedLifecycle lifecycle,
                             ToolRegistry toolRegistry,
                             List<AiGuardrail> guardrails,
                             List<ContextProvider> contextProviders,
                             AiMetrics metrics,
                             List<BroadcastFilter> broadcastFilters) {
        this(target, promptMethod, timeout, systemPrompt, pathTemplate, runtime,
                interceptors, memory, lifecycle, toolRegistry, guardrails,
                contextProviders, metrics, broadcastFilters, null);
    }

    /**
     * Full constructor with per-endpoint model override.
     */
    public AiEndpointHandler(Object target, Method promptMethod, long timeout,
                             String systemPrompt, String pathTemplate,
                             AgentRuntime runtime,
                             List<AiInterceptor> interceptors,
                             AiConversationMemory memory,
                             AnnotatedLifecycle lifecycle,
                             ToolRegistry toolRegistry,
                             List<AiGuardrail> guardrails,
                             List<ContextProvider> contextProviders,
                             AiMetrics metrics,
                             List<BroadcastFilter> broadcastFilters,
                             String endpointModel) {
        this(target, promptMethod, timeout, systemPrompt, pathTemplate, runtime,
                interceptors, memory, lifecycle, toolRegistry, guardrails,
                contextProviders, metrics, broadcastFilters, endpointModel, Map.of());
    }

    /**
     * Full constructor with injectable parameters for {@code @Prompt} methods.
     * The {@code injectables} map provides additional type-to-instance mappings
     * that are resolved by parameter type when invoking the {@code @Prompt} method.
     * This enables modules like {@code atmosphere-coordinator} to inject custom
     * parameters (e.g. {@code AgentFleet}) without modifying this class.
     *
     * @param injectables extra parameters to inject into {@code @Prompt} methods,
     *                    keyed by parameter type
     */
    public AiEndpointHandler(Object target, Method promptMethod, long timeout,
                             String systemPrompt, String pathTemplate,
                             AgentRuntime runtime,
                             List<AiInterceptor> interceptors,
                             AiConversationMemory memory,
                             AnnotatedLifecycle lifecycle,
                             ToolRegistry toolRegistry,
                             List<AiGuardrail> guardrails,
                             List<ContextProvider> contextProviders,
                             AiMetrics metrics,
                             List<BroadcastFilter> broadcastFilters,
                             String endpointModel,
                             Map<Class<?>, Object> injectables) {
        this.target = target;
        this.promptMethod = promptMethod;
        this.suspendTimeout = timeout;
        this.repollGate = new PromptRepollGate(timeout);
        this.systemPrompt = systemPrompt != null ? systemPrompt : "";
        this.pathTemplate = pathTemplate;
        this.runtime = runtime;
        this.interceptors = interceptors != null ? interceptors : List.of();
        this.memory = memory;
        this.lifecycle = lifecycle;
        this.toolRegistry = toolRegistry;
        this.guardrails = guardrails != null ? guardrails : List.of();
        this.contextProviders = contextProviders != null ? contextProviders : List.of();
        this.metrics = metrics != null ? metrics : AiMetrics.NOOP;
        this.broadcastFilters = broadcastFilters != null ? broadcastFilters : List.of();
        this.endpointModel = endpointModel;
        this.injectables = injectables != null ? Map.copyOf(injectables) : Map.of();
        this.promptMethod.setAccessible(true);
        // Shared dispatch seam: binds framework parameters and, when a
        // ToolSandboxBinding claims the @Prompt method (@SandboxTool), wraps
        // each invocation in a framework-owned sandbox scope.
        this.promptInvoker = PromptMethodInvoker.forMethod(target, promptMethod);
        // Last, so a constructor that throws holds nothing: the process-wide
        // sweeper and grace timer, which every path of this endpoint may
        // start (a prompt, a slash command's session, a reattach, a durable
        // re-drive), are held until its destroy lets go (Invariant #1).
        StreamingSessionSweeper.acquire();
        org.atmosphere.ai.resume.RunDisconnectGrace.acquire();
        sweeperHeld = true;
        StreamingSessionSweeper.addTask(trackingIdSweep);
        // What the in-memory one holds is gone with this endpoint: nothing outlives its claims.
        if (memory != null && !memory.storesOwners()
                && !(memory instanceof org.atmosphere.ai.InMemoryConversationMemory)) {
            logger.info("The conversation memory of {} ({}) does not store whose a conversation is: one it keeps "
                    + "across a restart or shares with another node or endpoint goes on with whoever names its "
                    + "tracking id there (see AiConversationMemory.storesOwners)",
                    pathTemplate, memory.getClass().getName());
        }
        initializeDispatchPath();
    }

    /** The classes a prompt's dispatch uses before its run is announced. */
    private static final String[] DISPATCH_PATH_CLASSES = {
            "org.atmosphere.ai.resume.RunEventReplayBuffer",
            "org.atmosphere.ai.resume.RunEventCapturingSession",
            "org.atmosphere.ai.DelegatingStreamingSession",
            "org.atmosphere.ai.StreamingSessions",
            "org.atmosphere.ai.DefaultStreamingSession",
            "org.atmosphere.ai.TracingCapturingSession",
            "org.atmosphere.ai.AiStreamingSession",
            "org.atmosphere.ai.RunScopedResource",
            "org.atmosphere.ai.RunCancelledException",
            "org.atmosphere.ai.ExecutionHandle$Settable",
            "org.atmosphere.ai.resume.AgentResumeHandle",
            "org.atmosphere.ai.resume.RunRegistry",
            "org.atmosphere.ai.resume.RunRegistries",
            "org.atmosphere.ai.resume.RunReattachSupport",
            "org.atmosphere.ai.resume.ClientRunIds",
            "org.atmosphere.ai.tape.TapeSupport",
            "org.atmosphere.ai.DocumentReranker",
            "org.atmosphere.cpr.RawMessage",
    };

    /** Whether this class loader's dispatch path was initialized. */
    private static final java.util.concurrent.atomic.AtomicBoolean DISPATCH_PATH_INITIALIZED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Initialize, at deploy, the classes a prompt's dispatch uses before its
     * run is announced, and the run registry: the first prompt is otherwise
     * the one that loads them, on the thread that handed it over — a
     * WebTransport event loop, which flushes the run-id frame only once the
     * dispatch returns — so a page reloaded in that window found no run id
     * to reattach by. Once per class loader; a class that cannot be loaded
     * is left to the first prompt, as before.
     */
    private static void initializeDispatchPath() {
        if (!DISPATCH_PATH_INITIALIZED.compareAndSet(false, true)) {
            return;
        }
        var loader = AiEndpointHandler.class.getClassLoader();
        for (var name : DISPATCH_PATH_CLASSES) {
            try {
                Class.forName(name, true, loader);
            } catch (ClassNotFoundException | LinkageError e) {
                logger.debug("Not initializing {} ahead of the first prompt: {}", name, e.toString());
            }
        }
        // The run-id frame is the first frame a prompt's dispatch serializes:
        // the serializer classes it needs load here, not on that dispatch.
        try {
            var frame = new java.util.LinkedHashMap<String, Object>();
            frame.put("type", "metadata");
            frame.put("key", org.atmosphere.ai.resume.RunReattachSupport.RUN_ID_HEADER);
            frame.put("value", "");
            frame.put("sessionId", "");
            frame.put("seq", 0L);
            new tools.jackson.databind.ObjectMapper().writeValueAsString(frame);
        } catch (RuntimeException e) {
            logger.debug("Not serializing a frame ahead of the first prompt: {}", e.toString());
        }
    }

    /**
     * Endpoint-scoped prompt caching policy from {@code @AiEndpoint.promptCache()}.
     * Every session created by this handler applies the policy via
     * {@link AiStreamingSession#setCachePolicy}.
     */
    private volatile org.atmosphere.ai.llm.CacheHint.CachePolicy cachePolicy;

    /** Endpoint-scoped retry policy from {@code @AiEndpoint.retry()}. */
    private volatile org.atmosphere.ai.RetryPolicy endpointRetryPolicy;

    /** Endpoint-scoped structured-output reprompt budget from {@code @AiEndpoint.structuredOutputRetries()}. */
    private volatile int structuredOutputRetries;

    /** Endpoint-scoped per-turn tool cap from {@code @AiEndpoint.maxToolsPerRequest()}. */
    private volatile int maxToolsPerRequest;

    /** The agent this endpoint serves, named on its turns' lineage entries. */
    private volatile String lineageAgentId;

    /**
     * Endpoint-scoped RAG over-fetch + rerank policy resolved by the processor
     * from {@code org.atmosphere.ai.rag.*}; {@code null} keeps the legacy
     * fetch-k retrieval (see {@link org.atmosphere.ai.RagRetrieval}).
     */
    private volatile org.atmosphere.ai.RagRetrieval ragRetrieval;

    /**
     * Endpoint-scoped reply fan-out from {@code @AiEndpoint.broadcastReply()}.
     * When {@code true}, the single reply streams to every subscriber on the
     * per-path broadcaster (the room) instead of only the originating resource.
     * The prompt dispatch is unchanged — it still targets the originating
     * resource only, so the {@code @Prompt} method runs exactly once.
     */
    private volatile boolean broadcastReply;

    /**
     * Endpoint-scoped intent routing from {@code @AiEndpoint.intentRouting()};
     * applied to every session this handler creates. Null installs none.
     */
    private volatile org.atmosphere.ai.intent.IntentRouting intentRouting;

    /**
     * Endpoint-scoped response cache resolved once by the processor from
     * {@code atmosphere.ai.cache.*}. Applied to every session this handler
     * creates so the websocket path gets the same cache the pipeline path has
     * had (Correctness Invariant #7). Null keeps the gate closed.
     */
    private volatile org.atmosphere.ai.cache.ResponseCache responseCache;
    private volatile java.time.Duration responseCacheTtl;

    public void setCachePolicy(org.atmosphere.ai.llm.CacheHint.CachePolicy policy) {
        this.cachePolicy = policy;
    }

    /**
     * Install the endpoint-level response cache. Resolved once per application by
     * {@link org.atmosphere.ai.cache.ResponseCacheConfig}; a null cache disables
     * the gate.
     */
    public void setResponseCache(org.atmosphere.ai.cache.ResponseCache cache,
                                 java.time.Duration ttl) {
        this.responseCache = cache;
        this.responseCacheTtl = ttl;
    }

    /** The endpoint-level response cache, or {@code null} when none is installed. */
    org.atmosphere.ai.cache.ResponseCache responseCache() {
        return responseCache;
    }

    public void setRetryPolicy(org.atmosphere.ai.RetryPolicy policy) {
        this.endpointRetryPolicy = policy;
    }

    public void setStructuredOutputRetries(int retries) {
        this.structuredOutputRetries = Math.max(0, retries);
    }

    public void setMaxToolsPerRequest(int maxToolsPerRequest) {
        this.maxToolsPerRequest = Math.max(0, maxToolsPerRequest);
    }

    /**
     * Name the {@code @Agent} / {@code @Coordinator} this endpoint serves on
     * the lineage entries of its turns (see
     * {@link AiStreamingSession#setLineageAgentId(String)}).
     */
    public void setLineageAgentId(String agentId) {
        this.lineageAgentId = agentId;
    }

    public void setRagRetrieval(org.atmosphere.ai.RagRetrieval ragRetrieval) {
        this.ragRetrieval = ragRetrieval;
    }

    public void setBroadcastReply(boolean broadcastReply) {
        this.broadcastReply = broadcastReply;
    }

    public void setIntentRouting(org.atmosphere.ai.intent.IntentRouting intentRouting) {
        this.intentRouting = intentRouting;
    }

    /** The endpoint-level intent routing, or {@code null} when none is installed. */
    org.atmosphere.ai.intent.IntentRouting intentRouting() {
        return intentRouting;
    }

    @Override
    public void onRequest(AtmosphereResource resource) throws IOException {
        var method = resource.getRequest().getMethod();
        // The node that parks an approval must listen for answers relayed from
        // other nodes, and it served the prompt that parked it: install the
        // application's relay here (a no-op unless the application turns it on,
        // and once per application).
        org.atmosphere.ai.approval.ClusterApprovalRelay.forApplication(resource.getAtmosphereConfig());
        // The same for the answers to its HumanDesk questions.
        org.atmosphere.ai.human.ClusterHumanInputRelay.forApplication(resource.getAtmosphereConfig());

        // WebSocket frames arrive as POST requests via SimpleHttpProtocol; the framework
        // creates a temporary resource for each frame with the handler's default
        // broadcaster — not the per-path broadcaster assigned during connection. We
        // must dispatch the prompt onto the *originating* suspended resource only,
        // never the whole per-path broadcaster — fanning out the prompt to every
        // subscriber on the path causes one tab's prompt to be answered by every
        // tab's @Prompt handler, including N redundant LLM calls and a leaked
        // response stream into tabs that never asked anything.
        //
        // The originating resource UUID is published two ways:
        //   • WebSocket: DefaultWebSocketProcessor stashes it on the suspended request
        //     under SUSPENDED_ATMOSPHERE_RESOURCE_UUID; the temp request inherits via
        //     attribute delegation to the wrapped original request.
        //   • SSE / streaming / long-polling: the client carries it on every POST as the
        //     X-Atmosphere-tracking-id header.
        //
        // A prompt is never fanned out to the per-path broadcaster: every
        // subscriber's @Prompt would answer it. When the client's connection is
        // not registered — a long-polling client posting between two polls — or
        // is no longer usable — a poll that just returned, still registered but
        // resumed, its request possibly recycled by the container — the prompt
        // waits briefly for that client's next connection, and is otherwise
        // refused with a retryable 503. No identifier at all is a 400.
        // A WebSocket frame whose connection is gone is answered at once with an
        // error frame over its socket (see refuseWebSocketFrame).
        if ("POST".equalsIgnoreCase(method)) {
            String msg;
            try {
                msg = readPrompt(resource);
            } catch (PayloadTooLargeException | CharacterCodingException | UnsupportedEncodingException e) {
                refuseUnreadablePrompt(resource, e);
                return;
            }
            if (msg != null) {
                var since = System.nanoTime();
                // Dispatched to the one connection directly, never broadcast: a
                // broadcast runs the path broadcaster's filters, and a
                // ClusterBroadcastFilter would publish the prompt and its sender's
                // tracking id to every subscriber on the other nodes.
                var target = findOriginatingResource(resource);
                var clientRunId = clientRunIdOf(resource);
                if (target == null || !accepted(target, clientRunId == null
                        ? dispatchPrompt(target, msg) : dispatchPrompt(target, msg, clientRunId))) {
                    // No connection, or one whose request the container already
                    // recycled (a long-polling poll that just returned): both wait
                    // for the client's next connection, never run on a dead one.
                    if (resource.getRequest().getAttribute(FrameworkConfig.WEBSOCKET_MESSAGE) != null) {
                        var frameTarget = awaitWebSocketSetUp(resource, since);
                        if (frameTarget == null || !accepted(frameTarget, dispatchPrompt(frameTarget, msg))) {
                            refuseWebSocketFrame(resource);
                        }
                        return;
                    }
                    // An SSE / streaming / long-polling POST names its connection with the header
                    // only: the framework fills SUSPENDED_ATMOSPHERE_RESOURCE_UUID with a
                    // freshly generated id when the header is missing or "0", so that
                    // attribute alone identifies nobody here.
                    var trackingId = headerTrackingId(resource.getRequest());
                    if (trackingId == null) {
                        logger.warn("Prompt on {} carries neither {} nor a {} header; answering 400",
                                pathTemplate, ApplicationConfig.SUSPENDED_ATMOSPHERE_RESOURCE_UUID,
                                HeaderConfig.X_ATMOSPHERE_TRACKING_ID);
                        resource.getResponse().setStatus(400);
                        return;
                    }
                    if (!isWellFormedTrackingId(trackingId)) {
                        // Never a connection's uuid: the framework replaces such an id
                        // with a generated one. Not logged: it is untrusted input.
                        logger.warn("Prompt on {} names a malformed {}; answering 400",
                                pathTemplate, HeaderConfig.X_ATMOSPHERE_TRACKING_ID);
                        resource.getResponse().setStatus(400);
                        return;
                    }
                    var outcome = repollGate.await(trackingId, since,
                            () -> resolveTrackingId(resource, trackingId),
                            resource.getAtmosphereConfig());
                    var next = outcome.target();
                    if (next == null || !accepted(next, dispatchPrompt(next, msg))) {
                        logger.warn("No connection of {} on {} could take its prompt ({}); answering 503",
                                trackingId, pathTemplate,
                                next == null ? outcome.refusal() : "request no longer usable");
                        var response = resource.getResponse();
                        response.setHeader("Retry-After", "1");
                        response.setStatus(503);
                    }
                }
            }
            return;
        }

        // A long-polling reply that ended while the client was between polls, or
        // that resumed its last poll to be fetched: this poll is answered with it,
        // as a plain response, and is not suspended.
        if (resource.transport() == AtmosphereResource.TRANSPORT.LONG_POLLING
                && resource instanceof AtmosphereResourceImpl
                && LongPollingReplies.deliver(resource,
                        parkedOwner -> sameIdentity(parkedOwner, resource.getRequest()), this::writeParkedReply)) {
            return;
        }

        // Initial connection: suspend the resource. A streaming GET is set up here
        // like an SSE one: left to AtmosphereResourceLifecycleInterceptor, it would
        // be suspended without the handler and owner a prompt POST resolves it by.
        if (resource.transport() == AtmosphereResource.TRANSPORT.WEBSOCKET
                || resource.transport() == AtmosphereResource.TRANSPORT.SSE
                || resource.transport() == AtmosphereResource.TRANSPORT.STREAMING
                || resource.transport() == AtmosphereResource.TRANSPORT.LONG_POLLING) {
            // First: suspending the connection closes the one open under its id.
            var admission = admitConnection(resource);
            if (admission != Admission.HOLDING && admission != Admission.UNCLAIMED) {
                refuseConnection(resource, admission);
                return;
            }
            var admittedUnder = resource.uuid();
            try {
                openConnection(resource);
            } finally {
                if (admission == Admission.HOLDING) {
                    admissionSettled(admittedUnder);
                }
                holdSettled(admittedUnder);
            }
        }
    }

    /**
     * Set up and suspend {@code resource}, a connection admitted under its
     * tracking id.
     */
    private void openConnection(AtmosphereResource resource) {
        resource.getRequest().setAttribute(ENDPOINT_HANDLER_ATTRIBUTE, this);
        // Until @Ready ran: suspending writes the protocol handshake, and a
        // prompt naming the id it assigns waits for the set-up to end.
        resource.getRequest().setAttribute(CONNECTION_SETTING_UP_ATTRIBUTE, Boolean.TRUE);
        repollGate.idAssigned(resource.uuid());
        var owner = requestIdentity(resource.getRequest());
        if (owner != null) {
            resource.getRequest().setAttribute(CONNECTION_OWNER_ATTRIBUTE, owner);
            // A close message naming the id ends the connection only when it
            // carries the identity recorded here, not one read later.
            resource.getRequest().setAttribute(
                    org.atmosphere.interceptor.OnDisconnectInterceptor.CLOSE_GUARD_ATTRIBUTE,
                    (org.atmosphere.interceptor.OnDisconnectInterceptor.CloseGuard)
                            closing -> sameIdentity(owner, closing));
        }
        assignPerPathBroadcaster(resource);
        forgetCacheOfAnotherIdentity(resource, owner);
        registerBroadcastFilters(resource.getBroadcaster());
        registerCacheInspector(resource.getBroadcaster());
        if (broadcastReply) {
            // Before the suspend: the poll subscribing makes a long-polling client a room member.
            LongPollingRoomReplies.install(resource.getBroadcaster());
            if (resource.transport() != AtmosphereResource.TRANSPORT.LONG_POLLING) {
                resource.getRequest().setAttribute(ROOM_BROADCASTER_ATTRIBUTE, resource.getBroadcaster());
                // Before the suspend: the room's cache writes what it kept as
                // the connection joins, merged with the catch-up of a
                // reconnect that says what its client last received.
                org.atmosphere.ai.resume.RoomCatchUp.prepare(resource,
                        runRegistry(resource), resource.getBroadcaster().getID());
            }
        }
        // Before the suspend, not once the connection is set up: suspending
        // it closes a connection of its id still subscribed to the
        // broadcaster (a poll the client gave up on), and that departure,
        // like a later one or the end of a run it left going, may land
        // while the suspend, onReady or a run replayed to it runs.
        trackLiveConnection(resource);
        try {
            resource.suspend(suspendTimeout);
        } finally {
            // Not suspended, or already resumed: no end of it is left to untrack it.
            if (!resource.isSuspended()) {
                untrackLiveConnection(resource.uuid(), resource);
            }
        }
        if (resource.isSuspended()) {
            // A connection back under the id of a lost one owns the state the
            // lost one's runs kept: its own departure releases it.
            deferredReleases.computeIfPresent(resource.uuid(),
                    (uuid, deferred) -> new DeferredRelease(deferred.runs(), true));
        }
        if (resource.isSuspended() && resource.transport() != AtmosphereResource.TRANSPORT.LONG_POLLING) {
            // Suspended, the connection is a member of its room: the events of
            // the run it reattaches to captured from now on reach it through
            // the room, so its replay below writes those before this mark only.
            // After the claim above, so a run ending meanwhile leaves its state.
            org.atmosphere.ai.resume.RunReattachSupport.markRoomJoin(resource,
                    runRegistry(resource));
        }
        if (!systemPrompt.isEmpty()) {
            resource.getRequest().setAttribute(SYSTEM_PROMPT_ATTRIBUTE, systemPrompt);
        }
        extractPathParams(resource);
        lifecycle.injectPathParams(target, resource, pathTemplate,
                resource.getAtmosphereConfig());
        connectionReady(resource, owner);
        // Consume the X-Atmosphere-Run-Id header that
        // DurableSessionInterceptor stashes on reconnection: if the run
        // is still live in the RunRegistry, replay the buffered events
        // to THIS resource so the client catches up on what it missed
        // mid-stream. Silent no-op when the attr is absent (fresh
        // connection) or the run is unknown (expired or never existed).
        // The poll of a long-polling client whose reply is still running, or
        // waits for its next poll, is not a reconnection: that reply reaches it
        // in full, and replaying the run here would hand it the frames twice.
        if (resource.transport() == AtmosphereResource.TRANSPORT.WEBSOCKET) {
            // Off the thread that opened the connection: see webSocketReattach.
            webSocketReattach.execute(() -> {
                try {
                    catchUpOnRoom(resource);
                    reattachPendingRun(resource);
                } catch (RuntimeException e) {
                    logger.warn("Reattach of WebSocket {} to its run failed", resource.uuid(), e);
                }
            });
        } else if (resource.transport() != AtmosphereResource.TRANSPORT.LONG_POLLING
                || !LongPollingReplies.inFlight(resource.uuid())
                && !LongPollingReplies.hasParked(resource.uuid(), parkedOwner -> true)) {
            catchUpOnRoom(resource);
            reattachPendingRun(resource);
        }
        // Last: the connection now carries its path params and system prompt,
        // so a prompt that waited for it may be dispatched to it.
        if (resource.isSuspended()) {
            resource.getRequest().removeAttribute(CONNECTION_SETTING_UP_ATTRIBUTE);
            repollGate.connectionReady(resource.uuid());
        }
        // A reply parked after this poll looked for one and before it was
        // suspended found no poll to resume: resume this one, empty, so the
        // client comes back for the reply now rather than at the poll's timeout.
        if (resource.transport() == AtmosphereResource.TRANSPORT.LONG_POLLING
                && resource.isSuspended() && LongPollingReplies.hasParked(resource.uuid(),
                        parkedOwner -> sameIdentity(parkedOwner, resource.getRequest()))) {
            resource.resume();
        }
    }

    /** Bound on {@link #cacheHolders}. */
    static final int MAX_CACHE_HOLDERS = 100_000;

    /**
     * What a broadcaster's cache keeps under a tracking id: one entry per
     * broadcaster and id, a client being in several rooms of a templated path.
     */
    private record CacheSlot(String broadcasterId, String uuid) {
    }

    /** Whose connection was last opened in a {@link CacheSlot}: {@code identity} is {@code null} for nobody's. */
    private record CacheHolder(Object identity) {
    }

    /**
     * Whose the frames a broadcaster's cache keeps under a tracking id are.
     * The id is free as soon as its owner left, while the cache keeps the
     * room's frames under it for its own idle time, so this outlives the
     * owner's claim. Kept until {@link #MAX_CACHE_HOLDERS} more recent ones
     * push it out, however long the cache retains; an entry pushed out makes
     * the next connection start with nothing cached.
     */
    private final Map<CacheSlot, CacheHolder> cacheHolders = new java.util.LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<CacheSlot, CacheHolder> eldest) {
            return size() > MAX_CACHE_HOLDERS;
        }
    };

    /**
     * Before {@code resource} joins its broadcaster, which writes it what the
     * cache kept for its tracking id: drop that unless the last connection
     * opened there under the id was of the same identity. Nobody's connections
     * count as one another's, the id being their only credential.
     */
    private void forgetCacheOfAnotherIdentity(AtmosphereResource resource, Object identity) {
        var broadcaster = resource.getBroadcaster();
        var cache = broadcaster.getBroadcasterConfig().getBroadcasterCache();
        if (cache == null || cache.getClass().equals(org.atmosphere.cpr.BroadcasterCache.DEFAULT.getClass())) {
            return;
        }
        CacheHolder previous;
        synchronized (cacheHolders) {
            previous = cacheHolders.put(new CacheSlot(broadcaster.getID(), resource.uuid()),
                    new CacheHolder(identity));
        }
        if (previous == null || identity == UNRESOLVED_IDENTITY
                || !java.util.Objects.equals(previous.identity(), identity)) {
            cache.forget(broadcaster.getID(), resource.uuid());
        }
    }

    /**
     * Runs {@code @Ready} and logs the connection, once per connection. A
     * long-polling client's polls are one connection: {@code @Ready} runs on the
     * poll that opens it, and a later poll continuing it gets the request
     * attributes {@code @Ready} set instead (see {@link LongPollingClients}).
     */
    private void connectionReady(AtmosphereResource resource, Object owner) {
        Runnable ready = () -> {
            lifecycle.onReady(target, resource);
            logger.info("Client {} connected to AI endpoint (broadcaster: {})",
                    resource.uuid(), resource.getBroadcaster().getID());
        };
        if (resource.transport() == AtmosphereResource.TRANSPORT.LONG_POLLING
                && resource.isSuspended() && owner != UNRESOLVED_IDENTITY) {
            longPollingClients.ready(resource, owner, ready);
        } else {
            ready.run();
        }
    }

    /**
     * Whether {@code resource}, a connection about to be suspended, may have
     * the tracking id its client named: the id is held by nobody, or by the
     * connection's own identity ({@link #sameIdentity}). An id nobody holds
     * becomes the identity's. An id another identity holds is refused: the
     * connection would close that identity's connection and carry on its
     * conversation. So is an id in use at another AI endpoint of the
     * application, whoever asks ({@link ApplicationEndpoints}): what an
     * endpoint keeps under an id is keyed by the id alone, and this
     * connection's departure would release it.
     *
     * <p>A connection nobody authenticated has no identity to hold an id by:
     * it is admitted under an id nobody holds, which stays free, and refused
     * one an identity holds.</p>
     *
     * <p>An admission that is {@link Admission#HOLDING} keeps the id from
     * being released until {@link #admissionSettled}: the connection is
     * tracked as live only once it is set up, and the departure of the one it
     * replaces may be handled in between.</p>
     *
     * <p>An id nobody holds here may still name a conversation stored by this
     * endpoint before a restart, by another node or by another endpoint. When
     * the memory stores owners ({@link AiConversationMemory#storesOwners()})
     * that conversation's owner holds the id as well: a connection of another
     * identity, or of none, is refused it. One stored without an owner is
     * nobody's: an identity that newly takes the id starts without it.</p>
     */
    Admission admitConnection(AtmosphereResource resource) {
        // One id is one endpoint's at a time, whoever asks: what an endpoint
        // keeps under it is keyed by the id alone.
        var application = joinApplication(resource.getAtmosphereConfig());
        if (application != null) {
            var hold = application.hold(resource.uuid(), this);
            if (hold != ApplicationEndpoints.Hold.MINE) {
                // Nothing was taken, so nothing is settled: that would end the admission
                // of another connection under the id, taken here meanwhile.
                return hold == ApplicationEndpoints.Hold.FULL ? Admission.FULL : Admission.REFUSED;
            }
        }
        var admission = Admission.REFUSED;
        try {
            admission = decideAdmission(resource);
            return admission;
        } finally {
            if (admission != Admission.HOLDING && admission != Admission.UNCLAIMED) {
                // Not admitted: the id was taken for nothing unless something is kept under it.
                holdSettled(resource.uuid());
            }
        }
    }

    /**
     * The connection admitted under {@code uuid} is tracked as live, or was
     * given up or refused: its admission no longer keeps the id this
     * endpoint's, which is free when nothing else is kept under it.
     */
    private void holdSettled(String uuid) {
        var joined = joinedEndpoints;
        if (joined != null && uuid != null) {
            joined.settled(uuid, this);
            joined.release(uuid, this);
        }
    }

    private Admission decideAdmission(AtmosphereResource resource) {
        var request = resource.getRequest();
        var uuid = resource.uuid();
        var identity = requestIdentity(request);
        if (trackingIdOwners.size() >= maxTrackingIdOwners && !trackingIdOwners.containsKey(uuid)) {
            // Before the id's entry is locked: pruning removes other entries.
            pruneTrackingIdOwners(resource);
        }
        var now = System.nanoTime();
        var claimed = trackingIdOwners.get(uuid);
        if (claimed != null && idle(uuid, claimed, now) && !sameIdentity(claimed.owner(), request)
                && !registeredUnder(resource, uuid)) {
            // Its owner is long gone: what it left is released before the id changes hands.
            expireTrackingId(uuid);
        }
        // Before the id's entry is locked: a store may be slow.
        var stored = trackingIdOwners.containsKey(uuid) ? null : storedConversation(uuid, identity);
        var admitted = decideAdmission(resource, uuid, identity, stored, now);
        if (admitted == null) {
            // Its claim was released meanwhile, and what is stored was not asked for.
            admitted = decideAdmission(resource, uuid, identity, storedConversation(uuid, identity), now);
        }
        return admitted;
    }

    /** What the memory stores under a tracking id: {@code owner} is {@code null} for nobody's. */
    private record Stored(boolean readable, boolean present, String owner) {
        private static final Stored NOTHING = new Stored(true, false, null);
        private static final Stored UNREADABLE = new Stored(false, false, null);
    }

    /**
     * What the memory stores under {@code uuid}, an id nobody holds here.
     * Not asked again for each poll of a long-polling client nobody
     * authenticated: its first poll was.
     */
    private Stored storedConversation(String uuid, Object identity) {
        if (memory == null || !memory.storesOwners() || (identity == null && longPollingClients.tracks(uuid))) {
            return Stored.NOTHING;
        }
        try {
            return memory.stored(uuid).map(found -> new Stored(true, true, found.owner())).orElse(Stored.NOTHING);
        } catch (RuntimeException e) {
            logger.debug("Could not read whose the conversation stored under a tracking id is", e);
            return Stored.UNREADABLE;
        }
    }

    /**
     * The identity as it is stored with a conversation: its SHA-256 in
     * lowercase hex, {@code null} for none, or for one that could not be read.
     */
    static String ownerDigest(Object identity) {
        if (!(identity instanceof String name)) {
            return null;
        }
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(name.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            // Every Java platform provides SHA-256.
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * The memory as {@code turn} uses it: its connection's identity's, or
     * nobody's. A parked run driven again without its connection uses it as
     * the identity its first drive's connection was, and neither reads nor
     * adds to it while another holds the tracking id ({@link #anotherHolds}),
     * whether the memory stores owners or not.
     */
    private AiConversationMemory memoryOf(TurnStart turn) {
        if (memory == null) {
            return null;
        }
        if (turn.detached()) {
            var owner = turn.memoryOwner();
            return new OwnedConversationMemory(memory, owner, id -> {
                if (!anotherHolds(id, owner)) {
                    return false;
                }
                logger.warn("Conversation {} is another's now: a parked run neither reads nor adds to it", id);
                return true;
            });
        }
        if (!memory.storesOwners()) {
            return memory;
        }
        var owner = connectionOwner(turn.run());
        return owner == null ? memory : new OwnedConversationMemory(memory, owner.digest());
    }

    /**
     * Whether the tracking id {@code uuid} is another's than {@code owner}'s
     * on this node, at whichever AI endpoint of the application it is in use.
     */
    private boolean anotherHolds(String uuid, String owner) {
        return ApplicationEndpoints.of(durableConfig).flatMap(all -> all.endpointOf(uuid)).orElse(this)
                .heldHereByAnother(uuid, owner);
    }

    /**
     * Whether the tracking id {@code uuid} is another's than {@code owner}'s
     * at this endpoint: another identity claimed it, or it is in use
     * ({@link #usesTrackingId}) and nobody claimed it, as the connection of an
     * identity does before anything is kept for it. It is then the one of a
     * connection nobody authenticated.
     */
    private boolean heldHereByAnother(String uuid, String owner) {
        // Before the claim is read: the identity of what is in use claimed the id first.
        var used = usesTrackingId(uuid);
        var claim = trackingIdOwners.get(uuid);
        return claim != null ? !java.util.Objects.equals(ownerDigest(claim.owner()), owner)
                : used && owner != null;
    }

    /** Whose a connection is: {@code digest} is {@code null} for nobody's. */
    private record ConnectionOwner(String digest) {
    }

    /** Whose the connection of {@code run} is; {@code null} when no connection of this endpoint is behind it. */
    private static ConnectionOwner connectionOwner(AtmosphereResource run) {
        var request = run.getRequest();
        return request == null || request.getAttribute(ENDPOINT_HANDLER_ATTRIBUTE) == null
                ? null : new ConnectionOwner(ownerDigest(request.getAttribute(CONNECTION_OWNER_ATTRIBUTE)));
    }

    /**
     * Whose the conversation of a parked run is ({@code null} for nobody's), as
     * its first drive recorded it. A run parked by a version that did not is
     * taken for its principal's, and starts without what that version, which
     * stored no owners, stored in its conversation, as an identity that takes
     * a tracking id does: that is anyone's who names the id. It is dropped,
     * unless a connection is here under the id, a long-polling client between
     * two polls included, which may go on with it.
     */
    private String memoryOwnerOf(org.atmosphere.ai.resume.EffectRecord.PromptSeed seed, String memoryKey) {
        if (memory == null || memoryKey == null) {
            return null;
        }
        if (seed.memoryOwner() != null) {
            return seed.memoryOwner().isEmpty() ? null : seed.memoryOwner();
        }
        try {
            var config = durableConfig;
            if (memory.storesOwners() && config != null && !usesTrackingId(memoryKey)
                    && config.resourcesFactory().findResource(memoryKey).isEmpty()) {
                new OwnedConversationMemory(memory, null).clear(memoryKey);
            }
        } catch (RuntimeException e) {
            logger.debug("Could not drop what is stored without an owner for a parked run", e);
        }
        // A run of nobody, or of an unresolved principal, does not park.
        return ownerDigest(seed.userId());
    }

    /**
     * The memory as the identity holding {@code uuid} here uses it, and as
     * nobody does when no identity holds the id: what is stored under it may
     * be the conversation of an identity that took it on another node.
     */
    private AiConversationMemory memoryOfHolder(String uuid) {
        if (memory == null || !memory.storesOwners()) {
            return memory;
        }
        var claim = trackingIdOwners.get(uuid);
        return new OwnedConversationMemory(memory, claim != null ? ownerDigest(claim.owner()) : null);
    }

    /**
     * The memory as {@code resource}, which departs, uses it: a connection as
     * whose it was when it opened, whoever holds its id now.
     */
    private AiConversationMemory memoryOfDeparted(AtmosphereResource resource) {
        if (memory == null || !memory.storesOwners()) {
            return memory;
        }
        try {
            var owner = connectionOwner(resource);
            if (owner != null) {
                return new OwnedConversationMemory(memory, owner.digest());
            }
            if (isCloseMessage(resource.getRequest()) && !trackingIdOwners.containsKey(resource.uuid())) {
                // It names its own identity's conversation or nobody's: closeMessageOfAnotherIdentity.
                return memory;
            }
        } catch (RuntimeException e) {
            // A recycled request: whose the connection was is what its id says.
            logger.trace("Could not read a departing request", e);
        }
        return memoryOfHolder(resource.uuid());
    }

    /** Whether {@code request} is the message a client sends to close its connection, not a connection. */
    private static boolean isCloseMessage(AtmosphereRequest request) {
        return request != null && org.atmosphere.cpr.HeaderConfig.DISCONNECT_TRANSPORT_MESSAGE.equalsIgnoreCase(
                request.getHeader(org.atmosphere.cpr.HeaderConfig.X_ATMOSPHERE_TRANSPORT));
    }

    /**
     * Admit {@code resource} under {@code uuid} or not, in one step with the
     * check of whose it is.
     *
     * @param stored what the memory stores under the id, or {@code null} when
     *               it was not asked, the id being held here
     * @return the decision, or {@code null} when it needs {@code stored}
     */
    private Admission decideAdmission(AtmosphereResource resource, String uuid, Object identity, Stored stored,
                                      long now) {
        var request = resource.getRequest();
        var admission = new java.util.concurrent.atomic.AtomicReference<>(Admission.UNCLAIMED);
        var discard = new java.util.concurrent.atomic.AtomicBoolean();
        trackingIdOwners.compute(uuid, (id, held) -> {
            if (held != null && held.expiring()) {
                // Its owner's too: the release under way would take what the connection opens.
                admission.set(Admission.EXPIRING);
                return held;
            }
            if (held != null) {
                if (!sameIdentity(held.owner(), request)) {
                    admission.set(Admission.REFUSED);
                    return held;
                }
                admission.set(Admission.HOLDING);
                return new TrackingIdClaim(held.owner(), held.admitting() + 1, now);
            }
            if (stored == null) {
                admission.set(null);
                return null;
            }
            if (!stored.readable()) {
                admission.set(Admission.UNREADABLE);
                return null;
            }
            if (stored.owner() != null && !stored.owner().equals(ownerDigest(identity))) {
                admission.set(Admission.REFUSED);
                return null;
            }
            if (heldOnAnotherEndpoint(resource, request)) {
                admission.set(Admission.REFUSED);
                return null;
            }
            if (identity == null || identity == UNRESOLVED_IDENTITY) {
                // Nobody, or an identity that matches none, its own next poll included.
                return null;
            }
            if (trackingIdOwners.size() >= maxTrackingIdOwners) {
                admission.set(Admission.FULL);
                return null;
            }
            admission.set(Admission.HOLDING);
            // Nobody's conversation is not the identity's: no connection is admitted until it is gone.
            discard.set(stored.present() && stored.owner() == null);
            return new TrackingIdClaim(identity, 1, now, discard.get(), false);
        });
        if (discard.get() && !discardStored(uuid)) {
            return Admission.UNREADABLE;
        }
        return admission.get();
    }

    /**
     * Drop the conversation stored under {@code uuid} without an owner, for
     * the identity that just took the id, and let connections in; when it
     * cannot be dropped the id is free again.
     */
    private boolean discardStored(String uuid) {
        var gone = false;
        try {
            new OwnedConversationMemory(memory, null).clear(uuid);
            // Asked again: a store may only log a removal that failed.
            gone = memory.stored(uuid).isEmpty();
            if (gone) {
                logger.info("A conversation stored without an owner was dropped: an authenticated connection to {} "
                        + "took its tracking id", pathTemplate);
            }
        } catch (RuntimeException e) {
            logger.debug("Could not drop the conversation stored under a tracking id", e);
        } finally {
            var dropped = gone;
            trackingIdOwners.computeIfPresent(uuid, (id, held) -> dropped
                    ? new TrackingIdClaim(held.owner(), held.admitting(), held.seenNanos()) : null);
        }
        return gone;
    }

    /**
     * The connection {@link #admitConnection} admitted as
     * {@link Admission#HOLDING} under {@code uuid} is tracked as live, or was
     * given up: its admission no longer keeps the id from being released.
     */
    void admissionSettled(String uuid) {
        trackingIdOwners.computeIfPresent(uuid, (id, held) ->
                new TrackingIdClaim(held.owner(), Math.max(0, held.admitting() - 1), held.seenNanos(),
                        held.expiring(), held.told()));
    }

    /**
     * Whether the connection registered under {@code resource}'s tracking id
     * is one of another AI endpoint, held by another identity than
     * {@code request}'s.
     */
    private boolean heldOnAnotherEndpoint(AtmosphereResource resource, AtmosphereRequest request) {
        try {
            var config = resource.getAtmosphereConfig();
            if (config == null || config.resourcesFactory() == null) {
                return false;
            }
            var live = config.resourcesFactory().findResource(resource.uuid()).orElse(null);
            if (live == null || live == resource || live.isCancelled() || live.getRequest() == null) {
                return false;
            }
            var endpoint = live.getRequest().getAttribute(ENDPOINT_HANDLER_ATTRIBUTE);
            return endpoint instanceof AiEndpointHandler && endpoint != this
                    && !sameIdentity(live.getRequest().getAttribute(CONNECTION_OWNER_ATTRIBUTE), request);
        } catch (RuntimeException e) {
            // A recycled request: nothing left to tell whose connection it was.
            logger.trace("Could not read the connection registered under a tracking id", e);
            return false;
        }
    }

    /**
     * Make room at the bound: expire a few idle tracking ids
     * ({@link #expireTrackingId}) on the connecting thread and leave the rest
     * to the sweeper, so one connection does not release what a full map of
     * idle ids held. One connecting thread scans at a time, and a scan that
     * found no idle id is not repeated for a second: the map is then full of
     * ids in use.
     */
    private void pruneTrackingIdOwners(AtmosphereResource connecting) {
        var now = System.nanoTime();
        var last = trackingIdOwnersPrunedAt.get();
        if (last != 0 && now - last < java.util.concurrent.TimeUnit.SECONDS.toNanos(1)) {
            return;
        }
        if (!pruningTrackingIds.compareAndSet(false, true)) {
            // Another connecting thread is making room: one scan of the map at a time.
            return;
        }
        try {
            AtmosphereConfig config = null;
            try {
                config = connecting.getAtmosphereConfig();
            } catch (RuntimeException e) {
                logger.trace("Could not read the configuration of a connecting resource", e);
            }
            var expired = expireIdleTrackingIds(config, connecting, PRUNE_BATCH);
            if (expired == 0) {
                trackingIdOwnersPrunedAt.set(now == 0 ? 1 : now);
            } else if (expired >= PRUNE_BATCH) {
                sweepIdleTrackingIds();
            }
        } finally {
            pruningTrackingIds.set(false);
        }
    }

    /**
     * Expire up to {@code limit} idle tracking ids.
     *
     * @param config   the application, to see the connections registered under
     *                 an id; {@code null} when no connection was ever opened
     * @param excluded a connection that does not count as registered under its
     *                 id; may be {@code null}
     * @return how many ids were tried
     */
    private int expireIdleTrackingIds(AtmosphereConfig config, AtmosphereResource excluded, int limit) {
        var now = System.nanoTime();
        var expired = 0;
        for (var claim : trackingIdOwners.entrySet()) {
            if (expired >= limit) {
                break;
            }
            if (idle(claim.getKey(), claim.getValue(), now) && !registeredUnder(config, excluded, claim.getKey())) {
                expireTrackingId(claim.getKey());
                expired++;
            }
        }
        return expired;
    }

    /**
     * How long an id taken for a connection being admitted is left alone by
     * the sweep: the endpoint keeps nothing under it until the connection is
     * set up.
     */
    private static final long HOLD_SETTLE_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(1);

    /**
     * Expire every idle tracking id, off the calling thread: the release
     * calls the interceptors and may wait for a store. Run at each pass of the
     * sweeper, so an id a client left without a departure does not hold its
     * conversation until another connection happens to need room. One pass at
     * a time.
     */
    private void sweepIdleTrackingIds() {
        var joined = joinedEndpoints;
        if (destroyed || (trackingIdOwners.isEmpty() && (joined == null || joined.held() == 0))
                || !sweepingTrackingIds.compareAndSet(false, true)) {
            return;
        }
        try {
            Thread.startVirtualThread(() -> {
                // The interceptors' onDisconnect is user code: its static
                // AiConfig reads see this endpoint's application.
                var binding = org.atmosphere.ai.AiEnvironment.bind(environment());
                try {
                    expireIdleTrackingIds(durableConfig, null, Integer.MAX_VALUE);
                    if (joined != null) {
                        // The ids no release was asked for: a long-polling
                        // client that stopped polling, a kept conversation
                        // released later.
                        joined.releaseUnused(this, HOLD_SETTLE_NANOS);
                    }
                } catch (RuntimeException e) {
                    logger.warn("Could not expire the idle tracking ids of {} ({})", pathTemplate, e.toString());
                } finally {
                    binding.close();
                    sweepingTrackingIds.set(false);
                }
            });
        } catch (RuntimeException | Error e) {
            sweepingTrackingIds.set(false);
            throw e;
        }
    }

    /**
     * Whether the tracking id {@code uuid} is idle: no connection of its
     * owner live under it or being admitted, none for
     * {@link #trackingIdIdle}, no run a lost connection left going and no
     * memory kept for a parked run. Its owner stopped without a departure,
     * or left nothing.
     */
    private boolean idle(String uuid, TrackingIdClaim claim, long now) {
        return claim.admitting() == 0 && !claim.expiring()
                && now - claim.seenNanos() > trackingIdIdle().toNanos()
                && !liveConnections.containsKey(uuid) && !keptMemory.contains(uuid)
                && !deferredReleases.containsKey(uuid)
                // A run started under it goes on, watched from another connection or not.
                && !AiStreamingSession.resourceHasActiveSessions(uuid);
    }

    /**
     * End what an idle tracking id still holds, as the departure its owner
     * never signalled ({@link #cleanupDisconnected}: the conversation memory
     * is cleared, the interceptors are told), then free the id. No connection
     * is admitted under the id while that runs, its owner's included: the
     * release would take what the connection opens. The id stays its owner's
     * when the release fails, for another idle period before the release is
     * tried again, or when a run of the owner turns out to go on with the
     * conversation.
     */
    private void expireTrackingId(String uuid) {
        var now = System.nanoTime();
        var expiring = new java.util.concurrent.atomic.AtomicBoolean();
        trackingIdOwners.computeIfPresent(uuid, (id, held) -> {
            if (!idle(uuid, held, now)) {
                return held;
            }
            expiring.set(true);
            // Not released, and nobody's to connect under, until the cleanup ends.
            return new TrackingIdClaim(held.owner(), held.admitting(), held.seenNanos(), true, held.told());
        });
        if (!expiring.get()) {
            return;
        }
        var released = false;
        var runOwner = recallRunOwner(uuid);
        try {
            cleanupDisconnected(runOwner, uuid, memoryOfHolder(uuid), false, true);
            released = true;
        } catch (RuntimeException e) {
            // The next try tells the interceptors whose departure it is, when this one could not.
            rememberRunOwner(uuid, runOwner);
            // The id stays its owner's with what could not be released.
            logger.warn("Could not release what an idle connection to {} left ({})", pathTemplate, e.toString());
        } finally {
            var free = released;
            // A release that failed is tried again one idle period later, not
            // by the next connection: what it asks of the store is not
            // repeated at the rate connections arrive.
            var retryFrom = System.nanoTime();
            trackingIdOwners.computeIfPresent(uuid, (id, held) ->
                    free && held.admitting() == 0 && !liveConnections.containsKey(uuid)
                            && !keptMemory.contains(uuid) && !deferredReleases.containsKey(uuid)
                            ? null
                            : new TrackingIdClaim(held.owner(), held.admitting(),
                                    free ? held.seenNanos() : retryFrom, false, held.told()));
            releaseHoldIfUnused(uuid);
        }
    }

    /**
     * Whether a connection other than {@code connecting} is registered under
     * the tracking id {@code uuid}, here or on another endpoint: what is kept
     * by id is then in use, whatever this endpoint last saw of its owner.
     */
    private boolean registeredUnder(AtmosphereResource connecting, String uuid) {
        AtmosphereConfig config;
        try {
            config = connecting.getAtmosphereConfig();
        } catch (RuntimeException e) {
            logger.trace("Could not read the connection registered under a tracking id", e);
            return true;
        }
        return registeredUnder(config, connecting, uuid);
    }

    private boolean registeredUnder(AtmosphereConfig config, AtmosphereResource connecting, String uuid) {
        try {
            if (config == null || config.resourcesFactory() == null) {
                return false;
            }
            var live = config.resourcesFactory().findResource(uuid).orElse(null);
            return live != null && live != connecting && !live.isCancelled();
        } catch (RuntimeException e) {
            logger.trace("Could not read the connection registered under a tracking id", e);
            return true;
        }
    }

    /**
     * What the tracking id {@code uuid} held here was released: the id is
     * free for any identity, unless a connection of its owner is live under
     * it or being admitted, its owner long-polls and is between two polls, or
     * the runs of a connection its owner lost go on: the last of them releases
     * the conversation as its owner's, then the id.
     */
    private void releaseTrackingId(String uuid) {
        trackingIdOwners.computeIfPresent(uuid, (id, held) ->
                held.admitting() > 0 || held.expiring() || liveConnections.containsKey(uuid)
                        || longPollingClients.tracks(uuid) || deferredReleases.containsKey(uuid) ? held : null);
        releaseHoldIfUnused(uuid);
    }

    /** The identity {@code uuid} belongs to here, {@code null} for none; for tests. */
    Object trackingIdOwner(String uuid) {
        var held = trackingIdOwners.get(uuid);
        return held != null ? held.owner() : null;
    }

    /**
     * Refuse a connection {@link #admitConnection} did not admit: {@code 403}
     * to an HTTP transport when the id is another identity's, {@code 503}
     * when there is no room to record it, what it held is being released or
     * the owner of what is stored under it cannot be read,
     * and the connection is closed. It is
     * closed under a uuid of its own ({@link AtmosphereResourceImpl#renewUuid}),
     * so that its end removes nothing of the connection that holds the id.
     */
    private void refuseConnection(AtmosphereResource resource, Admission admission) {
        // Not logged with the id or the identities: they are another user's.
        var reason = switch (admission) {
            case FULL -> maxTrackingIdOwners + " tracking ids are held; no room for a new one";
            case EXPIRING -> "what its tracking id held is being released";
            case UNREADABLE -> "the conversation memory could not tell whose the conversation stored under its "
                    + "tracking id is";
            default -> "it names a tracking id held by another identity";
        };
        var now = System.nanoTime();
        var last = refusalWarnedAt.get();
        if ((last == 0 || now - last > java.util.concurrent.TimeUnit.SECONDS.toNanos(10))
                && refusalWarnedAt.compareAndSet(last, now == 0 ? 1 : now)) {
            logger.warn("Refusing a connection to {}: {} (further refusals are logged at DEBUG for 10s)",
                    pathTemplate, reason);
        } else {
            logger.debug("Refusing a connection to {}: {}", pathTemplate, reason);
        }
        try {
            if (resource instanceof AtmosphereResourceImpl impl) {
                impl.renewUuid();
            }
            if (resource.transport() != AtmosphereResource.TRANSPORT.WEBSOCKET
                    && resource.getResponse() != null) {
                resource.getResponse().setStatus(admission == Admission.REFUSED ? 403 : 503);
            }
        } catch (RuntimeException e) {
            logger.debug("Could not answer a refused connection to {}", pathTemplate, e);
        }
        try {
            resource.close();
        } catch (IOException | RuntimeException e) {
            logger.debug("Could not close a refused connection to {}", pathTemplate, e);
        }
    }

    /**
     * Track {@code resource}, about to be suspended, as the connection live
     * under its tracking id until it ends. A suspend timeout or a resume ends it
     * without a departure reaching {@link #onStateChange}, so its listener
     * untracks it on every end; the caller untracks one the suspend did not
     * leave suspended.
     */
    private void trackLiveConnection(AtmosphereResource resource) {
        var uuid = resource.uuid();
        liveConnections.put(uuid, resource);
        resource.addEventListener(new AtmosphereResourceEventListenerAdapter() {
            @Override
            public void onResume(AtmosphereResourceEvent event) {
                untrackLiveConnection(uuid, resource);
            }

            @Override
            public void onDisconnect(AtmosphereResourceEvent event) {
                untrackLiveConnection(uuid, resource);
            }

            @Override
            public void onClose(AtmosphereResourceEvent event) {
                untrackLiveConnection(uuid, resource);
            }
        });
    }

    /**
     * Stop tracking {@code resource} under {@code uuid}, leaving a connection
     * that replaced it there: the resource equals any other of its uuid.
     */
    private void untrackLiveConnection(String uuid, AtmosphereResource resource) {
        liveConnections.computeIfPresent(uuid, (id, live) -> live == resource ? null : live);
        // Idle from now, not from when it connected: its client may be about to reconnect.
        var now = System.nanoTime();
        trackingIdOwners.computeIfPresent(uuid, (id, held) -> held.seen(now));
    }

    /**
     * A room member that reconnected with a resume point and joined the room
     * with nothing written to it yet (no cache, or none kept for it, and no
     * frame broadcast since) is written the frames it missed now
     * ({@link org.atmosphere.ai.resume.RoomCatchUp}). A no-op without one, or
     * once written.
     */
    private void catchUpOnRoom(AtmosphereResource resource) {
        if (!resource.isSuspended()) {
            return;
        }
        var catchUp = org.atmosphere.ai.resume.RoomCatchUp.of(resource);
        if (catchUp != null) {
            catchUp.write();
        }
    }

    /**
     * Consumer path for the {@code X-Atmosphere-Run-Id} header. Closes the
     * P1 gap where the producer (run registration in {@code invokePrompt})
     * was wired but nothing read the id back on reconnection — so reattach
     * was half-shipped. Looks the run up in its application's {@code RunRegistry} and,
     * when it is still live, drains its replay buffer onto this resource
     * only (not the broadcaster — the other subscribers already saw the
     * events live).
     */
    private void reattachPendingRun(AtmosphereResource resource) {
        var registry = runRegistry(resource);
        // A long-polling poll is told neither that the server has a run nor that
        // it has none (either would end the poll): it reattaches as before, and
        // its client sends a pending prompt again after a bounded wait.
        var pending = resource.transport() == AtmosphereResource.TRANSPORT.LONG_POLLING
                ? null : org.atmosphere.ai.resume.RunReattachSupport.pendingRunId(resource);
        var known = pending != null ? registry.lookupReplayable(pending) : java.util.Optional
                .<org.atmosphere.ai.resume.AgentResumeHandle>empty();
        if (known.isPresent()) {
            // A client that minted the run's id learns the server has it before the run's first text.
            org.atmosphere.ai.resume.RunReattachSupport.acknowledgeRun(resource, known.get());
        }
        var replayed = org.atmosphere.ai.resume.RunReattachSupport.replayPendingRun(
                resource, registry);
        // A run that handed its turn off: the client follows the turn to the target's run.
        known.ifPresent(run -> org.atmosphere.ai.resume.RunReattachSupport.followHandoff(resource, registry, run));
        if (replayed == 0 && pending != null && known.isEmpty()
                && !durableSpine(resource).enabled()) {
            // A run id the server has no run by: a prompt the page sent under it
            // before a reload never arrived. The client sends it again.
            org.atmosphere.ai.resume.RunReattachSupport.announceUnknownRun(resource, pending);
        }
        if (replayed == 0) {
            // No live run drained — the client may be reconnecting to a run that
            // crashed (the process died, the registry is empty). When durable
            // runs are on, re-drive it from the journal to this client.
            maybeResumeCrashedRun(resource, registry);
        }
    }

    /**
     * A prompt arrived under the client run id of {@code run}, which the
     * registry already has: {@code resource} is reattached to it rather than
     * the prompt running again.
     *
     * @return {@code false} when the caller does not own that run
     */
    private boolean promptOfKnownRun(AtmosphereResource resource, org.atmosphere.ai.resume.AgentResumeHandle run) {
        var connection = org.atmosphere.ai.RunScopedResource.connection(resource);
        if (!org.atmosphere.ai.resume.RunReattachSupport.reattachPrompt(
                connection, runRegistry(resource), run)) {
            logger.warn("Prompt from {} named run {}, which it does not own; it runs under a new id",
                    resource.uuid(), run.runId());
            return false;
        }
        logger.info("Prompt from {} under run {}, which the server already has: reattached to it",
                resource.uuid(), run.runId());
        return true;
    }

    /**
     * Run the reattach of a WebSocket connection with {@code executor} rather
     * than on a virtual thread; a test that reads the replay right after the
     * connection opened runs it on the opening thread.
     */
    void webSocketReattachExecutor(java.util.concurrent.Executor executor) {
        this.webSocketReattach = java.util.Objects.requireNonNull(executor, "executor");
    }

    /**
     * Run {@code hook} with the woken run's id once an answer to the question
     * it parked on is accepted, before the answering connection follows it.
     */
    void beforeFollowingWokenRun(java.util.function.Consumer<String> hook) {
        this.beforeFollowingWokenRun = java.util.Objects.requireNonNull(hook, "hook");
    }

    /**
     * Crash-resume consumer: when a client reconnects with a run id that is no
     * longer live, re-drive that run from the durable journal to the reconnected
     * client. The spine refuses a resume for a principal other than the run's
     * owner (Correctness Invariant #6); a disabled spine or absent run id makes
     * this a no-op. The re-drive runs on a virtual thread so the connect path is
     * not blocked.
     */
    private void maybeResumeCrashedRun(AtmosphereResource resource,
                                       org.atmosphere.ai.resume.RunRegistry registry) {
        if (!durableSpine(resource).enabled()) {
            return;
        }
        var runId = org.atmosphere.ai.resume.RunReattachSupport.pendingRunId(resource);
        if (runId == null || registry.lookupReplayable(runId).isPresent()) {
            return;
        }
        var principal = resolveResumePrincipal(resource);
        var tools = toolRegistry != null
                ? java.util.List.copyOf(toolRegistry.allTools())
                : java.util.List.<org.atmosphere.ai.tool.ToolDefinition>of();
        var leaf = new org.atmosphere.ai.resume.RunIdStreamingSession(
                StreamingSessions.start(resource), runId);
        // Session tape: the resumed re-drive appends to the SAME tape run
        // (begin is an idempotent upsert), with a RESUMED marker step first,
        // so the run reaches a true terminal instead of dangling OPEN.
        // Zero-cost no-op when nothing is installed.
        var session = !org.atmosphere.ai.tape.TapeSupport.installed() ? leaf
                : org.atmosphere.ai.tape.TapeSupport.wrap(leaf,
                        org.atmosphere.ai.tape.TapeRunInfo.resumed(conversationId(resource),
                                resource.uuid(), pathTemplate, resumeModel(resource),
                                runtime != null ? runtime.name() : null, runId, principal));
        var resumer = durableResumer(resource);
        Thread.startVirtualThread(() -> {
            try {
                var status = resumer.resume(runId, principal, tools, null, runtime, session,
                        bodyRedriver, resource);
                logger.info("Durable resume of run {} for resource {}: {}",
                        runId, resource.uuid(), status);
            } catch (RuntimeException e) {
                logger.warn("Durable resume of run {} failed", runId, e);
            }
        });
    }

    /**
     * The model a crash-resume tape run is attributed to — the same
     * resolution the live prompt path uses (endpoint override, else the
     * framework-wide {@link AiConfig} model).
     */
    private String resumeModel(AtmosphereResource resource) {
        if (endpointModel != null) {
            return endpointModel;
        }
        var settings = environmentFor(resource).settings();
        return settings != null ? settings.model() : null;
    }

    /**
     * The AI environment of the application this endpoint belongs to: the one
     * attached to the resource's framework, else the one its runtime was
     * attached to (else {@link org.atmosphere.ai.AiEnvironment#current()}).
     */
    private org.atmosphere.ai.AiEnvironment environmentFor(AtmosphereResource resource) {
        var config = resource != null ? resource.getAtmosphereConfig() : null;
        var found = org.atmosphere.ai.AiEnvironment.find(config);
        if (found.isPresent()) {
            environment = found.get();
            return found.get();
        }
        return environment();
    }

    /**
     * Register this endpoint's live re-drive context with its application, at
     * deploy, so an admin-triggered crash-resume (which starts from only a run
     * id) can resolve the runtime and tool set for the run's endpoint path. The
     * reconnect path has this context locally and does not need it.
     */
    @Override
    public void init(AtmosphereConfig config) throws jakarta.servlet.ServletException {
        super.init(config);
        durableConfig = config;
        if (config != null && pathTemplate != null && runtime != null) {
            org.atmosphere.ai.resume.DurableRuns.of(config).registerEndpoint(pathTemplate, runtime,
                    () -> toolRegistry != null
                            ? java.util.List.copyOf(toolRegistry.allTools())
                            : java.util.List.of(),
                    bodyRedriver, durableSteps());
            // The runs an endpoint destroyed at this path left parked wake into the turns
            // their drives kept, before any wake can reach this endpoint.
            adoptLeftTurns(config);
            // Its runs parked on a human's question are driven on here, when
            // the application parks runs at all (its host installed park timers).
            org.atmosphere.ai.resume.DurableRuns.of(config).registerParkDriver(pathTemplate, parkDriver);
        }
    }

    /**
     * The steps a durable run of this endpoint can record: its {@code @Prompt}
     * input and model turns; the tool calls and approvals of any runtime, as
     * tools reach a turn from a registry that changes while the endpoint runs
     * or from an interceptor, and an approval only for a tool that requires
     * one; the LLM rounds and request seed only on the BuiltIn runtime, when
     * its calls go through the OpenAI-compatible client, which records them;
     * the memory writes of its model turns when it has a conversation memory;
     * and what a turn-scoped injectable its {@code @Prompt}
     * method receives records (a coordinator's fleet: its agent calls).
     */
    private java.util.Set<org.atmosphere.ai.resume.EffectKind> durableSteps() {
        var steps = java.util.EnumSet.of(org.atmosphere.ai.resume.EffectKind.PROMPT_INPUT,
                org.atmosphere.ai.resume.EffectKind.MODEL_TURN,
                org.atmosphere.ai.resume.EffectKind.TOOL_CALL,
                org.atmosphere.ai.resume.EffectKind.APPROVAL);
        if (memory != null) {
            steps.add(org.atmosphere.ai.resume.EffectKind.MEMORY_WRITE);
        }
        if (toolRegistry != null
                && toolRegistry.getTool(org.atmosphere.ai.human.AskHumanTool.TOOL_NAME).isPresent()) {
            // The ask_human tool records the person's answer as a step of its own.
            steps.add(org.atmosphere.ai.resume.EffectKind.HUMAN_INPUT);
        }
        if (runtime instanceof org.atmosphere.ai.llm.BuiltInAgentRuntime) {
            steps.add(org.atmosphere.ai.resume.EffectKind.LLM_ROUND);
            steps.add(org.atmosphere.ai.resume.EffectKind.RUN_INPUT);
        }
        if (promptMethod != null) {
            for (var type : promptMethod.getParameterTypes()) {
                // Resolved as PromptMethodInvoker resolves it: by exact type, else assignable.
                var injectable = injectables.get(type);
                if (injectable == null) {
                    injectable = injectables.entrySet().stream()
                            .filter(e -> type.isAssignableFrom(e.getKey()))
                            .map(Map.Entry::getValue)
                            .findFirst().orElse(null);
                }
                if (injectable instanceof org.atmosphere.ai.TurnScoped scoped) {
                    steps.addAll(scoped.durableSteps());
                }
            }
        }
        return steps;
    }

    /**
     * The durable-run state of the application {@code resource} belongs to,
     * else of the application this endpoint was deployed in; none (the process
     * default spine) for an endpoint used with no application.
     */
    private org.atmosphere.ai.resume.DurableRunSpine durableSpine(AtmosphereResource resource) {
        var config = resource != null && resource.getAtmosphereConfig() != null
                ? resource.getAtmosphereConfig() : durableConfig;
        return config != null ? org.atmosphere.ai.resume.DurableRuns.of(config).spine()
                : org.atmosphere.ai.resume.DurableRunSpineHolder.get();
    }

    /**
     * The durable-run state of the application {@code resource} belongs to,
     * else of the application this endpoint was deployed in; empty for an
     * endpoint used with no application.
     */
    private java.util.Optional<org.atmosphere.ai.resume.DurableRuns> durableRuns(AtmosphereResource resource) {
        var config = resource != null && resource.getAtmosphereConfig() != null
                ? resource.getAtmosphereConfig() : durableConfig;
        return config != null ? java.util.Optional.of(org.atmosphere.ai.resume.DurableRuns.of(config))
                : java.util.Optional.empty();
    }

    /**
     * The run registry of the application {@code resource} belongs to, else of
     * the application this endpoint was deployed in; the process default for an
     * endpoint used with no application.
     */
    private org.atmosphere.ai.resume.RunRegistry runRegistry(AtmosphereResource resource) {
        var config = resource != null && resource.getAtmosphereConfig() != null
                ? resource.getAtmosphereConfig() : durableConfig;
        return org.atmosphere.ai.resume.RunRegistries.of(config);
    }

    /** The resumer of the application {@code resource} belongs to (see {@link #durableSpine}). */
    private org.atmosphere.ai.resume.DurableRunResumer durableResumer(AtmosphereResource resource) {
        var config = resource != null && resource.getAtmosphereConfig() != null
                ? resource.getAtmosphereConfig() : durableConfig;
        return config != null ? org.atmosphere.ai.resume.DurableRuns.of(config).resumer()
                : new org.atmosphere.ai.resume.DurableRunResumer(org.atmosphere.ai.resume.DurableRunSpineHolder.get());
    }

    /** The environment last seen on a request, else the runtime's. */
    private org.atmosphere.ai.AiEnvironment environment() {
        var seen = environment;
        return seen != null && !seen.isClosed() ? seen : org.atmosphere.ai.AiEnvironment.of(runtime);
    }

    /** The reconnecting caller's principal, matched against the run owner on resume. */
    private String resolveResumePrincipal(AtmosphereResource resource) {
        if (resource.getRequest() != null) {
            var attr = resource.getRequest().getAttribute("ai.userId");
            if (attr != null && !attr.toString().isBlank()) {
                return attr.toString();
            }
            try {
                var principal = resource.getRequest().getUserPrincipal();
                if (principal != null && principal.getName() != null
                        && !principal.getName().isBlank()) {
                    return principal.getName();
                }
            } catch (RuntimeException e) {
                logger.trace("unable to resolve userPrincipal for resume", e);
            }
        }
        return "anonymous";
    }

    /**
     * Resolved owner identity per connection uuid.
     *
     * <p>Tomcat can fire the disconnect listener with a recycled request: the event
     * still carries its uuid but the {@code ai.userId} attribute is gone with the
     * request. Without this, that path called the interceptors with a null userId and
     * {@code LongTermMemoryInterceptor.onDisconnect} returned early — dropping every
     * fact from the conversation even when the application HAD configured an identity,
     * on the very path a closed browser tab takes.</p>
     *
     * <p>Bounded by connection lifetime: {@link #forgetRunOwner} is called from
     * {@code cleanupDisconnected}, which every disconnect path reaches (Invariant #3).
     * Anonymous connections are never recorded — they deliberately get no memory.</p>
     */
    private static final Map<String, String> RUN_OWNERS = new ConcurrentHashMap<>();

    /** Records the resolved owner for {@code uuid}. No-op for a blank identity. */
    static void rememberRunOwner(String uuid, String userId) {
        if (uuid == null || userId == null || userId.isBlank()) {
            return;
        }
        RUN_OWNERS.put(uuid, userId);
    }

    /**
     * Records the identity per-user features read — the {@code ai.userId}
     * attribute {@link #resolveRunOwner} defaulted from an authenticated
     * principal — for the recycled-request disconnect path. Deliberately not
     * the run owner: for an unidentified caller that is the
     * {@code "anonymous"} (or unresolved-principal) marker, which recall never
     * reads (it keys on {@code ai.userId}, null there). Recording the marker
     * made every anonymous visitor's on-close facts land in one shared,
     * write-only bucket.
     */
    static void recordConnectionOwner(AtmosphereResource resource) {
        rememberRunOwner(resource.uuid(), disconnectUserId(resource));
    }

    /** The owner recorded at connect time, or null. */
    static String recallRunOwner(String uuid) {
        return uuid == null ? null : RUN_OWNERS.get(uuid);
    }

    /** Releases the entry. Called on every disconnect path so the map stays bounded. */
    static void forgetRunOwner(String uuid) {
        if (uuid != null) {
            RUN_OWNERS.remove(uuid);
        }
    }

    /**
     * Resolve the owner identity a new run registers under, and default
     * the {@code ai.userId} request attribute the rest of the ai module
     * reads (ToolExecutionHelper.resolveMode, AiStreamingSession.stream)
     * from the servlet Principal when nothing upstream set it. Apps that
     * integrate their own auth stack set {@code ai.userId} via an
     * AtmosphereInterceptor and the fallback no-op's.
     *
     * <p>A thrown {@code getUserPrincipal} (some containers ISE when the
     * principal is not yet bound to the async/virtual-thread dispatch) is
     * NOT the same as a null principal: null means no auth is configured,
     * a throw means ownership is indeterminate. Registering an
     * indeterminate run as {@code "anonymous"} would disable the reattach
     * ownership check — any runId holder could replay the stream — so
     * those runs register with the fail-closed
     * {@link org.atmosphere.ai.resume.RunReattachSupport#UNRESOLVED}
     * owner instead, which refuses every reattach.</p>
     */
    static String resolveRunOwner(AtmosphereResource resource) {
        var principalUnresolvable = false;
        if (resource.getRequest() != null
                && resource.getRequest().getAttribute("ai.userId") == null) {
            // Atmosphere's own AuthInterceptor validates the connection's token and
            // publishes the resolved principal as FrameworkConfig.AUTH_PRINCIPAL. It
            // sets neither ai.userId nor the servlet getUserPrincipal(), so before
            // 4.0.70 an app using the framework's token auth still landed on
            // "anonymous": every authenticated caller shared one identity, and
            // per-user features keyed on ai.userId — long-term memory above all —
            // silently pooled every user into a single bucket.
            var authenticated = resource.getRequest().getAttribute(FrameworkConfig.AUTH_PRINCIPAL)
                    instanceof Principal p ? p : null;
            if (authenticated != null && authenticated.getName() != null
                    && !authenticated.getName().isBlank()) {
                resource.getRequest().setAttribute("ai.userId", authenticated.getName());
            } else {
                try {
                    var principal = resource.getRequest().getUserPrincipal();
                    if (principal != null && principal.getName() != null
                            && !principal.getName().isBlank()) {
                        resource.getRequest().setAttribute("ai.userId", principal.getName());
                    }
                } catch (RuntimeException e) {
                    principalUnresolvable = true;
                    logger.warn("Unable to resolve userPrincipal for {}; run registers with an "
                            + "unresolved owner and reattach/replay will be refused. Set the "
                            + "ai.userId request attribute via an AtmosphereInterceptor to "
                            + "restore reattach. Cause: {}", resource.uuid(), e.toString());
                }
            }
        }
        var userIdAttr = resource.getRequest() != null
                ? resource.getRequest().getAttribute("ai.userId") : null;
        if (userIdAttr != null) {
            return userIdAttr.toString();
        }
        return principalUnresolvable
                ? org.atmosphere.ai.resume.RunReattachSupport.UNRESOLVED
                : "anonymous";
    }

    @Override
    public void onStateChange(AtmosphereResourceEvent event) throws IOException {
        var resource = event.getResource();

        if (event.isClosedByClient() || event.isClosedByApplication()) {
            handleDisconnect(resource, event, "Client {} disconnected from AI endpoint");
            return;
        }

        if (event.isCancelled()) {
            handleDisconnect(resource, event, "Client {} unexpectedly disconnected from AI endpoint");
            return;
        }

        var message = event.getMessage();
        if (message == null) {
            return;
        }

        // What the broadcaster's cache kept for this connection while it was
        // away, written as it joins: a reattach to a run of the room the cache
        // wrote frames of writes none of them again.
        var catchUp = broadcastReply ? org.atmosphere.ai.resume.RoomCatchUp.of(resource) : null;
        if (message instanceof java.util.List<?> cached && broadcastReply && resource != null
                && resource.getRequest() != null
                && resource.getRequest().getAttribute(org.atmosphere.cpr.DefaultBroadcaster.CACHED) != null) {
            org.atmosphere.ai.resume.RunReattachSupport.cacheDelivered(resource, cached);
            if (catchUp != null) {
                // The frames the member missed that the cache does not hold
                // (written into a connection whose loss was not noticed yet,
                // or evicted), in order with those it does.
                event.setMessage(catchUp.mergeCached(cached));
                writeThrough(event, resource);
                return;
            }
            // The cache's order is not the session's: a frame whose write failed
            // as the connection died was put back after later ones.
            event.setMessage(org.atmosphere.ai.resume.RoomCatchUp.inSessionOrder(cached));
            message = event.getMessage();
        } else if (catchUp != null && !catchUp.beforeLive(message)) {
            // A frame the member's catch-up wrote, or that its client holds.
            return;
        }

        // RawMessage = broadcast from StreamingSession (streaming texts, progress, complete, error).
        // Unwrap and delegate to AbstractReflectorAtmosphereHandler which writes through
        // the AsyncIOWriter chain (TrackMessageSizeInterceptor adds length-prefix).
        if (message instanceof RawMessage raw) {
            event.setMessage(raw.message());
            writeThrough(event, resource);
            return;
        }

        // A prompt never arrives here: onRequest dispatches it to the connection
        // that sent it (dispatchPrompt). Anything broadcast on the path (a gRPC
        // Send, an application or admin broadcast, a message a cluster filter
        // relayed from another node) is written to the subscribers like any
        // broadcast, and never run as a prompt in every subscriber's session.
        writeThrough(event, resource);
    }

    @Override
    public boolean acceptHandoff(AtmosphereResource resource, String message) {
        return dispatchPrompt(resource, message);
    }

    /**
     * Who answers on the connection {@code resource}: its principal
     * ({@link #resolveRunOwner}), the connection and its {@code ai.userRoles}.
     *
     * @throws IllegalStateException when the connection's request can no longer be read
     */
    private static org.atmosphere.ai.human.HumanInputs.Answerer answererOn(AtmosphereResource resource) {
        return new org.atmosphere.ai.human.HumanInputs.Answerer(resolveRunOwner(resource), resource.uuid(),
                org.atmosphere.ai.tool.ToolExecutionHelper.extractCallerSet(resource, "ai.userRoles"));
    }

    /**
     * Take {@code message} as the answer of the connection {@code resource} to a
     * question of this application's {@link org.atmosphere.ai.human.HumanInputs}:
     * the answerer is the connection's principal ({@link #resolveRunOwner}) and
     * its {@code ai.userRoles}. An answer refused, malformed or too large leaves
     * the question pending, one that could not be recorded now ({@code BUSY})
     * leaves it pending to be sent again, and one to a question that ended
     * already ({@code ALREADY_ANSWERED}) is not recorded: each is answered on
     * the connection with {@link #humanInputErrorFrame}. An answer to no
     * question pending here ({@code UNKNOWN}) is relayed to the node holding
     * it when the application turns the cluster relay on
     * ({@link org.atmosphere.ai.human.ClusterHumanInputRelay}); otherwise it is
     * logged at WARN and answered with an error frame: the question, if it is
     * pending at all, is on another node, which the answer must reach.
     *
     * @return {@code false}, with nothing resolved, when the connection's request
     * can no longer be read (a long-polling poll that returned after the answer
     * resolved to it): the caller waits for the client's next connection, as
     * for a prompt ({@link #dispatchPrompt(AtmosphereResource, String)})
     */
    private boolean answerHumanInput(AtmosphereResource resource, String message) {
        org.atmosphere.ai.human.HumanInputs.Answerer answerer;
        try {
            answerer = answererOn(resource);
        } catch (IllegalStateException e) {
            logger.debug("Human input answer on {}: its request can no longer be read; handed to the next "
                    + "connection", resource.uuid(), e);
            return false;
        }
        var inputs = org.atmosphere.ai.human.HumanInputs.of(resource.getAtmosphereConfig());
        var requestId = org.atmosphere.ai.human.HumanInputs.requestIdOf(message).orElse(null);
        // The run parked on the question, read before the answer ends it.
        var parkedRun = inputs.parkedRunOf(requestId);
        // Whether the connection follows that run already, read before the
        // answer wakes it: a woken run may end before the answer returns.
        var followedBefore = parkedRun.isPresent() && followsRun(resource, parkedRun.get());
        var relay = org.atmosphere.ai.human.ClusterHumanInputRelay.forApplication(resource.getAtmosphereConfig());
        var outcome = inputs.answer(message, answerer, relay.isPresent());
        if (outcome == org.atmosphere.ai.human.HumanInputs.AnswerOutcome.UNKNOWN && relay.isPresent()) {
            if (requestId != null && relay.get().publish(message, answerer)) {
                // Not pending here: the node holding the question takes it. This
                // node is not told how; the client sees the run go on, or not.
                logger.debug("Human input answer for {} on {}: not pending here; relayed to the cluster",
                        requestId, resource.uuid());
                return true;
            }
            logger.warn("Human input answer for {} on {}: no such question is pending on this node and the "
                    + "cluster relay could not publish it; not recorded", requestId, resource.uuid());
        } else if (outcome == org.atmosphere.ai.human.HumanInputs.AnswerOutcome.UNKNOWN) {
            logger.warn("Human input answer for {} on {}: no such question is pending on this node and the "
                    + "cluster relay is off; not recorded", requestId, resource.uuid());
        }
        var reason = switch (outcome) {
            case REFUSED -> "Human input answer refused: not authorized to answer this question";
            case MALFORMED -> "Human input answer refused: it does not read as the expected answer";
            case TOO_LARGE -> "Human input answer refused: it is larger than "
                    + org.atmosphere.ai.human.HumanInputs.MAX_ANSWER_BYTES + " bytes";
            case ALREADY_ANSWERED -> "Human input answer not recorded: the question was answered or expired already";
            case BUSY -> "Human input answer not recorded: the run could not record it now; send it again";
            case UNKNOWN -> "Human input answer not recorded: no such question is pending on this node; it "
                    + "ended already, or it is pending on another node (send the answer to that node, or turn "
                    + "on the cluster relay)";
            case ACCEPTED, NOT_HUMAN_INPUT -> null;
        };
        if (reason == null) {
            logger.debug("Human input answer on {}: {}", resource.uuid(), outcome);
            if (outcome == org.atmosphere.ai.human.HumanInputs.AnswerOutcome.ACCEPTED && parkedRun.isPresent()) {
                beforeFollowingWokenRun.accept(parkedRun.get());
                followWokenRun(resource, parkedRun.get(), followedBefore);
            }
            return true;
        }
        try {
            resource.write(humanInputErrorFrame(UUID.randomUUID().toString(), requestId, outcome.name(), reason));
        } catch (RuntimeException e) {
            logger.warn("Could not tell {} its human input answer was refused: {}", resource.uuid(), e.toString());
        }
        return true;
    }

    /**
     * The owner of a parked run answered its question on {@code resource}:
     * the connection follows the run as it is woken, as a reattach by its id
     * does. A reviewer who answered is not attached: the right to answer is
     * not the right to read the run ({@code reattachPrompt} checks the owner).
     * A connection that followed the run before it answered keeps its
     * subscriber and is replayed nothing ({@code keepFollowing}): the woken run
     * may have ended already, and replaying it would write it twice.
     */
    private void followWokenRun(AtmosphereResource resource, String runId, boolean followedBefore) {
        try {
            var registry = runRegistry(resource);
            var connection = org.atmosphere.ai.RunScopedResource.connection(resource);
            registry.lookupReplayable(runId).ifPresent(run -> {
                if (followedBefore) {
                    org.atmosphere.ai.resume.RunReattachSupport.keepFollowing(connection, run);
                } else {
                    org.atmosphere.ai.resume.RunReattachSupport.reattachPrompt(connection, registry, run);
                }
            });
        } catch (RuntimeException e) {
            logger.debug("Connection {} could not follow woken run {}", resource.uuid(), runId, e);
        }
    }

    /** Whether {@code resource}'s connection follows the run {@code runId} now. */
    private boolean followsRun(AtmosphereResource resource, String runId) {
        try {
            return runRegistry(resource).lookupReplayable(runId)
                    .map(run -> run.replayBuffer().follows(org.atmosphere.ai.RunScopedResource.connection(resource)))
                    .orElse(false);
        } catch (RuntimeException e) {
            logger.debug("Connection {}: could not tell whether it follows run {}", resource.uuid(), runId, e);
            return false;
        }
    }

    /**
     * The error frame a human-input answer that was not recorded (refused,
     * malformed, oversized, sent while the run could not record it, or to a
     * question that ended already) is answered with on the answerer's own
     * connection: a session of its own ({@code seq} 1, as
     * {@link #webSocketRefusalFrame}), so it never ends the run that asked.
     * {@code code} is the
     * {@link org.atmosphere.ai.human.HumanInputs.AnswerOutcome} name and
     * {@code requestId} the question's id; neither carries the answer.
     */
    static String humanInputErrorFrame(String sessionId, String requestId, String code, String message) {
        var frame = new java.util.LinkedHashMap<String, Object>();
        frame.put("type", "error");
        frame.put("data", message);
        frame.put("code", code);
        if (requestId != null) {
            frame.put("requestId", requestId);
        }
        frame.put("recoverable", true);
        frame.put("sessionId", sessionId);
        frame.put("seq", 1);
        return HUMAN_INPUT_JSON.writeValueAsString(frame);
    }

    private static final tools.jackson.databind.ObjectMapper HUMAN_INPUT_JSON =
            tools.jackson.databind.json.JsonMapper.builder().build();

    /** Told the connection of each message this endpoint accepted; {@code null} for nobody. */
    private volatile java.util.function.Consumer<AtmosphereResource> acceptedMessageListener;

    /**
     * Report each message a client's connection sent and this endpoint
     * accepted to {@code listener}, with that connection: a refused message, or
     * one that names a connection its sender does not hold, is not reported.
     *
     * @param listener the listener, or {@code null} for none
     */
    public void onAcceptedMessage(java.util.function.Consumer<AtmosphereResource> listener) {
        this.acceptedMessageListener = listener;
    }

    private boolean accepted(AtmosphereResource connection, boolean dispatched) {
        var listener = acceptedMessageListener;
        if (dispatched && listener != null) {
            listener.accept(connection);
        }
        return dispatched;
    }

    /**
     * Runs {@code userMessage} as a prompt of {@code resource}, the one
     * connection that sent it: an approval answer is routed to its pending
     * approval, anything else starts a streaming session and dispatches the
     * {@code @Prompt} method on a virtual thread.
     *
     * @return {@code false}, with nothing started, when the connection's request
     * can no longer be read (the container recycled it: a long-polling poll that
     * returned after the prompt resolved to it); the caller then treats the
     * prompt as one whose connection is not registered
     */
    boolean dispatchPrompt(AtmosphereResource resource, String userMessage) {
        return dispatchPrompt(resource, userMessage, null);
    }

    /**
     * Run {@code userMessage} as a prompt of {@code resource}, under
     * {@code clientRunId} when the client minted one for it
     * ({@link org.atmosphere.ai.resume.ClientRunIds}): the run takes that id,
     * unless the registry has a run by it — the same prompt sent again after a
     * reload, or arriving after its resend — when the prompt reattaches
     * {@code resource} to that run instead of running a second time. A caller
     * that does not own that run (the rule a reattach follows) gets a run of
     * its own, under an id of the server's.
     */
    boolean dispatchPrompt(AtmosphereResource resource, String userMessage, String clientRunId) {

        // Fast-path: route approval responses to the existing session's registry
        // instead of creating a new session and dispatching to @Prompt. Walks
        // every session registered for this resource (concurrent prompts on the
        // same socket) and only short-circuits on RESOLVED; a stale/unknown ID
        // in one overlapping session is not allowed to swallow the message
        // before a sibling session that owns it gets a turn.
        // A human's answer to a question a @Prompt body asked (HumanDesk): routed
        // to the application's pending questions, never to a tool approval, the
        // cluster relay or a @Prompt method, whatever becomes of it.
        if (org.atmosphere.ai.human.HumanInputs.isHumanInputMessage(userMessage)) {
            return answerHumanInput(resource, userMessage);
        }
        if (ApprovalRegistry.isApprovalMessage(userMessage)) {
            if (AiStreamingSession.tryResolveApprovalForResource(resource.uuid(), userMessage)) {
                logger.debug("Approval response routed for resource {}", resource.uuid());
                return true;
            }
            // Not ours. Behind a load balancer the reviewer's answer routinely
            // lands on a node that isn't parking the run, so hand it to the
            // cluster relay with who sent it: the node holding the approval
            // completes the future once it checked the sender owns the run. A
            // no-op unless the relay is installed, and the message is never
            // re-published by a receiving node, so an id nobody owns cannot
            // bounce around the cluster.
            var relay = org.atmosphere.ai.approval.ClusterApprovalRelay.forApplication(
                    resource.getAtmosphereConfig());
            if (relay.isPresent()) {
                org.atmosphere.ai.human.HumanInputs.Answerer answerer;
                try {
                    answerer = answererOn(resource);
                } catch (IllegalStateException e) {
                    logger.debug("Approval answer on {}: its request can no longer be read; handed to the next "
                            + "connection", resource.uuid(), e);
                    return false;
                }
                if (relay.get().publish(userMessage, answerer)) {
                    logger.debug("Approval not local to resource {}; relayed to the cluster",
                            resource.uuid());
                    return true;
                }
            }
            // Cross-session fallback deliberately not used here: scanning all
            // active sessions weakens approval ownership guarantees. Without a
            // relay installed, an approval whose resource UUID changed after a
            // transport reconnect times out and the new session must re-trigger
            // the tool call.
            logger.warn("Approval message with no pending approval for resource {}", resource.uuid());
            return true;
        }

        if (clientRunId != null) {
            var known = runRegistry(resource).lookupReplayable(clientRunId);
            if (known.isPresent()) {
                if (promptOfKnownRun(resource, known.get())) {
                    return true;
                }
                clientRunId = null;
            }
        }

        // Multi-modal input: when inbound decoding is enabled, an uploaded
        // image / audio / file arrives as a {"type":"content",...} envelope.
        // Decode it into the accompanying text prompt plus typed Content parts;
        // the parts are stashed on the session below so the @Prompt method's
        // session.stream(text) threads them onto the model request (e.g. the
        // OpenAI image_url block). Off by default and byte-identical to the
        // text-only path when disabled or when the frame is a plain prompt.
        var multiModal = org.atmosphere.ai.MultiModalInput.decode(userMessage);
        var promptText = multiModal.text();

        // Snapshot business.* request attributes so the VT dispatch below
        // can re-apply them on the virtual-thread's own MDC. MDC is
        // thread-local — setting it on the servlet thread does nothing for
        // logs produced by the VT. Apply + clear is wrapped around the VT
        // body (see promptThread below).
        // Everything this turn reads from the connection's request is read here,
        // before anything is registered for it (streaming session, run, @Prompt
        // thread): a request the container recycled throws IllegalStateException
        // on the first read, and the prompt is then handed back undispatched.
        final java.util.Map<String, String> businessMdc;
        final boolean roomBroadcast;
        final String runUserId;
        try {
            businessMdc = snapshotBusinessMdc(resource);
            // Per-client by default: the reply streams back only to the resource
            // that sent the prompt. When the endpoint opts into broadcastReply, the
            // single reply instead fans out to every subscriber on the per-path
            // broadcaster (the room). Either way the prompt was already dispatched
            // to this one originating resource (see onRequest), so the @Prompt
            // method — and the LLM call inside it — runs exactly once.
            // Read the volatile once so the delivery scope stamped on the request
            // below is the one the delegate actually uses. Interceptors read the
            // stamp to keep prompter-scoped frames off a room-wide reply.
            roomBroadcast = broadcastReply;
            if (resource.getRequest() != null) {
                resource.getRequest().setAttribute(
                        StreamingSessions.ROOM_BROADCAST_ATTRIBUTE, roomBroadcast);
            }
            runUserId = resolveRunOwner(resource);
        } catch (IllegalStateException e) {
            logger.debug("Request of connection {} is no longer usable; prompt not dispatched to it",
                    resource.uuid(), e);
            return false;
        }
        // The run reads the connection through its view: a page reloaded while the
        // run goes on (before its first frame, or after) cancels the request, and
        // what the run reads of it then — the @Prompt method, its tools and their
        // permission lookup, the interceptors, a handoff to another agent — reads
        // what the request held. What is written to the connection takes the
        // connection itself. A handoff passes the view along.
        final var run = org.atmosphere.ai.RunScopedResource.of(resource);
        final var connection = org.atmosphere.ai.RunScopedResource.connection(resource);
        if (multiModal.parts().isEmpty()) {
            logger.info("Received prompt from {}: {}", resource.uuid(), promptText);
        } else {
            logger.info("Received multi-modal prompt from {} ({} part(s)): {}",
                    resource.uuid(), multiModal.parts().size(), promptText);
        }

        return startRun(new TurnStart(resource, run, connection, promptText, multiModal, roomBroadcast,
                runUserId, businessMdc, clientRunId, firstDrive(resource, runUserId), null, null, null, null,
                null, null, false, null));
    }

    /** This endpoint's {@link org.atmosphere.ai.resume.PromptRedriver}: {@link #redrive}. */
    private final org.atmosphere.ai.resume.PromptRedriver bodyRedriver = new BodyRedriver();

    /** Invokes this endpoint's {@code @Prompt} body again for a resumed durable run ({@link #redrive}). */
    private final class BodyRedriver implements org.atmosphere.ai.resume.PromptRedriver {
        @Override
        public Outcome redrive(org.atmosphere.ai.resume.EffectRecord.PromptSeed seed, StreamingSession session,
                               AtmosphereResource resource) {
            return AiEndpointHandler.this.redrive(seed, session, resource);
        }
    }

    /**
     * Drives the {@code @Prompt} body of this endpoint's runs parked on a
     * human's question again, with no client: once a question ended (its
     * answer, its deadline) into the run its first drive registered here,
     * muted until the body reaches that question; after a restart into a
     * fresh run, so the body parks again on its question. The drive runs as a
     * prompt dispatched now does — the endpoint's sessions, memory, guardrails,
     * interceptors and timeout, the application's AI environment — over a
     * resource with no connection behind it ({@link DetachedRunResource}).
     */
    private final class EndpointParkDriver implements org.atmosphere.ai.resume.ParkDriver {

        @Override
        public boolean drive(org.atmosphere.ai.resume.DurableRunContext context,
                             org.atmosphere.ai.resume.EffectRecord.PromptSeed seed, String requestId,
                             boolean restore, java.util.function.Consumer<DriveEnd> ended) {
            return driveParked(context, seed, requestId, restore, ended);
        }

        @Override
        public boolean drivenElsewhere(String runId, boolean restore) {
            // A wake (restore = false) is of a run parked on this path, held here since: a run by
            // its id registered here with no turn kept is the registration its drive left as it
            // parked, under an endpoint at this path destroyed since, never a live drive.
            return restore && runRegistry(null).lookup(runId).isPresent();
        }

        @Override
        public void forget(String runId) {
            var turn = parkedTurns.remove(runId);
            if (turn != null) {
                releaseKeptMemory(runId, turn.memoryKey(), turn.memoryOwner(), turn.restored());
            }
        }
    }

    /** {@link EndpointParkDriver#drive}. */
    private boolean driveParked(org.atmosphere.ai.resume.DurableRunContext context,
                                org.atmosphere.ai.resume.EffectRecord.PromptSeed seed, String requestId,
                                boolean restore,
                                java.util.function.Consumer<org.atmosphere.ai.resume.ParkDriver.DriveEnd> ended) {
        var config = durableConfig;
        if (config == null || destroyed) {
            return false;
        }
        var runId = context.runId();
        var adopt = restore ? null : parkedTurns.get(runId);
        var registered = adopt == null ? runRegistry(null).lookup(runId).orElse(null) : null;
        if (registered != null) {
            if (restore) {
                // A run by that id is live here with no turn kept for it: not this drive's.
                logger.warn("Durable run {}: registered here with no parked turn; not driven again", runId);
                return false;
            }
            // Its wake: the registration its drive left as it parked, under an endpoint at this
            // path destroyed since (EndpointParkDriver#drivenElsewhere), whose turn was not left
            // to this one (that endpoint was driving the run as it was destroyed). The run is
            // driven into a registration of this endpoint's, as a run parked before a restart
            // is; the one left is let go of without ending the run.
            logger.info("Durable run {}: parked under an endpoint destroyed since; driven on by this one", runId);
            runRegistry(null).release(registered);
        }
        var memoryKey = seed.memoryKey() != null ? seed.memoryKey()
                : adopt != null ? adopt.memoryKey() : null;
        var memoryOwner = memoryOwnerOf(seed, memoryKey);
        java.util.Map<String, Object> attributes;
        if (adopt != null) {
            attributes = new java.util.HashMap<>(adopt.attributes());
        } else {
            // After a restart only what the run's journal holds is known: its
            // principal and conversation. Its roles are not replayed.
            attributes = new java.util.HashMap<>();
            attributes.put("ai.userId", context.userId());
            if (seed.conversationId() != null) {
                attributes.put("ai.conversationId", seed.conversationId());
            }
        }
        attributes.put(DetachedRunResource.DETACHED_ATTRIBUTE, Boolean.TRUE);
        AtmosphereResource resource;
        try {
            resource = DetachedRunResource.create(config, runId, pathTemplate, attributes);
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: no resource could be made to drive its body again ({})", runId,
                    e.toString(), e);
            return false;
        }
        var spine = org.atmosphere.ai.resume.DurableRuns.of(config).spine();
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.function.Consumer<org.atmosphere.ai.resume.ParkDriver.DriveEnd> end = how -> {
            if (once.compareAndSet(false, true)) {
                ended.accept(how);
            }
        };
        var durability = new TurnDurability() {
            @Override
            public java.util.Optional<org.atmosphere.ai.resume.DurableRunContext> begin(String id) {
                return java.util.Optional.of(context);
            }

            @Override
            public void end(org.atmosphere.ai.resume.DurableRunContext c, boolean success) {
                try {
                    spine.completeDrive(c, success);
                } finally {
                    try {
                        parkedRunEnded(runId, memoryKey, memoryOwner, adopt == null || adopt.restored());
                        end.accept(success ? org.atmosphere.ai.resume.ParkDriver.DriveEnd.COMPLETED
                                : org.atmosphere.ai.resume.ParkDriver.DriveEnd.FAILED);
                    } finally {
                        // Its hold is gone now (or was never this drive's to end).
                        synchronized (keptMemoryLock) {
                            endedParkedRuns.remove(runId);
                        }
                    }
                }
            }

            @Override
            public void notBegun() {
                end(context, false);
            }

            @Override
            public boolean canPark() {
                return true;
            }

            @Override
            public void park(org.atmosphere.ai.resume.DurableRunContext c) {
                try {
                    spine.releaseDrive(c);
                } finally {
                    end.accept(org.atmosphere.ai.resume.ParkDriver.DriveEnd.PARKED);
                }
            }
        };
        final java.util.Map<String, String> businessMdc;
        try {
            businessMdc = snapshotBusinessMdc(resource);
        } catch (IllegalStateException e) {
            logger.debug("Durable run {}: its request could not be read", runId, e);
            return false;
        }
        var message = seed.message() != null ? seed.message() : "";
        logger.info("Durable run {}: invoking its @Prompt body again, {}", runId,
                adopt != null ? "its question ended" : "parked before this node started");
        try {
            return startRun(new TurnStart(resource, org.atmosphere.ai.RunScopedResource.of(resource),
                    org.atmosphere.ai.RunScopedResource.connection(resource), message,
                    new org.atmosphere.ai.MultiModalInput.Decoded(message, List.of()), false, context.userId(),
                    businessMdc, null, durability, runId, new ParkedRunLeaf(runId), memoryKey,
                    seed.conversationId(), adopt, adopt != null ? requestId : null, true, memoryOwner));
        } catch (RuntimeException | Error e) {
            // startRun ended the run it registered; the drive did not begin.
            logger.warn("Durable run {}: its body could not be driven again", runId, e);
            if (once.get()) {
                return true;
            }
            spine.releaseDrive(context);
            return false;
        }
    }

    /**
     * A parked run's wake or restore drive finished the run: its kept turn
     * goes, and the conversation memory its body used is cleared when the
     * connection it was kept for left and is not back (or, after a restart, when no
     * connection by that id is here), unless another parked run goes on with
     * it. A long-polling client is back, or here, between two polls too
     * ({@link #clientGoesOnUnder}).
     */
    private void parkedRunEnded(String runId, String memoryKey, String memoryOwner, boolean restored) {
        parkedTurns.remove(runId);
        synchronized (keptMemoryLock) {
            endedParkedRuns.add(runId);
        }
        releaseKeptMemory(runId, memoryKey, memoryOwner, restored);
    }

    /**
     * The run {@code runId}, which used the conversation memory
     * {@code memoryKey}, ended: that memory is cleared when it was kept for
     * the runs of a connection that left and is not back (or, for a {@code restored} run,
     * when no connection by that id is here) and no other run held here goes
     * on with it. A run that shares it clears it when it ends in turn. Only
     * what is stored as the run's owner's ({@code memoryOwner}), or as the
     * identity's that left the conversation kept, is cleared. While another
     * holds the id ({@link #anotherHolds}) the id stays theirs; what the run
     * stored as they were being admitted is cleared even so, as their
     * departure would not clear it.
     */
    private void releaseKeptMemory(String runId, String memoryKey, String memoryOwner, boolean restored) {
        if (memoryKey == null || memory == null) {
            return;
        }
        var config = durableConfig;
        boolean left;
        boolean gone;
        boolean another;
        synchronized (keptMemoryLock) {
            if (parkedRunGoesOnWith(memoryKey, runId)) {
                logger.debug("Conversation memory {} kept: another parked run goes on with it", memoryKey);
                return;
            }
            // A client back under the id owns the conversation: its own departure clears it.
            var back = clientGoesOnUnder(memoryKey);
            left = keptMemory.remove(memoryKey) && !back;
            another = anotherHolds(memoryKey, memoryOwner);
            gone = left || (restored && !back && !another && config != null
                    && config.resourcesFactory().findResource(memoryKey).isEmpty());
        }
        if (gone || another) {
            try {
                // Nothing stored is nothing to clear: another's first message may be on its way.
                if (memory.storesOwners() && (!another || memory.stored(memoryKey).isPresent())) {
                    new OwnedConversationMemory(memory, memoryOwner).clear(memoryKey);
                }
                if (left || (gone && !memory.storesOwners())) {
                    memoryOfHolder(memoryKey).clear(memoryKey);
                }
            } catch (RuntimeException e) {
                logger.warn("Conversation memory {} could not be cleared ({})", memoryKey, e.toString());
            }
        }
        if (gone) {
            releaseTrackingId(memoryKey);
        }
    }

    /**
     * Whether a client goes on under the tracking id {@code uuid} here, so what
     * the id holds is its own to leave: its connection is live, or was lost and
     * what it held waits for its runs to end ({@link #deferredReleases}) or,
     * the id being an identity's, one is being admitted, it long-polls and is
     * between two polls, or a turn of it runs. The conversation and the id of an identity
     * that then stops without a departure expire ({@link #expireTrackingId}).
     * Those of a client nobody authenticated do not: it goes on for as long as
     * its connection is live.
     */
    private boolean clientGoesOnUnder(String uuid) {
        if (liveConnections.containsKey(uuid)) {
            return true;
        }
        var claim = trackingIdOwners.get(uuid);
        if (claim != null && (claim.admitting() > 0 || longPollingClients.tracks(uuid)
                || AiStreamingSession.resourceHasActiveSessions(uuid))) {
            return true;
        }
        // Last: a departure defers its release once its runs are its sessions no more.
        var deferred = deferredReleases.get(uuid);
        // Back since the loss, it is released by the connection back, or expires.
        return deferred != null && (!deferred.back() || claim != null);
    }

    /**
     * Invoke the {@code @Prompt} body of a crashed durable run again, for the
     * connection {@code resource} that reconnected with its run id: the
     * {@link org.atmosphere.ai.resume.PromptRedriver} this endpoint registers.
     * The run is started as a prompt dispatched now is — registered under its
     * id, so a client that reloads meanwhile reattaches to it, with the same
     * sessions, memory, guardrails, interceptors and decorators, the endpoint's
     * timeout and the application's AI environment — over {@code session},
     * which carries the run's replay-mode scope, in the first drive's
     * conversation, its memory keyed as the first drive's was. The drive is the
     * resumer's: this neither begins nor completes it, and reports how the run
     * ended.
     *
     * <p>Declines, starting nothing, without a connection (an admin re-drive:
     * the body reads the connection's request, and approvals and memory route
     * by it), without the run's scope on {@code session}, or when the
     * connection's request can no longer be read. When a run by that id is
     * registered here already (another resume of it, or its first drive, got
     * there first), with or without a connection, nothing is started either:
     * {@code resource}, if any, is reattached to that run, and the outcome
     * says whether it is still running
     * ({@link org.atmosphere.ai.resume.PromptRedriver.Outcome#RUNNING}, its own
     * drive holds the lease) or has ended
     * ({@link org.atmosphere.ai.resume.PromptRedriver.Outcome#ENDED}).</p>
     */
    org.atmosphere.ai.resume.PromptRedriver.Outcome redrive(org.atmosphere.ai.resume.EffectRecord.PromptSeed seed,
                                                            StreamingSession session,
                                                            AtmosphereResource resource) {
        var declined = org.atmosphere.ai.resume.PromptRedriver.Outcome.DECLINED;
        var context = org.atmosphere.ai.resume.DurableRunContext.of(session);
        if (context == null || !context.replayMode()) {
            return declined;
        }
        // A run by that id registered here (another resume of it, or its first
        // drive) is that drive's, whoever asks: an admin re-drive, or a
        // connection that cannot run the body, must not take it for a decline
        // and run the runtime beside it or give its lease back.
        var known = runRegistry(resource).lookupReplayable(context.runId());
        if (known.isPresent()) {
            logger.info("Run {} is registered here; its @Prompt body is not invoked again", context.runId());
            if (resource != null) {
                try {
                    promptOfKnownRun(resource, known.get());
                } catch (IllegalStateException e) {
                    logger.debug("Connection {} could not be reattached to run {}",
                            resource.uuid(), context.runId(), e);
                }
            }
            return known.get().isDone()
                    ? org.atmosphere.ai.resume.PromptRedriver.Outcome.ENDED
                    : org.atmosphere.ai.resume.PromptRedriver.Outcome.RUNNING;
        }
        if (resource == null) {
            return declined;
        }
        final java.util.Map<String, String> businessMdc;
        try {
            businessMdc = snapshotBusinessMdc(resource);
            if (resource.getRequest() != null) {
                resource.getRequest().setAttribute(StreamingSessions.ROOM_BROADCAST_ATTRIBUTE, false);
            }
        } catch (IllegalStateException e) {
            logger.debug("Request of connection {} is no longer usable; run {} not re-driven for it",
                    resource.uuid(), context.runId(), e);
            return declined;
        }
        var runEnd = new java.util.concurrent.CompletableFuture<Boolean>();
        var registered = new java.util.concurrent.atomic.AtomicReference<
                org.atmosphere.ai.resume.PromptRedriver.Outcome>();
        var durability = new TurnDurability() {
            @Override
            public java.util.Optional<org.atmosphere.ai.resume.DurableRunContext> begin(String runId) {
                return java.util.Optional.of(context);
            }

            @Override
            public void end(org.atmosphere.ai.resume.DurableRunContext ended, boolean success) {
                runEnd.complete(success);
            }

            @Override
            public void notBegun() {
                runEnd.complete(false);
            }

            @Override
            public void registeredAlready(boolean running) {
                registered.set(running
                        ? org.atmosphere.ai.resume.PromptRedriver.Outcome.RUNNING
                        : org.atmosphere.ai.resume.PromptRedriver.Outcome.ENDED);
            }
        };
        var message = seed.message() != null ? seed.message() : "";
        logger.info("Run {}: invoking its @Prompt body again for {}", context.runId(), resource.uuid());
        if (!startRun(new TurnStart(resource, org.atmosphere.ai.RunScopedResource.of(resource),
                org.atmosphere.ai.RunScopedResource.connection(resource), message,
                new org.atmosphere.ai.MultiModalInput.Decoded(message, List.of()), false, context.userId(),
                businessMdc, null, durability, context.runId(), session, seed.memoryKey(),
                seed.conversationId(), null, null, false, null))) {
            // Only a run by that id registered here already stops a resumed run starting.
            var already = registered.get();
            return already != null ? already : org.atmosphere.ai.resume.PromptRedriver.Outcome.RUNNING;
        }
        return runEnd.join()
                ? org.atmosphere.ai.resume.PromptRedriver.Outcome.COMPLETED
                : org.atmosphere.ai.resume.PromptRedriver.Outcome.FAILED;
    }

    /**
     * The durable drive of a prompt dispatched now: begun on the spine of the
     * application {@code resource} belongs to, under {@code runUserId}, and
     * completed on it.
     */
    private TurnDurability firstDrive(AtmosphereResource resource, String runUserId) {
        var spine = durableSpine(resource);
        return new TurnDurability() {
            @Override
            public java.util.Optional<org.atmosphere.ai.resume.DurableRunContext> begin(String runId) {
                return spine.beginDrive(runId, runUserId, pathTemplate);
            }

            @Override
            public void end(org.atmosphere.ai.resume.DurableRunContext context, boolean success) {
                spine.completeDrive(context, success);
            }

            @Override
            public boolean canPark() {
                return true;
            }

            @Override
            public void park(org.atmosphere.ai.resume.DurableRunContext context) {
                spine.releaseDrive(context);
            }
        };
    }

    /**
     * How a run's durable drive begins and ends. The run's thread begins it
     * before the {@code @Prompt} body dispatches and ends it once, at the run's
     * end: when the body returned, or, for a run the body left open, when its
     * session ends.
     */
    private interface TurnDurability {

        /** Begin the drive of {@code runId}: its scope, or none when the run is not driven durably. */
        java.util.Optional<org.atmosphere.ai.resume.DurableRunContext> begin(String runId);

        /** End the drive begun by {@link #begin}, {@code success} when the run completed normally. */
        void end(org.atmosphere.ai.resume.DurableRunContext context, boolean success);

        /** The run ended before its drive began: it failed setting its turn up. */
        default void notBegun() {
        }

        /**
         * A resumed run was not started: a run by its id is registered here
         * already, {@code running} when it has not ended.
         */
        default void registeredAlready(boolean running) {
        }

        /**
         * Whether the drive may park on a human's question that outlives its
         * turn: a first drive may, a crash-resume re-drive may not.
         */
        default boolean canPark() {
            return false;
        }

        /**
         * End the drive begun by {@link #begin} that parked: its lease is
         * given back and the run is not finished. A drive that cannot park
         * ends failed.
         */
        default void park(org.atmosphere.ai.resume.DurableRunContext context) {
            end(context, false);
        }
    }

    /**
     * What a run is started from: the connection that prompted it and what was
     * read of its request, the prompt, the client's run id if it minted one,
     * and how its durable drive begins and ends. A crashed run whose body is
     * invoked again also has its own id ({@code resumedRunId}), the session its
     * resume writes to ({@code leaf}, already taped by the resume), the key
     * of the conversation memory its first drive used ({@code memoryKey}) and
     * the conversation it ran in ({@code conversationId}); {@code null} for a
     * prompt dispatched now. A parked run driven again without its connection
     * ({@code detached}) also has whose that memory is ({@code memoryOwner},
     * {@code null} for nobody's).
     */
    private record TurnStart(AtmosphereResource resource, AtmosphereResource run, AtmosphereResource connection,
                             String promptText, org.atmosphere.ai.MultiModalInput.Decoded multiModal,
                             boolean roomBroadcast, String runUserId, java.util.Map<String, String> businessMdc,
                             String clientRunId, TurnDurability durability, String resumedRunId,
                             StreamingSession leaf, String memoryKey, String conversationId,
                             ParkedTurn adopt, String muteUntilAnswered, boolean detached, String memoryOwner) {
    }

    /**
     * The turns of the runs parked under an endpoint destroyed at a path, left
     * in its application's properties for the endpoint deployed next there
     * ({@link #leaveTurns}, {@link #adoptLeftTurns}). At most as many as the
     * application holds parked runs.
     */
    private record LeftTurns(java.util.Map<String, ParkedTurn> turns) {
    }

    /** The application property an endpoint at {@code path} leaves its parked runs' turns under. */
    private static String leftTurnsProperty(String path) {
        return AiEndpointHandler.class.getName() + ".parkedTurns:" + path;
    }

    /**
     * This endpoint is destroyed: the turns of its parked runs that no drive
     * of it is driving now are left to the endpoint deployed next at its path,
     * with any left there before.
     */
    private void leaveTurns(AtmosphereConfig config) {
        var left = new java.util.HashMap<String, ParkedTurn>();
        for (var parked : parkedTurns.entrySet()) {
            if (!startedRuns.containsKey(parked.getKey())) {
                left.put(parked.getKey(), parked.getValue());
            }
        }
        var key = leftTurnsProperty(pathTemplate);
        if (config.properties().get(key) instanceof LeftTurns earlier) {
            earlier.turns().forEach(left::putIfAbsent);
        }
        if (left.isEmpty()) {
            config.properties().remove(key);
        } else {
            config.properties().put(key, new LeftTurns(java.util.Map.copyOf(left)));
        }
    }

    /**
     * Take the turns an endpoint destroyed at this path left
     * ({@link #leaveTurns}): those of the runs the application still holds
     * parked are kept here, so their wake goes on in the registration, replay
     * buffer and execution handle their first drive made, which their
     * clients follow.
     */
    private void adoptLeftTurns(AtmosphereConfig config) {
        if (!(config.properties().remove(leftTurnsProperty(pathTemplate)) instanceof LeftTurns left)) {
            return;
        }
        var parked = org.atmosphere.ai.resume.DurableRuns.of(config).parkedRuns();
        left.turns().forEach((runId, turn) -> {
            if (parked.holds(runId)) {
                parkedTurns.put(runId, turn);
            }
        });
    }

    /**
     * The turn of a run that parked on a human's question, kept for its wake
     * on this node ({@link #parkedTurns}): the run's registration and
     * execution handle, which the wake drive goes on with, the slot of its
     * {@code @Prompt} thread, which a cancel of the run interrupts, the
     * attributes its request held (no connection, no roles), its
     * conversation memory key and whose that memory is, and whether the run was restored on this node
     * (its first drive ran before a restart, or on another node), so its
     * memory is cleared at its end when no connection by that key is here.
     */
    private record ParkedTurn(org.atmosphere.ai.resume.AgentResumeHandle handle,
                              org.atmosphere.ai.ExecutionHandle.Settable execution,
                              java.util.concurrent.atomic.AtomicReference<Thread> promptThread,
                              java.util.Map<String, Object> attributes, String memoryKey, String memoryOwner,
                              boolean restored) {

        /** Whether the drive {@code turn} runs is of a run restored on this node. */
        static boolean restored(TurnStart turn) {
            return turn.detached() && (turn.adopt() == null || turn.adopt().restored());
        }
    }

    /**
     * Start the run of a prompt: register it, build its sessions and dispatch
     * the {@code @Prompt} method on a virtual thread of its own, watched by the
     * endpoint's timeout.
     *
     * @return {@code false} when the prompt was not started: a run by the
     * client's id was registered meanwhile, which {@code resource} is
     * reattached to when it owns it, or, for a resumed run, a run by its id is
     * registered already, which {@code resource} is reattached to and the
     * turn's durability told of
     */
    private boolean startRun(TurnStart turn) {
        final var resource = turn.resource();
        final var run = turn.run();
        final var connection = turn.connection();
        final var promptText = turn.promptText();
        final var multiModal = turn.multiModal();
        final var roomBroadcast = turn.roomBroadcast();
        final var runUserId = turn.runUserId();
        final var businessMdc = turn.businessMdc();
        final var clientRunId = turn.clientRunId();

        // Producer side of the reattach wire: capture the run's text and
        // terminal frame directly above the connection's leaf session, where
        // every outbound frame passes — what the @Prompt method sends and what
        // the runtime streams for session.stream(...) alike — so the replay
        // buffer holds what the client received. Registered with the run below.
        // See RunEventCapturingSession javadoc. Named at creation, so its warnings
        // name the run; its long-polling bounds are the application's.
        var runId = turn.resumedRunId() != null ? turn.resumedRunId()
                : clientRunId != null ? clientRunId : java.util.UUID.randomUUID().toString();
        // A room's run id reaches every member with the reply: the buffer knows
        // its room, so only the prompter's own reattach holds its grace off.
        // A parked run woken on this node goes on in the run its first drive
        // registered: its buffer, its handle, the slot of its @Prompt thread.
        final var adopt = turn.adopt();
        var replayBuffer = adopt != null ? adopt.handle().replayBuffer()
                : roomBroadcast
                ? org.atmosphere.ai.resume.RunEventReplayBuffer.forRoomRun(runId,
                        resource.getAtmosphereConfig(), roomIdOf(resource))
                : org.atmosphere.ai.resume.RunEventReplayBuffer.forRun(runId,
                        resource.getAtmosphereConfig());

        // The run is registered first, under the client's id when it minted one:
        // claimed atomically, so of a prompt and its resend racing one runs and
        // the other reattaches. Its id goes out as soon as its session exists,
        // before the rest of the turn's setup — the facts of the request, the
        // tools' scope, the @Prompt method, its context providers, gateway
        // admission and interceptors — so a page reloaded while that setup runs
        // (a slow first turn) can reattach by it. What could go wrong after this
        // point ends the run, which a client that reattached by its id then sees
        // end. Cancelling the handle via RunRegistry (or admin plane) must
        // actually interrupt the @Prompt virtual thread; we close over
        // promptThreadRef after it's started below.
        var promptThreadRef = adopt != null ? adopt.promptThread()
                : new java.util.concurrent.atomic.AtomicReference<Thread>();
        var runExecutionHandle = adopt != null ? adopt.execution()
                : new org.atmosphere.ai.ExecutionHandle.Settable(() -> {
                    var t = promptThreadRef.get();
                    if (t != null) {
                        t.interrupt();
                    }
                });
        if (!turn.detached()) {
            recordConnectionOwner(run);
        }
        var registry = runRegistry(resource);
        final org.atmosphere.ai.resume.AgentResumeHandle handle;
        if (adopt != null) {
            handle = adopt.handle();
        } else if (turn.resumedRunId() != null) {
            handle = registry.registerIfAbsent(
                    pathTemplate, runUserId, resource.uuid(), runExecutionHandle, replayBuffer, runId);
            if (handle == null) {
                // Another resume of the run, or its first drive, holds it here:
                // its body is not invoked a second time, and the drive it holds
                // is its own. The client follows that run instead.
                logger.info("Run {} is registered meanwhile; its @Prompt body is not invoked again", runId);
                var known = registry.lookupReplayable(runId);
                if (!turn.detached()) {
                    // A drive with no connection has nobody to point at that run.
                    known.ifPresent(k -> promptOfKnownRun(resource, k));
                }
                turn.durability().registeredAlready(known.isPresent() && !known.get().isDone());
                return false;
            }
        } else if (clientRunId != null) {
            handle = registry.registerIfAbsent(
                    pathTemplate, runUserId, resource.uuid(), runExecutionHandle, replayBuffer, runId);
            if (handle == null) {
                // The same prompt took the id meanwhile.
                var known = registry.lookupReplayable(runId);
                return known.isPresent() && promptOfKnownRun(resource, known.get());
            }
            replayBuffer.clientMintedId();
        } else {
            handle = registry.register(
                    pathTemplate, runUserId, resource.uuid(), runExecutionHandle, replayBuffer, runId);
        }
        // A handoff's run: the run that handed the turn off records it, so a
        // client reattaching to that run by its id follows the turn here.
        final boolean handedOffHere;
        if (run.getRequest() != null
                && run.getRequest().getAttribute(org.atmosphere.ai.resume.RunReattachSupport.HANDOFF_FROM_ATTRIBUTE)
                instanceof String from) {
            handedOffHere = true;
            registry.lookupReplayable(from).ifPresent(parent -> parent.replayBuffer().handedOffTo(handle.runId()));
        } else {
            handedOffHere = false;
        }
        // The run's sessions; a failure building them ends the run registered above.
        final org.atmosphere.ai.resume.RunEventCapturingSession capturing;
        final org.atmosphere.ai.AiEnvironment aiEnvironment;
        final String model;
        StreamingSession traced;
        final AiStreamingSession session;
        try {
            capturing = new org.atmosphere.ai.resume.RunEventCapturingSession(
                    turn.leaf() != null ? turn.leaf()
                            : roomBroadcast
                            ? StreamingSessions.startRoomBroadcast(connection)
                            : StreamingSessions.start(connection),
                    replayBuffer);
            StreamingSession delegate = capturing;
            aiEnvironment = environmentFor(resource);
            var settings = aiEnvironment.settings();
            model = endpointModel != null ? endpointModel
                    : (settings != null ? settings.model() : null);

            // Wrap with TracingCapturingSession for top-level observability.
            // This captures metrics for ALL session usage paths (stream(), send(), complete()).
            // It meters the turn once, for the metrics layer of the dispatch
            // above it leaves the turn's meters to it; it reports to JFR too,
            // as that layer does when it meters a call itself.
            traced = delegate;
            if (metrics != AiMetrics.NOOP) {
                traced = new TracingCapturingSession(delegate,
                        org.atmosphere.ai.jfr.CompositeAiMetrics.withJfr(metrics), model);
            }

            // Session tape: wrap the traced leaf so the tape becomes
            // AiStreamingSession's delegate and records everything crossing the
            // session boundary post-decorator (runtime writes, chain-originated
            // events, @Prompt-body sends, handler error/timeout routing). Run
            // identity is late-bound — bindRun fires right after setRunId below.
            // Zero-cost no-op when nothing is installed.
            if (turn.leaf() == null && org.atmosphere.ai.tape.TapeSupport.installed()) {
                traced = org.atmosphere.ai.tape.TapeSupport.wrap(traced,
                        org.atmosphere.ai.tape.TapeRunInfo.endpoint(conversationId(run),
                                resource.uuid(), pathTemplate, model,
                                runtime != null ? runtime.name() : null));
            }

            var responseType = injectables.get(Class.class) instanceof Class<?> c ? c : null;
            session = new AiStreamingSession(traced, runtime,
                    systemPrompt, model, interceptors, run, memoryOf(turn),
                    toolRegistry, guardrails, contextProviders, metrics, responseType);
            if (turn.memoryKey() != null) {
                session.setMemoryKey(turn.memoryKey());
            }
            if (turn.conversationId() != null) {
                session.setConversationId(turn.conversationId());
            }
            // Who may answer what the turn asks a human (HumanDesk): the run's owner.
            session.setRunPrincipal(runUserId);
            if (turn.muteUntilAnswered() != null) {
                // Woken by an answer: what the body sent before the question, its
                // run's client has already; it is not sent twice.
                session.muteUntilAnswered(turn.muteUntilAnswered());
            }
            AiStreamingSession.registerActive(session);
        } catch (RuntimeException | Error e) {
            runExecutionHandle.completeExceptionally(e);
            throw e;
        }

        if (adopt != null) {
            // Its question was answered: a reattaching client is no longer shown it.
            replayBuffer.parkedOn(null);
        }
        if (turn.detached()) {
            // No connection serves the run: its session leaves the live sessions with the run's end.
            replayBuffer.whenTerminated().whenComplete((end, failure) -> AiStreamingSession.removeActiveSession(session));
        }
        // The session's sweep and detach look the run up where it was registered.
        session.setRunId(handle.runId(), registry);
        // The endpoint's destroy reaches the run while it goes on.
        startedRuns.put(handle.runId(), session);
        runExecutionHandle.whenDone().whenComplete((ignored, failure) ->
                startedRuns.remove(handle.runId(), session));
        // Late-bind the tape run to the registry-minted identity so the taped
        // run joins the RunRegistry / EffectJournal runId (provenance). The
        // setRunId metadata frame above buffered pre-bind and is re-keyed here.
        if (traced instanceof org.atmosphere.ai.tape.TapeRecordingSession tape) {
            tape.bindRun(handle.runId(), runUserId);
        }

        // Single terminal flag for the durable spine: set true only when the
        // @Prompt body returned normally, read in finally so completeDrive runs
        // exactly once on every exit path (success, error, Error, timeout-via-
        // interrupt) — releasing the lease and marking the run terminal. A run
        // the body left open (leftOpen) completes its drive at its real end
        // instead, succeeded only when its session completed.
        var durableSpine = durableSpine(resource);
        var durableScope = new java.util.concurrent.atomic.AtomicReference<
                java.util.Optional<org.atmosphere.ai.resume.DurableRunContext>>(java.util.Optional.empty());
        final boolean[] durableSuccess = {false};
        final boolean[] leftOpen = {false};
        if (suspendTimeout > 0) {
            // Read before the prompt thread starts, so the session's deadline
            // is never later than the watchdog's below: an intent confirmation
            // wait ends (and escalates) before the watchdog interrupts the turn.
            session.setTurnDeadline(java.time.Instant.now().plusMillis(suspendTimeout));
        }
        try {
            var promptThread = Thread.startVirtualThread(() -> {
                // Apply business.* MDC on the VT so every log record emitted
                // during the turn (pipeline / runtime / tool calls) carries the
                // tenant/customer/session tags. Clear in finally — otherwise
                // the VT pool leaks keys across turns.
                businessMdc.forEach(org.slf4j.MDC::put);
                // Static AiConfig / AgentRuntimeResolver reads in the @Prompt
                // method (user code) see this endpoint's application.
                var binding = org.atmosphere.ai.AiEnvironment.bind(aiEnvironment);
                try {
                    // The rest of the turn's setup, on the run's own thread: the
                    // thread that handed the prompt over (a WebTransport event
                    // loop, which also flushes what is written to the connection)
                    // is given back once the run is announced, so the run-id
                    // frame leaves while this runs. A failure here ends the run
                    // like a failure of the @Prompt method.
                    prepareTurn(session, multiModal, run, resource, turn.conversationId());
                    // Durable-execution spine: when an operator has opted in (a journal is
                    // resolved), install the per-run scope — the single-writer lease plus
                    // the journal binding — BEFORE the @Prompt body dispatches, so the
                    // journaled tool-memo and LLM-round seams record (or, on a re-drive,
                    // replay) against it. Disabled by default: beginDrive returns empty and
                    // the seams take their byte-identical non-durable path.
                    durableScope.set(turn.durability().begin(handle.runId()));
                    // The run's session carries its scope, so the journaled seams
                    // of whichever runtime drives it resolve it (DurableRunContext.of).
                    durableScope.get().ifPresent(c -> session.putInjectable(
                            org.atmosphere.ai.resume.DurableRunContext.class, c));
                    // The @Prompt input, recorded before the body runs, so a crash
                    // anywhere in it (even before its first model call) leaves a
                    // run whose body a resume can invoke again, on every runtime.
                    durableScope.get().ifPresent(c -> recordPromptInput(durableSpine, c,
                            promptText, multiModal, run, runUserId, model));
                    // Scope confines what the user asked: admit the inbound message
                    // before the @Prompt method runs, so an off-scope prompt never
                    // drives its work (a coordinator's fleet dispatch, tool calls).
                    // A breach streams the inbound message, which renders the
                    // recorded block or redirect through the session.
                    if (session.admitScope(promptText)) {
                        if (roomBroadcast) {
                            // Every member of the room sees what this one asked, as
                            // the turn's first frame, once the turn is admitted (the
                            // session decides when: see setPromptEcho). Recorded with
                            // the run, so a client that reattaches is replayed it.
                            // An approval answer never gets here (the fast path
                            // above), nor does a prompt a breach refused.
                            // Named by its room member id: the tracking id is a capability.
                            var from = org.atmosphere.ai.RoomMemberIds.of(resource.uuid());
                            session.setPromptEcho(promptText, text -> capturing.sendPrompt(text, from));
                        }
                        // A drive that may park (a first drive, or a parked run's wake or
                        // restore drive) whose body this dispatches itself, outside a
                        // room and not handed off to, may park on a question that
                        // outlives its turn; the desk checks the rest at the question.
                        if (!roomBroadcast && !handedOffHere && turn.durability().canPark()
                                && durableScope.get().isPresent()) {
                            var memoryKey = turn.memoryKey() != null ? turn.memoryKey() : run.uuid();
                            var parkedRunId = handle.runId();
                            durableRuns(resource).ifPresent(runs -> session.allowParking(
                                    new org.atmosphere.ai.resume.ParkSite(runs, pathTemplate, memoryKey, () -> {
                                        startedRuns.remove(parkedRunId, session);
                                        org.atmosphere.ai.resume.RunDisconnectGrace.withdraw(parkedRunId);
                                    })));
                        }
                        invokePrompt(promptText, session, run);
                    } else {
                        session.stream(promptText);
                    }
                    // A body that swallowed its park returns into a run that is
                    // parked: it neither succeeds nor ends here.
                    if (!session.isParked()) {
                        durableSuccess[0] = true;
                        leftOpen[0] = endRunWithItsSession(session, replayBuffer, runExecutionHandle, registry,
                                handle);
                    }
                } catch (Throwable t) {
                    // Throwable, not Exception: an Error the @Prompt path throws
                    // without reflection wrapping it must end the run too, or its
                    // handle never completes and the run never leaves the registry.
                    Throwable cause = t;
                    if (t instanceof java.lang.reflect.InvocationTargetException ite
                            && ite.getCause() != null) {
                        cause = ite.getCause();
                    }
                    if (session.isParked()) {
                        // The run parked on a question: its unwind is not a failure.
                        // No error frame, the handle stays open; only an Error other
                        // than the park signal goes on up.
                        if (cause instanceof Error err && !(err instanceof org.atmosphere.ai.human.HumanInputParked)) {
                            throw err;
                        }
                        return;
                    }
                    logger.error("Error invoking @Prompt method", cause);
                    // Route the terminal error through the session, whose capture
                    // records the failure envelope in the replay buffer — a
                    // reconnecting client must be able to tell the turn
                    // terminated in error, not just see the partial text and
                    // hang waiting for a complete frame that never arrives. An
                    // Error gets the same frame (Invariant #2); a failure to write
                    // it must not stop the handle completing or the Error rethrowing.
                    try {
                        session.error(cause);
                    } catch (RuntimeException writeFailure) {
                        logger.warn("Could not send the terminal error of the @Prompt to {}: {}",
                                resource.uuid(), writeFailure.toString(), writeFailure);
                    }
                    runExecutionHandle.completeExceptionally(cause);
                    if (cause instanceof Error err) {
                        throw err;
                    }
                } finally {
                    var parkedOn = durableScope.get().flatMap(org.atmosphere.ai.resume.DurableRunContext::parkTicket);
                    if (parkedOn.isPresent()) {
                        // Checked first: a parked run is neither ended nor left open.
                        finishParkedDrive(parkedOn.get(), turn.durability(), session, durableScope.get().get(),
                                resource, new ParkedTurn(handle, runExecutionHandle, promptThreadRef,
                                        parkedAttributes(run), turn.memoryKey() != null ? turn.memoryKey()
                                        : run.uuid(), parkedMemoryOwner(turn), ParkedTurn.restored(turn)));
                    } else if (durableScope.get().isEmpty()) {
                        turn.durability().notBegun();
                    } else if (leftOpen[0]) {
                        durableScope.get().ifPresent(c -> replayBuffer.whenTerminated().whenComplete((end, failure) ->
                                completeDurableDrive(turn.durability(), session, c,
                                        end != null && "complete".equals(end.type()))));
                    } else {
                        durableScope.get().ifPresent(c -> {
                            // The run is over: a stream that outlives it journals nothing more.
                            session.removeInjectable(org.atmosphere.ai.resume.DurableRunContext.class);
                            turn.durability().end(c, durableSuccess[0]);
                        });
                    }
                    businessMdc.keySet().forEach(org.slf4j.MDC::remove);
                    binding.close();
                }
            });
            promptThreadRef.set(promptThread);
        } catch (RuntimeException | Error e) {
            // The run id went out: a client that reattached by it is told the
            // run ended, and the run leaves the registry.
            logger.error("Could not start run {} of {}", handle.runId(), resource.uuid(), e);
            try {
                session.error(e);
            } catch (RuntimeException writeFailure) {
                logger.warn("Could not send the end of run {} to {}: {}",
                        handle.runId(), resource.uuid(), writeFailure.toString(), writeFailure);
            }
            runExecutionHandle.completeExceptionally(e);
            throw e;
        }
        final var promptThread = promptThreadRef.get();

        if (suspendTimeout > 0) {
            Thread.startVirtualThread(() -> {
                try {
                    if (!promptThread.join(Duration.ofMillis(suspendTimeout))
                            && !watchParkedDrive(promptThread, handle.runId(), durableScope, turn.durability(),
                                    session, resource, new ParkedTurn(handle, runExecutionHandle, promptThreadRef,
                                            parkedAttributes(run), turn.memoryKey() != null ? turn.memoryKey()
                                            : run.uuid(), parkedMemoryOwner(turn), ParkedTurn.restored(turn)))) {
                        logger.warn("@Prompt method timed out after {}ms for client {}",
                                suspendTimeout, resource.uuid());
                        var timeout = new TimeoutException(
                                "Prompt processing timed out after " + suspendTimeout + "ms");
                        // The timeout is the run's terminal frame, for its client
                        // and for one that reattached, also when the client this
                        // session wrote to is gone. Ended through the session
                        // while the run is open (isClosed() is the run's end):
                        // the run records the error numbered as the session's
                        // next frame, so it is written live and replayed under a
                        // seq above the frames the client holds. Ending the
                        // replay first would close the session to it: no live
                        // frame, and an unnumbered event its client drops.
                        // Recorded before the interrupt, so a @Prompt that
                        // swallows it and returns cannot end the run as complete
                        // first; the terminate below ends a run whose session
                        // dropped the call, or failed writing it, all the same.
                        try {
                            if (!session.isClosed()) {
                                session.error(timeout);
                            }
                        } catch (RuntimeException writeFailure) {
                            logger.warn("Could not send the timeout of run {} to {}: {}",
                                    handle.runId(), resource.uuid(), writeFailure.toString(), writeFailure);
                        } finally {
                            handle.replayBuffer().terminate("error", timeout.getMessage());
                            promptThread.interrupt();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        return true;
    }

    /**
     * The turn's setup once its run is announced, on the run's own thread:
     * the request's facts appended to the system prompt, the endpoint's
     * policies, the tools' scope (the run's view of the connection, the
     * code-exec sandbox, the agent filesystem) and the pre-stream hook.
     * {@code conversationId} names the conversation of a resumed run, its
     * first drive's; {@code null} takes the connection's.
     */
    private void prepareTurn(AiStreamingSession session, org.atmosphere.ai.MultiModalInput.Decoded multiModal,
                             AtmosphereResource run, AtmosphereResource resource, String conversationId) {
        // Append grounded facts to the END of the system prompt via
        // FactResolver. Appending (not prepending) keeps the stable
        // persona/skills text a byte-identical prefix across turns so
        // provider prompt-prefix caches keep hitting while volatile facts
        // (time.now changes every minute) ride in a trailing block.
        // DefaultFactResolver supplies time.now + time.timezone; apps can
        // install a richer resolver via FactResolverHolder.install(). Every
        // turn pays one resolver call per endpoint — no ThreadLocal, no
        // per-@AiTool wiring. Read through the run's view of the
        // connection: the page may have reloaded since the run id went out.
        session.setSystemPrompt(appendResolvedFacts(systemPrompt, run));

        // Thread the decoded multi-modal parts into the session so the next
        // stream(text) call (typically from the @Prompt method) encodes them
        // onto the outbound model request. No-op when the frame was plain text.
        if (!multiModal.parts().isEmpty()) {
            session.setPendingInputParts(multiModal.parts());
        }

        // Propagate endpoint-scoped cache / retry policies from @AiEndpoint.
        if (cachePolicy != null) {
            session.setCachePolicy(cachePolicy);
        }
        if (responseCache != null) {
            session.setResponseCache(responseCache, responseCacheTtl);
        }
        if (endpointRetryPolicy != null) {
            session.setRetryPolicy(endpointRetryPolicy);
        }
        if (structuredOutputRetries > 0) {
            session.setStructuredOutputRetries(structuredOutputRetries);
        }
        if (maxToolsPerRequest > 0) {
            session.setMaxToolsPerRequest(maxToolsPerRequest);
        }
        if (lineageAgentId != null) {
            session.setLineageAgentId(lineageAgentId);
        }
        if (ragRetrieval != null) {
            session.setRagRetrieval(ragRetrieval);
        }
        var routing = intentRouting;
        if (routing != null) {
            session.setIntentRouting(routing);
        }

        // Publish the handler's injectables map (AgentFleet, AgentIdentity,
        // AgentState, ...) onto the session so @AiTool methods can declare
        // these types as parameters — no ThreadLocal shim required.
        // Include the live AtmosphereResource so tools can reach request
        // attributes (user id, session id) without a separate accessor.
        var codeExec = org.atmosphere.ai.code.CodeExecSupport.shared();
        boolean codeExecEnabled = codeExec.isEnabled();
        if (!injectables.isEmpty() || resource != null || codeExecEnabled) {
            var toolScope = new java.util.LinkedHashMap<Class<?>, Object>(injectables);
            if (resource != null) {
                toolScope.putIfAbsent(AtmosphereResource.class, run);
            }
            // A resumed run's tools keep the conversation of its first drive:
            // the plans and files they persisted before the crash.
            if (conversationId != null && !conversationId.isBlank()) {
                toolScope.put(org.atmosphere.ai.tool.ToolScopes.ConversationScope.class,
                        new org.atmosphere.ai.tool.ToolScopes.ConversationScope(conversationId));
            }
            // Provision a lazy, session-scoped sandbox for the code_exec tool and
            // bind its teardown to this session's terminal path (Invariants #1/#2).
            // No container is started unless the model actually calls code_exec.
            if (codeExecEnabled) {
                var sandbox = codeExec.install(session, session.sessionId());
                if (sandbox != null) {
                    toolScope.put(org.atmosphere.ai.code.CodeSandbox.class, sandbox);
                }
            }
            // Harness FILESYSTEM: the processor registered a per-agent
            // provider (the conversation id is unknown at registration time);
            // scope it here so built-in file tools and user @AiTool methods
            // declaring AgentFileSystem both receive the store rooted at
            // files/{conversationId}/ — the same conversation identity the
            // turn's request names (a resumed run's first drive's, else the
            // ai.conversationId attribute, else the resource uuid). Non-fatal
            // on failure: the tools then report
            // "no agent filesystem is bound" instead of breaking dispatch.
            if (injectables.get(org.atmosphere.ai.fs.AgentFileSystemProvider.class)
                    instanceof org.atmosphere.ai.fs.AgentFileSystemProvider fsProvider) {
                try {
                    toolScope.putIfAbsent(org.atmosphere.ai.fs.AgentFileSystem.class,
                            fsProvider.forConversation(conversationId != null && !conversationId.isBlank()
                                    ? conversationId : conversationId(run)));
                } catch (RuntimeException e) {
                    logger.warn("Agent filesystem not scoped for resource {}: {}",
                            resource.uuid(), e.getMessage());
                }
            }
            // The built-in ask_human tool asks through this turn's desk.
            org.atmosphere.ai.human.AskHumanTool.bindTurn(toolScope, session);
            session.setInjectables(toolScope);
        }

        // Set pre-stream hook so journal cards emit before LLM starts
        if (injectables.get(PostPromptHook.class) instanceof PostPromptHook hook) {
            session.setPreStreamHook(hook);
        }
    }

    /**
     * The {@code @Prompt} method returned: the run ends with its session. A
     * session that already sent its terminal frame ends the run now, as
     * before. One still open — the method returned leaving the reply to a
     * model call streaming on a thread of its own, or to the callbacks of an
     * asynchronous client — keeps the run going, live in the registry, until
     * the session's own terminal frame: its replay records the frames the
     * session still sends and ends with the one it ends with, and the run's
     * prompter keeps its reattach grace meanwhile. The prompter gone for good
     * (a leave, an expired grace), an operator's cancel or the idle sweep of
     * the session — idle, or open past the session TTL after this return —
     * ends it with the {@code cancelled} frame
     * ({@link AiStreamingSession#promptReturnedOpen()}), so the run never
     * outlives its prompter, nor that lifetime; so does this endpoint's
     * {@link #destroy()}. Such runs are capped per
     * registry ({@link org.atmosphere.ai.resume.RunRegistry#keepOpenAfterPrompt}):
     * past the cap the run ends at this return, as {@code complete}, its
     * session left to its own terminal frame or the idle sweep.
     *
     * @return {@code true} when the run was left open, to end with its session
     */
    private boolean endRunWithItsSession(AiStreamingSession session,
                                                org.atmosphere.ai.resume.RunEventReplayBuffer replay,
                                                org.atmosphere.ai.ExecutionHandle.Settable run,
                                                org.atmosphere.ai.resume.RunRegistry registry,
                                                org.atmosphere.ai.resume.AgentResumeHandle handle) {
        var leftOpen = !replay.isTerminated();
        if (leftOpen && replay.handedOffTo() != null) {
            // The method handed the turn off to another agent's run, which
            // answers it and ends it: this run's own work is done. It ends now,
            // writing nothing to the client, and stays replayable for the
            // registry TTL, so a client reattaching by its id still follows the
            // turn to the target's run.
            session.endHandedOffTurn();
            run.complete();
            return false;
        }
        if (leftOpen && !registry.keepOpenAfterPrompt(handle)) {
            // Past the cap the run ends now, as complete: the registry records it in the replay.
            run.complete();
            return false;
        }
        if (leftOpen) {
            // The endpoint's destroy ends the run while it goes on.
            leftOpenSessions.add(session);
            replay.whenTerminated().whenComplete((end, failure) -> leftOpenSessions.remove(session));
            session.promptReturnedOpen();
            if (destroyed) {
                // Destroyed meanwhile: its walk of the left-open runs may have missed this one.
                endRunOnDestroy(session);
            }
        }
        // The replay holds the run's end by then, so the run's end records nothing more.
        replay.whenTerminated().thenRun(run::complete);
        return leftOpen;
    }

    /**
     * End a run this endpoint started — left open after its {@code @Prompt}
     * returned, or waiting out a reattach grace — because the endpoint is
     * destroyed: with the {@code cancelled} frame of
     * {@link org.atmosphere.ai.RunCancelledException.Reason#OPERATOR} — the
     * host tearing the endpoint down — which also frees the place of a
     * left-open run under the run registry's cap.
     */
    private static void endRunOnDestroy(AiStreamingSession session) {
        try {
            session.cancelInflight(org.atmosphere.ai.RunCancelledException.Reason.OPERATOR);
        } catch (RuntimeException e) {
            logger.warn("Could not end the left-open run of session {} on destroy: {}",
                    session.sessionId(), e.toString(), e);
        }
    }

    /**
     * Record the {@code @Prompt} input of a durable run before its body
     * dispatches ({@link org.atmosphere.ai.resume.EffectKind#PROMPT_INPUT}).
     * A multi-modal prompt is not recorded: its parts are not journaled, and a
     * body invoked again with its text alone would not be the same turn.
     */
    private void recordPromptInput(org.atmosphere.ai.resume.DurableRunSpine spine,
                                   org.atmosphere.ai.resume.DurableRunContext context,
                                   String promptText, org.atmosphere.ai.MultiModalInput.Decoded multiModal,
                                   AtmosphereResource run, String runUserId, String model) {
        if (!multiModal.parts().isEmpty()) {
            logger.debug("Durable run {}: multi-modal prompt, no prompt seed recorded", context.runId());
            return;
        }
        var toolNames = toolRegistry != null
                ? toolRegistry.allTools().stream()
                        .map(org.atmosphere.ai.tool.ToolDefinition::name)
                        .sorted()
                        .toArray(String[]::new)
                : new String[0];
        var owner = connectionOwner(run);
        var memoryOwner = owner == null ? null : owner.digest() == null ? "" : owner.digest();
        spine.recordPromptInput(context, new org.atmosphere.ai.resume.EffectRecord.PromptSeed(
                promptText, run.uuid(), conversationId(run), runUserId, pathTemplate, model,
                org.atmosphere.ai.resume.EffectKeys.sha256Hex(toolNames), memoryOwner));
    }

    /** How long the watchdog waits for the thread of a parked run to unwind, before and after interrupting it. */
    static final Duration PARK_UNWIND_WAIT = Duration.ofSeconds(5);

    /**
     * End the drive of a run that parked on a human's question, once: from
     * its {@code @Prompt} thread as it unwinds, or from the watchdog when a
     * body that swallowed the park keeps that thread busy. The run's scope
     * leaves its session, the drive's lease is given back without finishing
     * the run, and the run is parked in its application's
     * {@link org.atmosphere.ai.resume.ParkedRuns}. Its registration stays, its
     * handle not done and its buffer open: a client reattaching by its id finds
     * it, and a crash-resume does not take it for a crashed run.
     */
    private void finishParkedDrive(org.atmosphere.ai.resume.ParkTicket ticket, TurnDurability durability,
                                   AiStreamingSession session, org.atmosphere.ai.resume.DurableRunContext context,
                                   AtmosphereResource resource, ParkedTurn turn) {
        ticket.finishOnce(() -> {
            var runId = ticket.runId();
            session.removeInjectable(org.atmosphere.ai.resume.DurableRunContext.class);
            // Kept before the run reads as parked: its wake goes on with this turn.
            parkedTurns.put(runId, turn);
            turn.handle().replayBuffer().parkedOn(ticket.requestId());
            try {
                durability.park(context);
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: the lease of its parked drive could not be given back ({}); it "
                        + "lapses", runId, e.toString(), e);
            }
            var runs = durableRuns(resource);
            if (runs.isPresent() && runs.get().parkedRuns().parked(runId)) {
                // Its question ended while it parked: it wakes now.
                logger.debug("Durable run {}: its question ended while it parked; woken", runId);
                runs.get().parkWakes().wake(runId);
            } else if (runs.isEmpty() || !runs.get().parkedRuns().holds(runId)) {
                // Nothing holds the run here any more (its application shut down meanwhile).
                parkedTurns.remove(runId, turn);
            }
            logger.debug("Durable run {}: parked drive ended, lease given back", runId);
        });
    }

    /** Whose the conversation of {@code turn}, which parks, is; {@code null} for nobody's. */
    private static String parkedMemoryOwner(TurnStart turn) {
        if (turn.detached()) {
            return turn.memoryOwner();
        }
        var owner = connectionOwner(turn.run());
        return owner != null ? owner.digest() : null;
    }

    /**
     * What a parked run's request held that its later drives read, with no
     * connection behind it: the attributes of the run's view that are plain
     * values (text, numbers, flags), never the caller's roles
     * ({@code ai.userRoles}), which a drive with no caller does not replay,
     * so a role check in it fails closed.
     */
    private static java.util.Map<String, Object> parkedAttributes(AtmosphereResource run) {
        var kept = new java.util.HashMap<String, Object>();
        try {
            var request = run != null ? run.getRequest() : null;
            if (request != null) {
                for (var names = request.getAttributeNames(); names.hasMoreElements(); ) {
                    var name = names.nextElement();
                    var value = request.getAttribute(name);
                    if (!"ai.userRoles".equals(name) && (value instanceof String || value instanceof Number
                            || value instanceof Boolean)) {
                        kept.put(name, value);
                    }
                }
            }
        } catch (RuntimeException e) {
            logger.debug("The request of a parked run could not be read", e);
        }
        return java.util.Map.copyOf(kept);
    }

    /**
     * The watchdog of a run whose turn outlived its timeout: when the run is
     * parking or parked, its thread is given time to unwind, then interrupted,
     * then the park is finished here should a body that swallowed it keep the
     * thread busy (the latch keeps that thread from reaching the run). The
     * run's buffer gets no frame: it is not over.
     *
     * @return whether the run was parking or parked, so the timeout does not apply
     */
    private boolean watchParkedDrive(Thread promptThread, String runId,
                                     java.util.concurrent.atomic.AtomicReference<
                                             java.util.Optional<org.atmosphere.ai.resume.DurableRunContext>> scope,
                                     TurnDurability durability, AiStreamingSession session,
                                     AtmosphereResource resource, ParkedTurn turn) throws InterruptedException {
        var parkedRuns = durableRuns(resource).map(org.atmosphere.ai.resume.DurableRuns::parkedRuns);
        var state = parkedRuns.flatMap(p -> p.state(runId));
        if (state.isEmpty() || (state.get() != org.atmosphere.ai.resume.ParkedRuns.State.PARKING
                && state.get() != org.atmosphere.ai.resume.ParkedRuns.State.PARKED)) {
            return false;
        }
        if (!promptThread.join(PARK_UNWIND_WAIT)) {
            promptThread.interrupt();
            promptThread.join(PARK_UNWIND_WAIT);
        }
        var context = scope.get();
        var ticket = context.flatMap(org.atmosphere.ai.resume.DurableRunContext::parkTicket);
        if (ticket.isEmpty()) {
            // It did not park after all (its question waits live): the timeout applies,
            // unless the thread ended meanwhile.
            return !promptThread.isAlive();
        }
        if (promptThread.isAlive()) {
            logger.error("Durable run {}: its @Prompt body ignored the park and still runs; its drive is ended "
                    + "here, what the body does is dropped", runId);
            finishParkedDrive(ticket.get(), durability, session, context.get(), resource, turn);
        }
        return true;
    }

    /**
     * Complete the durable drive of a run left open at its real end. Runs on
     * the thread that ended the run: a failure is logged, not thrown into it.
     */
    private static void completeDurableDrive(TurnDurability durability,
                                             AiStreamingSession session,
                                             org.atmosphere.ai.resume.DurableRunContext context,
                                             boolean success) {
        try {
            // The run is over: nothing after its end journals into it.
            session.removeInjectable(org.atmosphere.ai.resume.DurableRunContext.class);
            durability.end(context, success);
        } catch (RuntimeException e) {
            logger.warn("Could not complete the durable drive of run {}: {}", context.runId(), e.toString(), e);
        }
    }

    /**
     * Framework-scoped FactResolver resolution. Same template as
     * {@code CoordinatorProcessor.resolveJournal} /
     * {@code BroadcasterFactory.lookup} — the resolver is tied to the
     * {@link org.atmosphere.cpr.AtmosphereFramework} instance through its
     * properties map, not a process-wide static, so multi-framework JVMs
     * and tests stay isolated.
     */
    private org.atmosphere.ai.facts.FactResolver resolveFactResolver(AtmosphereResource resource) {
        // 1. Framework-property bridge (Spring/Quarkus/CDI auto-config writes here).
        if (resource != null && resource.getAtmosphereConfig() != null) {
            var bridged = resource.getAtmosphereConfig().properties()
                    .get(org.atmosphere.ai.facts.FactResolver.FACT_RESOLVER_PROPERTY);
            if (bridged instanceof org.atmosphere.ai.facts.FactResolver fr) {
                return fr;
            }
        }
        // 2. ServiceLoader — plain servlet / embedded / Quarkus native deployments.
        try {
            var loaded = java.util.ServiceLoader.load(org.atmosphere.ai.facts.FactResolver.class)
                    .findFirst();
            if (loaded.isPresent()) {
                return loaded.get();
            }
        } catch (java.util.ServiceConfigurationError | RuntimeException e) {
            logger.debug("FactResolver ServiceLoader lookup failed: {}", e.getMessage());
        }
        // 3. Legacy process-wide holder — kept for tests that install per-test
        //    resolvers and for libraries that set a resolver before any framework
        //    instance exists. New code should use the framework-property bridge.
        var held = org.atmosphere.ai.facts.FactResolverHolder.get();
        if (held != null) {
            return held;
        }
        // 4. Zero-dep default.
        return new org.atmosphere.ai.facts.DefaultFactResolver();
    }

    /**
     * Snapshot {@code business.*} request attributes into a map the VT
     * dispatch below re-applies onto its own SLF4J MDC. Returning a
     * snapshot (instead of mutating MDC directly) avoids the
     * servlet-thread-vs-VT mismatch: MDC is thread-local, so calls made
     * on the servlet thread would never reach the VT's log records.
     *
     * <p>Keys are the {@link org.atmosphere.ai.business.BusinessMetadata}
     * constants; unknown event-kind strings are normalized via
     * {@link org.atmosphere.ai.business.BusinessMetadata.EventKind#fromWire(String)}
     * so downstream consumers see a canonical value.</p>
     */
    private java.util.Map<String, String> snapshotBusinessMdc(AtmosphereResource resource) {
        if (resource == null || resource.getRequest() == null) {
            return java.util.Map.of();
        }
        var req = resource.getRequest();
        var snapshot = new java.util.LinkedHashMap<String, String>();
        for (var key : java.util.List.of(
                org.atmosphere.ai.business.BusinessMetadata.TENANT_ID,
                org.atmosphere.ai.business.BusinessMetadata.CUSTOMER_ID,
                org.atmosphere.ai.business.BusinessMetadata.CUSTOMER_SEGMENT,
                org.atmosphere.ai.business.BusinessMetadata.SESSION_ID,
                org.atmosphere.ai.business.BusinessMetadata.SESSION_CURRENCY,
                org.atmosphere.ai.business.BusinessMetadata.EVENT_SUBJECT)) {
            if (req.getAttribute(key) instanceof String s && !s.isBlank()) {
                snapshot.put(key, s);
            }
        }
        if (req.getAttribute(org.atmosphere.ai.business.BusinessMetadata.EVENT_KIND)
                instanceof String kind && !kind.isBlank()) {
            // Normalize through the enum so OTHER is emitted on unknown wire
            // strings rather than leaking whatever free-form value came in.
            snapshot.put(org.atmosphere.ai.business.BusinessMetadata.EVENT_KIND,
                    org.atmosphere.ai.business.BusinessMetadata.EventKind.fromWire(kind).wireName());
        }
        return snapshot;
    }

    /**
     * Resolve the live {@link org.atmosphere.ai.facts.FactResolver} and append
     * its output as a {@code facts} block to the END of the base system prompt
     * (cache-prefix contract — see
     * {@link org.atmosphere.ai.facts.FactResolver.FactBundle#appendToSystemPrompt(String)}:
     * volatile facts at the front would change the first tokens of every
     * request and defeat provider prompt-prefix caches framework-wide).
     * Framework-scoped resolution mirrors {@code CoordinatorProcessor.resolveJournal}
     * — check {@code framework.properties()}, then {@link java.util.ServiceLoader},
     * then {@link org.atmosphere.ai.facts.FactResolverHolder} (legacy), then
     * {@link org.atmosphere.ai.facts.DefaultFactResolver}. Returns the
     * original prompt unchanged when the bundle is empty so this never
     * regresses the text path when the feature is not in use.
     */
    private String appendResolvedFacts(String basePrompt, AtmosphereResource resource) {
        var resolver = resolveFactResolver(resource);
        if (resolver == null) {
            return basePrompt != null ? basePrompt : "";
        }
        String userId = null;
        if (resource != null && resource.getRequest() != null) {
            var att = resource.getRequest().getAttribute("ai.userId");
            if (att instanceof String s && !s.isBlank()) {
                userId = s;
            }
        }
        // Derive agentId from the endpoint path template — "/atmosphere/agent/{name}"
        // for @Agent-registered endpoints. Null when the handler is a plain
        // @AiEndpoint at a custom path, in which case downstream resolvers
        // treat the request as agent-unscoped.
        String agentId = null;
        if (pathTemplate != null && pathTemplate.startsWith("/atmosphere/agent/")) {
            var rest = pathTemplate.substring("/atmosphere/agent/".length());
            var slash = rest.indexOf('/');
            agentId = slash < 0 ? rest : rest.substring(0, slash);
            if (agentId.isBlank()) {
                agentId = null;
            }
        }
        var req = new org.atmosphere.ai.facts.FactResolver.FactRequest(
                userId, resource != null ? resource.uuid() : null,
                agentId,
                java.util.Set.of(
                        org.atmosphere.ai.facts.FactKeys.TIME_NOW,
                        org.atmosphere.ai.facts.FactKeys.TIME_TIMEZONE,
                        org.atmosphere.ai.facts.FactKeys.USER_ID));
        org.atmosphere.ai.facts.FactResolver.FactBundle bundle;
        try {
            bundle = resolver.resolve(req);
        } catch (RuntimeException e) {
            logger.warn("FactResolver {} failed; proceeding without facts: {}",
                    resolver.getClass().getName(), e.getMessage());
            return basePrompt != null ? basePrompt : "";
        }
        if (bundle == null || bundle.facts().isEmpty()) {
            return basePrompt != null ? basePrompt : "";
        }
        return bundle.appendToSystemPrompt(basePrompt);
    }

    private void handleDisconnect(AtmosphereResource resource, AtmosphereResourceEvent event,
                                   String logMessage) {
        // The close thread and a broadcast in flight can both deliver the
        // cancelled event (the broadcast passed the broadcaster's validity
        // check just before the cancel), and the broadcast may arrive after
        // destroy() stripped the resource: the claim lives on the event, so
        // the disconnect runs once per resource either way (Invariant #2).
        if (event instanceof AtmosphereResourceEventImpl impl && impl.getAndSetDisconnectDispatched()) {
            logger.trace("Disconnect already dispatched for {}", impl.uuid());
            return;
        }
        try {
            disconnect(resource, event, logMessage);
        } finally {
            // The close waits on this before it tears the resource down.
            if (event instanceof AtmosphereResourceEventImpl impl) {
                impl.disconnectDispatchDone();
            }
        }
    }

    private void disconnect(AtmosphereResource resource, AtmosphereResourceEvent event,
                            String logMessage) {
        // Tomcat can fire the async error/cancel listener with a recycled request
        // after the async context has been torn down. When that happens the
        // AtmosphereResourceEvent has already been stripped of its resource and
        // the event.getResource() we threaded through is null — but the event
        // still carries the UUID it was created with, so the memory, session
        // and tape state keyed by that UUID stays reclaimable (Invariant #3).
        // The request attributes are gone with the recycled request, so the
        // interceptor callback sees a null userId on this path.
        if (resource == null) {
            var uuid = event instanceof AtmosphereResourceEventImpl impl ? impl.uuid() : null;
            if (uuid == null) {
                logger.debug("handleDisconnect invoked after resource recycled with no uuid — skipping "
                        + "memory/session cleanup (event.isClosedByClient={}, isCancelled={})",
                        event.isClosedByClient(), event.isCancelled());
            } else {
                logger.debug("handleDisconnect invoked after resource recycled — reclaiming session "
                        + "state for uuid {} (event.isClosedByClient={}, isCancelled={})",
                        uuid, event.isClosedByClient(), event.isCancelled());
                if (!replacedUnderItsId(null, event, uuid)) {
                    // Its transport is gone with it: it may have long-polled.
                    cleanupDisconnected(recallRunOwner(uuid), uuid, memoryOfHolder(uuid),
                            org.atmosphere.ai.resume.RunDisconnectGrace.isTransportLoss(event), true);
                }
                releaseHoldIfUnused(uuid);
            }
            lifecycle.onDisconnect(target, event);
            return;
        }
        if (closeMessageOfAnotherIdentity(resource)) {
            // Not logged with the id: it is another user's.
            logger.debug("Close message to {} ignored: it names a tracking id held by another identity",
                    pathTemplate);
            return;
        }
        if (closeMessageForAnIdInUseElsewhere(resource)) {
            logger.debug("Close message to {} ignored: it names a tracking id in use at another endpoint",
                    pathTemplate);
            return;
        }
        if (!replacedUnderItsId(resource, event, resource.uuid())) {
            if (org.atmosphere.ai.resume.RunDisconnectGrace.isTransportLoss(event)) {
                keepRoomCacheFor(resource);
            }
            var ownerAtDisconnect = disconnectUserId(resource);
            if (ownerAtDisconnect == null) {
                ownerAtDisconnect = recallRunOwner(resource.uuid());
            }
            cleanupDisconnected(ownerAtDisconnect, resource.uuid(), memoryOfDeparted(resource),
                    org.atmosphere.ai.resume.RunDisconnectGrace.isTransportLoss(event),
                    resource.transport() == AtmosphereResource.TRANSPORT.LONG_POLLING);
        }
        releaseHoldIfUnused(resource.uuid());
        lifecycle.onDisconnect(target, event);
        logger.info(logMessage, resource.uuid());
    }

    /**
     * Whether {@code resource} is a close message, not a connection opened
     * here, that names a tracking id another identity holds. With no
     * connection suspended under the id (a long-polling client between two
     * polls) the close message is itself the departing resource, and what it
     * would release is that identity's. An id nobody holds here is that of
     * the owner stored with its conversation, if any; when that cannot be read
     * nothing is released.
     */
    private boolean closeMessageOfAnotherIdentity(AtmosphereResource resource) {
        var claim = trackingIdOwners.get(resource.uuid());
        if (claim == null && (memory == null || !memory.storesOwners())) {
            return false;
        }
        try {
            var request = resource.getRequest();
            if (request == null
                    || request.getAttribute(ENDPOINT_HANDLER_ATTRIBUTE) != null
                    || !isCloseMessage(request)) {
                return false;
            }
            if (claim != null) {
                return !sameIdentity(claim.owner(), request);
            }
            var identity = requestIdentity(request);
            var stored = storedConversation(resource.uuid(), identity);
            return !stored.readable()
                    || stored.owner() != null && !stored.owner().equals(ownerDigest(identity));
        } catch (RuntimeException e) {
            // A recycled request is a connection's, not a close message being served.
            logger.trace("Could not read a departing request", e);
            return false;
        }
    }

    /**
     * Whether {@code resource} is a close message, not a connection opened
     * here, that names a tracking id in use at another endpoint of the
     * application. What a departure releases is keyed by the id alone:
     * released here, it would be the other endpoint's client that loses its
     * sessions and its conversation. An id no other endpoint is using is
     * released as before.
     */
    private boolean closeMessageForAnIdInUseElsewhere(AtmosphereResource resource) {
        try {
            var request = resource.getRequest();
            if (request == null || request.getAttribute(ENDPOINT_HANDLER_ATTRIBUTE) != null
                    || !isCloseMessage(request)) {
                return false;
            }
            var config = resource.getAtmosphereConfig() != null ? resource.getAtmosphereConfig() : durableConfig;
            return ApplicationEndpoints.of(config).map(all -> all.heldByAnother(resource.uuid(), this))
                    .orElse(false);
        } catch (RuntimeException e) {
            // A recycled request is a connection's, not a close message being served.
            logger.trace("Could not read a departing request", e);
            return false;
        }
    }

    /**
     * Whether this endpoint keeps anything under the tracking id {@code uuid}:
     * a connection, an owner, a long-polling client between two polls, a run
     * started under it that goes on, or a conversation kept for a run or a
     * reconnect.
     */
    boolean usesTrackingId(String uuid) {
        return uuid != null && (trackingIdOwners.containsKey(uuid) || liveConnections.containsKey(uuid)
                || keptMemory.contains(uuid) || deferredReleases.containsKey(uuid)
                || longPollingClients.tracks(uuid) || AiStreamingSession.resourceHasActiveSessions(uuid));
    }

    /** The application's endpoints this one joined, from its first connection until {@link #destroy()}. */
    private volatile ApplicationEndpoints joinedEndpoints;

    /**
     * Join the endpoints of the application, which decides the endpoint each
     * tracking id is in use at.
     *
     * @return the application's endpoints, or {@code null} for a handler used
     *         with no application, which decides for itself alone
     */
    private ApplicationEndpoints joinApplication(AtmosphereConfig config) {
        var joined = joinedEndpoints;
        if (joined == null && !destroyed && config != null) {
            joined = ApplicationEndpoints.of(config).orElse(null);
            if (joined != null) {
                joined.add(this);
                joinedEndpoints = joined;
                if (destroyed) {
                    // Destroyed meanwhile: destroy() may have found nothing to leave.
                    joined.remove(this);
                }
            }
        }
        return joined;
    }

    /**
     * This endpoint may keep nothing under {@code uuid} any more: when so,
     * the id is free for another endpoint of the application.
     */
    private void releaseHoldIfUnused(String uuid) {
        var joined = joinedEndpoints;
        if (joined != null && uuid != null) {
            joined.release(uuid, this);
        }
    }

    /**
     * Whether the departing connection was replaced by another one live under
     * the same tracking id. The live connection carries the conversation on:
     * the memory, tape, run ownership, in-flight runs, parked replies and
     * prompt routing keyed by the id are its own, so the replaced connection's
     * departure reclaims none of it, and its interceptors are told when the
     * live connection goes. Otherwise the departing connection stops being
     * tracked.
     *
     * @param resource the departing connection, or {@code null} when it was
     *                 recycled and only its {@code event} is left
     */
    private boolean replacedUnderItsId(AtmosphereResource resource, AtmosphereResourceEvent event, String uuid) {
        var replaced = new java.util.concurrent.atomic.AtomicBoolean();
        liveConnections.computeIfPresent(uuid, (id, live) -> {
            var departing = resource != null ? live == resource : live.getAtmosphereResourceEvent() == event;
            if (departing || live.isCancelled()) {
                // A cancelled one is gone too, whether or not its departure has run yet.
                return null;
            }
            replaced.set(true);
            return live;
        });
        if (!replaced.get()) {
            // Idle from this departure, not from when the connection opened.
            var now = System.nanoTime();
            trackingIdOwners.computeIfPresent(uuid, (id, held) -> held.seen(now));
        }
        if (replaced.get()) {
            logger.debug("Connection {} left after another connection replaced it under the same tracking id; "
                    + "its state stays with the live connection", uuid);
        }
        return replaced.get();
    }

    /**
     * A member of a {@code broadcastReply} room lost its connection: the room's
     * {@link org.atmosphere.cpr.BroadcasterCache} keeps what the room broadcasts
     * from now on for its tracking id ({@code cacheCandidate}), for the cache's
     * client idle time, so a member that comes back under it is written the
     * turns it missed. A cache remembers a client only from its last connect
     * ({@code UUIDBroadcasterCache} forgets one idle that long, whether or not
     * it is still connected), so a member that sat in the room past the idle
     * time before its connection dropped was no longer kept anything. A
     * long-polling member is the long-polling room's
     * ({@link LongPollingRoomReplies}); a room without a cache keeps nothing.
     */
    private void keepRoomCacheFor(AtmosphereResource resource) {
        if (!broadcastReply) {
            return;
        }
        try {
            var request = resource.getRequest();
            if (request == null || !(request.getAttribute(ROOM_BROADCASTER_ATTRIBUTE) instanceof Broadcaster room)
                    || room.isDestroyed()) {
                return;
            }
            var cache = room.getBroadcasterConfig().getBroadcasterCache();
            if (cache != null) {
                cache.cacheCandidate(room.getID(), resource.uuid());
            }
        } catch (RuntimeException e) {
            logger.trace("Unable to keep the room's cache for {}", resource.uuid(), e);
        }
    }

    /**
     * The {@code ai.userId} request attribute, or null when the request is
     * already gone. A resource whose request has been recycled must not NPE
     * the disconnect path.
     */
    private static String disconnectUserId(AtmosphereResource resource) {
        try {
            var request = resource.getRequest();
            if (request == null) {
                return null;
            }
            var userId = request.getAttribute("ai.userId");
            return userId != null ? userId.toString() : null;
        } catch (RuntimeException e) {
            logger.trace("unable to resolve ai.userId on disconnect", e);
            return null;
        }
    }

    /**
     * Reclaim every piece of per-connection state keyed by the resource UUID.
     * Shared by the normal disconnect path and the recycled-resource path so
     * both reclaim identically (Invariant #7). Interceptors are notified
     * BEFORE memory is cleared so they can extract facts from history.
     *
     * <p>A connection lost rather than closed on purpose grants its
     * reattachable runs the reattach grace ({@link AiConfig#resolveReattachGrace()}):
     * they keep going, and the conversation memory and tape state of the
     * connection are released when the last of them ends — a run completing
     * within the grace would otherwise record its turn after the release. A
     * connection back under the same tracking id by then owns that state, and
     * it is released when that connection goes instead.</p>
     *
     * @param departed    the memory as the departing connection uses it
     * @param longPolling whether the departing connection long-polled, or may have
     *                    (its transport is unknown): only such a client holds replay
     *                    positions in runs, which a departure for good frees
     */
    private void cleanupDisconnected(String userIdStr, String uuid, AiConversationMemory departed,
                                     boolean transportLoss, boolean longPolling) {
        // A closed or cancelled connection does not poll again: until a connection
        // of its id is suspended again, a prompt naming the id is refused at once
        // instead of waiting for it.
        repollGate.connectionGone(uuid);
        // Sent between two polls, a close message ends no poll the client is watched by.
        longPollingClients.gone(uuid);
        var claim = trackingIdOwners.get(uuid);
        if ((claim == null || !claim.told()) && notifyInterceptorsOnDisconnect(userIdStr, uuid, departed)) {
            trackingIdOwners.computeIfPresent(uuid, (id, held) ->
                    held.admitting() > 0 || liveConnections.containsKey(uuid) ? held
                            : new TrackingIdClaim(held.owner(), 0, held.seenNanos(), held.expiring(), true));
        }
        forgetRunOwner(uuid);
        DefaultStreamingSession.cleanupResource(uuid);
        // After the sessions are closed, so none of them parks a reply for the
        // departed client once its parked one is dropped.
        // A client that left on purpose is gone for good: its runs forget its
        // replay positions too. One that lost its connection may poll again
        // under the id, and is then handed what it missed and nothing more.
        // Only a long-polling client is remembered by runs (its polls and replies
        // are what record a replay position), so only its departure walks them.
        LongPollingReplies.discard(uuid, !transportLoss, longPolling);
        // Cancels every model call still in flight on the connection — at once
        // for a client that left, after the reattach grace for one whose
        // connection was lost; a call it cuts short ends in a cancelled frame,
        // not complete.
        var grace = transportLoss ? environment().resolveReattachGrace() : Duration.ZERO;
        var detached = AiStreamingSession.removeAllForResource(uuid, grace);
        // Each run is looked up where it was registered: this endpoint's session
        // of the run knows its registry; a connection has no resource left here.
        var fallback = runRegistry(null);
        var ends = detached.stream()
                .map(runId -> {
                    var started = startedRuns.get(runId);
                    return (started != null ? started.runRegistry() : fallback).lookup(runId);
                })
                .flatMap(java.util.Optional::stream)
                .map(run -> run.executionHandle().whenDone())
                .toList();
        // Runs an earlier loss of this id detached may still be going too: the
        // connection that came back under it is gone now, so the state waits for
        // the last of them either way.
        var deferred = deferredReleases.compute(uuid, (id, pending) -> pending == null && ends.isEmpty()
                ? null
                : new DeferredRelease((pending != null ? pending.runs() : 0) + ends.size(), false));
        if (deferred == null) {
            releaseConnectionState(uuid, departed);
            return;
        }
        for (var end : ends) {
            end.whenComplete((ignored, failure) -> detachedRunEnded(uuid));
        }
    }

    /**
     * A run a lost connection's state waited for ended: the last one releases
     * that state, unless a connection came back under the id and owns it now.
     */
    private void detachedRunEnded(String uuid) {
        var release = new java.util.concurrent.atomic.AtomicBoolean();
        deferredReleases.computeIfPresent(uuid, (id, pending) -> {
            if (pending.runs() > 1) {
                return new DeferredRelease(pending.runs() - 1, pending.back());
            }
            release.set(!pending.back());
            return null;
        });
        if (release.get()) {
            releaseConnectionState(uuid, memoryOfHolder(uuid));
        }
    }

    /**
     * Whether a run held parked here, other than {@code except} and than the
     * runs whose drive ended already, goes on with the conversation memory
     * {@code memoryKey}. Called under {@link #keptMemoryLock}.
     */
    private boolean parkedRunGoesOnWith(String memoryKey, String except) {
        return durableRuns(null).map(runs -> runs.parkedRuns().list().stream()
                .anyMatch(run -> memoryKey.equals(run.memoryKey()) && !run.runId().equals(except)
                        && !endedParkedRuns.contains(run.runId())))
                .orElse(false);
    }

    /**
     * Release the conversation memory, as {@code departed} uses it, and the
     * tape state of a connection that went away.
     */
    private void releaseConnectionState(String uuid, AiConversationMemory departed) {
        if (memory != null) {
            // A run parked on a question keeps the conversation it will go on
            // with; its memory is cleared when the last such run ends, or when
            // a connection back under the id by then leaves.
            boolean kept;
            synchronized (keptMemoryLock) {
                kept = parkedRunGoesOnWith(uuid, null);
                if (kept) {
                    keptMemory.add(uuid);
                }
            }
            if (kept) {
                logger.debug("Conversation memory of {} kept: a parked run of it goes on with it", uuid);
            } else {
                try {
                    departed.clear(uuid);
                    releaseTrackingId(uuid);
                } catch (RuntimeException e) {
                    var claim = trackingIdOwners.get(uuid);
                    if (claim != null && claim.expiring()) {
                        // The expiry keeps the claim, and tries again.
                        throw e;
                    }
                    // The departure goes on; the id stays its owner's until it expires, which tries again.
                    logger.warn("Conversation memory {} could not be cleared ({})", uuid, e.toString());
                }
            }
        } else {
            releaseTrackingId(uuid);
        }
        // Session tape: cancel-mark every open taped run of this resource.
        // atmosphere.js reconnects under the uuid it holds, so this runs only
        // once no connection of the uuid is back (see cleanupDisconnected). The
        // writer drains already-queued steps before CANCELLED lands. No-op
        // when nothing is installed.
        org.atmosphere.ai.tape.TapeSupport.resourceDisconnected(uuid);
    }

    /** The history of a connection that departed; none when it cannot be read. */
    private List<org.atmosphere.ai.llm.ChatMessage> departedHistory(String conversationId,
                                                                           AiConversationMemory departed) {
        try {
            return departed.getHistory(conversationId);
        } catch (RuntimeException e) {
            logger.warn("Conversation memory {} could not be read ({})", conversationId, e.toString());
            return List.of();
        }
    }

    /**
     * Notify interceptors of disconnect BEFORE memory is cleared so they can
     * extract facts from conversation history.
     *
     * @return whether they were given a history. An empty one may be one the
     *         store could not read, and most stores do not tell: when the
     *         release is tried again, they are told again
     */
    private boolean notifyInterceptorsOnDisconnect(String userIdStr, String conversationId,
                                                   AiConversationMemory departed) {
        if (interceptors.isEmpty()) {
            return false;
        }
        var history = memory != null
                ? departedHistory(conversationId, departed)
                : List.<org.atmosphere.ai.llm.ChatMessage>of();
        for (var interceptor : interceptors) {
            try {
                interceptor.onDisconnect(userIdStr, conversationId, history);
            } catch (Exception e) {
                logger.error("AiInterceptor.onDisconnect failed: {}",
                        interceptor.getClass().getName(), e);
            }
        }
        return !history.isEmpty();
    }

    /**
     * Framework teardown: end the runs this endpoint left open after their
     * {@code @Prompt} returned (the {@code cancelled} frame {@code operator};
     * no other endpoint's), let go of this endpoint's hold on the shared
     * streaming-session TTL sweeper — which stops once no endpoint holds it,
     * so destroying one endpoint, or another application's in the same JVM,
     * leaves it sweeping for the endpoints still live (Invariant #1) — and
     * cancel the runs it started that wait out a reattach grace (the
     * {@code cancelled} frame {@code operator}), letting go of its hold on the
     * shared grace timer the same way: other endpoints' graces stay armed.
     * The destroy no longer stops the sweeper or the timer unconditionally: a
     * host tearing the whole process down calls
     * {@link StreamingSessionSweeper#shutdown()} and
     * {@link org.atmosphere.ai.resume.RunDisconnectGrace#shutdown()}.
     * Idempotent. Prompts still waiting for
     * their client's next poll are refused at once rather than holding their
     * request threads until the wait runs out.
     */
    @Override
    public void destroy() {
        repollGate.shutdown();
        boolean release;
        synchronized (lifecycleLock) {
            release = sweeperHeld;
            sweeperHeld = false;
            destroyed = true;
        }
        StreamingSessionSweeper.removeTask(trackingIdSweep);
        var joined = joinedEndpoints;
        if (joined != null) {
            joined.remove(this);
        }
        for (var session : List.copyOf(leftOpenSessions)) {
            endRunOnDestroy(session);
        }
        // The runs this endpoint started that wait out a reattach grace are
        // cancelled now, not left to a timer it stops holding; other
        // endpoints' graces stay armed.
        for (var run : List.copyOf(startedRuns.entrySet())) {
            if (org.atmosphere.ai.resume.RunDisconnectGrace.withdraw(run.getKey())) {
                endRunOnDestroy(run.getValue());
            }
        }
        // A run still waiting for a human (HumanDesk) can no longer be answered
        // through this endpoint: its questions are withdrawn, not declined.
        for (var session : List.copyOf(startedRuns.values())) {
            session.withdrawHumanWaits(org.atmosphere.ai.RunCancelledException.Reason.OPERATOR);
        }
        if (release) {
            StreamingSessionSweeper.release();
            org.atmosphere.ai.resume.RunDisconnectGrace.release();
        }
        liveConnections.clear();
        trackingIdOwners.clear();
        synchronized (cacheHolders) {
            cacheHolders.clear();
        }
        var deployedIn = durableConfig;
        if (deployedIn != null) {
            org.atmosphere.ai.resume.DurableRuns.of(deployedIn).removeEndpoint(pathTemplate, runtime);
            org.atmosphere.ai.resume.DurableRuns.of(deployedIn).removeParkDriver(pathTemplate, parkDriver);
        }
        // A run parked here stays parked in its journal, and registered: a client reattaching
        // still finds its question, and the run can still be ended. Its turn is left to the
        // endpoint deployed next at this path, whose wake of the run goes on with it.
        if (deployedIn != null) {
            leaveTurns(deployedIn);
        }
        parkedTurns.clear();
        keptMemory.clear();
        synchronized (keptMemoryLock) {
            endedParkedRuns.clear();
        }
        super.destroy();
    }

    private void invokePrompt(String message, StreamingSession session, AtmosphereResource resource)
            throws InvocationTargetException, IllegalAccessException {
        // Parameter binding and the optional @SandboxTool scope live in
        // PromptMethodInvoker, shared with the A2A / AG-UI bridges so every
        // invocation mode dispatches @Prompt identically (Invariant #7).
        promptInvoker.invoke(message, session, resource, injectables);
    }

    /**
     * The id of the room a {@code broadcastReply} run's reply is broadcast to:
     * the broadcaster of the prompting resource, which its room-broadcast
     * session broadcasts through; {@code "room"} when it cannot be read.
     */
    private static String roomIdOf(AtmosphereResource resource) {
        try {
            var broadcaster = resource.getBroadcaster();
            if (broadcaster != null && broadcaster.getID() != null) {
                return broadcaster.getID();
            }
        } catch (RuntimeException e) {
            logger.trace("Unable to read the broadcaster of {}", resource.uuid(), e);
        }
        return "room";
    }

    /**
     * The conversation identity the harness filesystem scopes by — the same
     * derivation {@code AiStreamingSession.stream} uses for
     * {@code AiRequest.conversationId()}: the {@code ai.conversationId}
     * request attribute wins, else the resource uuid.
     */
    private static String conversationId(AtmosphereResource resource) {
        try {
            var request = resource.getRequest();
            if (request != null
                    && request.getAttribute("ai.conversationId") instanceof String s
                    && !s.isBlank()) {
                return s;
            }
        } catch (RuntimeException e) {
            logger.trace("unable to resolve ai.conversationId attribute", e);
        }
        return resource.uuid();
    }

    // visible for testing
    Object target() {
        return target;
    }

    /**
     * Whether another connection or poll is live under {@code resource}'s
     * tracking id: tracked from before its suspend, it is live while the
     * suspend closes {@code resource}, the poll it replaces.
     */
    private boolean replacedByALiveConnection(AtmosphereResource resource) {
        var live = liveConnections.get(resource.uuid());
        return live != null && live != resource && !live.isCancelled();
    }

    /** Long-polling clients whose connection is tracked as open; for tests. */
    int longPollingClients() {
        return longPollingClients.size();
    }

    /** The WebSocket, SSE, streaming or long-polling connection tracked as live under {@code uuid}, if any. */
    Optional<AtmosphereResource> liveConnection(String uuid) {
        return Optional.ofNullable(liveConnections.get(uuid));
    }

    Method promptMethod() {
        return promptMethod;
    }

    long suspendTimeout() {
        return suspendTimeout;
    }

    String systemPrompt() {
        return systemPrompt;
    }

    AgentRuntime runtime() {
        return runtime;
    }

    List<AiInterceptor> interceptors() {
        return interceptors;
    }

    AiConversationMemory memory() {
        return memory;
    }

    AnnotatedLifecycle lifecycle() {
        return lifecycle;
    }

    ToolRegistry toolRegistry() {
        return toolRegistry;
    }

    List<AiGuardrail> guardrails() {
        return guardrails;
    }

    List<ContextProvider> contextProviders() {
        return contextProviders;
    }

    org.atmosphere.ai.RagRetrieval ragRetrieval() {
        return ragRetrieval;
    }

    AiMetrics metrics() {
        return metrics;
    }

    List<BroadcastFilter> broadcastFilters() {
        return broadcastFilters;
    }

    String endpointModel() {
        return endpointModel;
    }

    boolean broadcastReply() {
        return broadcastReply;
    }

    org.atmosphere.ai.llm.CacheHint.CachePolicy cachePolicy() {
        return cachePolicy;
    }

    /**
     * Registers a {@link org.atmosphere.cache.BroadcasterCacheInspector} that
     * caches the AI streaming frames of a {@link RawMessage} broadcast, except
     * progress updates, and no other {@code RawMessage}. A plain broadcast (an
     * application, admin or gRPC broadcast on the path, written to the
     * subscribers and never run as a prompt) is cached as is. Prompts are never
     * broadcast, so never cached: they are dispatched to their sender's
     * connection.
     */
    static void registerCacheInspector(Broadcaster broadcaster) {
        var cache = broadcaster.getBroadcasterConfig().getBroadcasterCache();
        if (cache == null) {
            return;
        }
        // Once per cache: every connection to the path comes here, and an
        // inspector added per connection grew the cache's list without bound.
        synchronized (INSPECTED_CACHES) {
            if (!INSPECTED_CACHES.add(cache)) {
                return;
            }
        }
        cache.inspector(new AiResponseCacheInspector(false));
    }

    /** The caches {@link #registerCacheInspector} registered its inspector with; weak, so a destroyed cache leaves. */
    private static final java.util.Set<org.atmosphere.cpr.BroadcasterCache> INSPECTED_CACHES =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    /**
     * Registers configured broadcast filters on the broadcaster, guarding
     * against double-registration.
     */
    private void registerBroadcastFilters(Broadcaster broadcaster) {
        if (broadcastFilters.isEmpty()) {
            return;
        }
        var config = broadcaster.getBroadcasterConfig();
        var existing = config.filters();
        for (var filter : broadcastFilters) {
            var alreadyRegistered = false;
            for (var ef : existing) {
                if (ef.getClass().equals(filter.getClass())) {
                    alreadyRegistered = true;
                    break;
                }
            }
            if (!alreadyRegistered) {
                config.addFilter(filter);
            }
        }
    }

    /**
     * The prompt a POST carries, or {@code null} when it carries none.
     *
     * <p>A WebSocket frame arrives with its payload already cached on the
     * request body. A long-polling / SSE / streaming POST arrives as a plain
     * HTTP request whose entity nothing upstream reads whole (with client
     * heartbeats on, HeartbeatInterceptor reads only the first bytes and puts
     * them back) — so without reading it here the prompt was silently
     * dropped: the POST answered 200 and the suspended request never received
     * a reply. The read content is cached back on the request for any
     * downstream reader.</p>
     *
     * <p>A handler that reads the prompt before delegating here (an
     * {@code @Agent} routing slash commands) reads it with this method, so the
     * same bound applies and this endpoint then finds it cached.</p>
     *
     * @throws PayloadTooLargeException the body exceeds {@value #MAX_PROMPT_BYTES_PARAM}
     * @throws CharacterCodingException the body is not valid text in its character encoding
     * @throws UnsupportedEncodingException the request names an unknown charset, or one that only decodes
     * @see #refuseUnreadablePrompt(AtmosphereResource, IOException)
     */
    public static String readPrompt(AtmosphereResource resource) throws IOException {
        var request = resource.getRequest();
        if (request.getAttribute(FrameworkConfig.WEBSOCKET_MESSAGE) != null) {
            // A WebSocket frame is already in memory, bounded by the container's
            // WebSocket message size.
            AtmosphereRequestImpl.Body body = request.body();
            if (body.isEmpty()) {
                return null;
            }
            return unwrapClientRunId(request, body.hasString() ? body.asString() : new String(body.asBytes()));
        }
        var content = IOUtils.readEntirelyAsString(resource, maxPromptBytes(resource.getAtmosphereConfig()));
        if (content.isEmpty()) {
            return null;
        }
        request.body(content);
        return unwrapClientRunId(request, content);
    }

    /**
     * The prompt in {@code body}: what a client that sends a run id of its own
     * wrapped ({@link org.atmosphere.ai.resume.ClientRunIds}), its id kept on
     * {@code request} for the dispatch; else {@code body} itself. Unwrapped
     * here, before anything reads the prompt — an approval answer, a command,
     * a {@code @Message} method — so each sees what the client would have sent
     * alone.
     */
    private static String unwrapClientRunId(org.atmosphere.cpr.AtmosphereRequest request, String body) {
        var unwrapped = org.atmosphere.ai.resume.ClientRunIds.unwrap(body);
        if (unwrapped == null) {
            return body;
        }
        if (unwrapped.runId() != null) {
            request.setAttribute(org.atmosphere.ai.resume.ClientRunIds.ATTRIBUTE, unwrapped.runId());
        }
        return unwrapped.prompt();
    }

    /** The run id the prompt {@code request} carried ({@link #readPrompt}), or {@code null}. */
    private static String clientRunIdOf(AtmosphereResource resource) {
        try {
            var request = resource.getRequest();
            return request != null
                    && request.getAttribute(org.atmosphere.ai.resume.ClientRunIds.ATTRIBUTE) instanceof String id
                    ? id : null;
        } catch (RuntimeException e) {
            logger.trace("Unable to read the client run id of {}", resource.uuid(), e);
            return null;
        }
    }

    /**
     * Answers a POST whose prompt {@link #readPrompt(AtmosphereResource)} could
     * not read: {@code 413} when it is larger than {@value #MAX_PROMPT_BYTES_PARAM},
     * {@code 400} when it is not valid text in its character encoding or names a
     * charset that cannot read it. The prompt is not dispatched.
     *
     * @param e one of the exceptions {@link #readPrompt(AtmosphereResource)} throws for
     *          an unreadable prompt: {@link PayloadTooLargeException},
     *          {@link CharacterCodingException} or {@link UnsupportedEncodingException};
     *          any other is answered 400 as well
     */
    public void refuseUnreadablePrompt(AtmosphereResource resource, IOException e) {
        if (e instanceof PayloadTooLargeException tooLarge) {
            logger.warn("Prompt on {} is larger than {} bytes ({}); answering 413",
                    pathTemplate, tooLarge.limit(), MAX_PROMPT_BYTES_PARAM);
            resource.getResponse().setStatus(413);
        } else {
            // Not logged with the body: it is untrusted input.
            logger.warn("Prompt on {} is not valid text in its character encoding; answering 400", pathTemplate);
            logger.trace("Malformed prompt body", e);
            resource.getResponse().setStatus(400);
        }
    }

    /** The {@value #MAX_PROMPT_BYTES_PARAM} init-param, else {@link #DEFAULT_MAX_PROMPT_BYTES}. */
    static int maxPromptBytes(AtmosphereConfig config) {
        var raw = config != null ? config.getInitParameter(MAX_PROMPT_BYTES_PARAM) : null;
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MAX_PROMPT_BYTES;
        }
        try {
            var value = Integer.parseInt(raw.trim());
            if (value > 0) {
                return value;
            }
        } catch (NumberFormatException e) {
            logger.trace("{} is not a number", MAX_PROMPT_BYTES_PARAM, e);
        }
        logger.warn("Ignoring {}={}: not a positive integer; using {}",
                MAX_PROMPT_BYTES_PARAM, raw, DEFAULT_MAX_PROMPT_BYTES);
        return DEFAULT_MAX_PROMPT_BYTES;
    }

    /**
     * Resolves the originating suspended {@link AtmosphereResource} for a
     * prompt POST. WebSocket frames arrive as freshly-built temp resources; SSE,
     * streaming and long-polling carry the suspended UUID via the
     * {@link HeaderConfig#X_ATMOSPHERE_TRACKING_ID} header. We try the
     * WebSocket-suspended attribute first (set by
     * {@code DefaultWebSocketProcessor}) and fall back to the tracking-id
     * header. Returns {@code null} when neither resolves; the caller then waits
     * for the client's next connection or refuses — never broadcasts to all.
     */
    private AtmosphereResource findOriginatingResource(AtmosphereResource resource) {
        var req = resource.getRequest();
        var suspendedUuid = suspendedUuid(req);
        if (suspendedUuid != null) {
            var found = resolveTrackingId(resource, suspendedUuid);
            if (found != null) {
                return found;
            }
        }
        var headerUuid = headerTrackingId(req);
        return headerUuid != null ? resolveTrackingId(resource, headerUuid) : null;
    }

    /**
     * The connection of this endpoint that sent {@code post}, resolved the way a
     * prompt's is: the WebSocket connection a frame arrived on, or the SSE /
     * streaming / long-polling connection the POST's {@link HeaderConfig#X_ATMOSPHERE_TRACKING_ID}
     * header names, suspended by this endpoint under the sender's identity. A
     * long-polling client that posted between two polls is waited for, as its
     * prompt would be. A handler that answers a POST itself (an {@code @Agent}
     * slash command) replies on this connection: an SSE, streaming or
     * long-polling client does not read the POST's own response.
     *
     * <p>When no connection resolves, {@code post} is answered as a prompt is: a
     * WebSocket frame with a terminal error frame over its socket, a POST naming
     * no well-formed tracking id {@code 400}, one whose connection did not come
     * back in time {@code 503} with {@code Retry-After: 1}. The result is then
     * empty, and the caller must not act on the message.</p>
     *
     * @param post the POST or WebSocket frame that carried the message
     * @return the sender's connection, or empty when {@code post} was refused
     */
    public Optional<AtmosphereResource> resolveSender(AtmosphereResource post) {
        var since = System.nanoTime();
        var target = findOriginatingResource(post);
        if (target != null) {
            return Optional.of(target);
        }
        if (post.getRequest().getAttribute(FrameworkConfig.WEBSOCKET_MESSAGE) != null) {
            var frameTarget = awaitWebSocketSetUp(post, since);
            if (frameTarget == null) {
                refuseWebSocketFrame(post);
            }
            return Optional.ofNullable(frameTarget);
        }
        var trackingId = headerTrackingId(post.getRequest());
        if (trackingId == null || !isWellFormedTrackingId(trackingId)) {
            // Not logged with the id: it is untrusted input.
            logger.warn("Message on {} names no connection with a well-formed {}; answering 400",
                    pathTemplate, HeaderConfig.X_ATMOSPHERE_TRACKING_ID);
            post.getResponse().setStatus(400);
            return Optional.empty();
        }
        var outcome = repollGate.await(trackingId, since,
                () -> resolveTrackingId(post, trackingId), post.getAtmosphereConfig());
        if (outcome.target() == null) {
            logger.warn("No connection of {} on {} could take the reply to its message ({}); answering 503",
                    trackingId, pathTemplate, outcome.refusal());
            var response = post.getResponse();
            response.setHeader("Retry-After", "1");
            response.setStatus(503);
            return Optional.empty();
        }
        return Optional.of(outcome.target());
    }

    /**
     * Writes a long-polling reply's parked frames to {@code poll}, a poll this
     * handler answers without suspending it, each frame through the AsyncIOWriter
     * chain on its own (so each is length-delimited). The poll is then marked
     * answered ({@link Action#CANCELLED}, as the protocol handshake answers its
     * request), so no interceptor suspends it after this handler returns
     * ({@code AtmosphereResourceLifecycleInterceptor} suspends every GET left
     * unsuspended, long-polling included) and the container completes it.
     */
    private void writeParkedReply(AtmosphereResource poll, List<String> frames) throws IOException {
        var impl = (AtmosphereResourceImpl) poll;
        var event = new AtmosphereResourceEventImpl(impl);
        event.setMessage(new ArrayList<>(frames));
        writeThrough(event, poll);
        impl.setAction(Action.CANCELLED);
    }

    /**
     * Writes a broadcast message to {@code resource} through the AsyncIOWriter
     * chain, with resume-on-broadcast turned off for the write; a connection that
     * had it on is resumed once the write returns.
     */
    private void writeThrough(AtmosphereResourceEvent event, AtmosphereResource resource) throws IOException {
        boolean resumeOnBroadcast = resource.resumeOnBroadcast();
        if (resumeOnBroadcast) {
            resource.resumeOnBroadcast(false);
            resource.getRequest().setAttribute(
                    ApplicationConfig.RESUME_ON_BROADCAST, false);
        }

        super.onStateChange(event);

        if (resumeOnBroadcast && resource.isSuspended()) {
            resource.resume();
        }
    }

    /** The {@code data} of the error frame a refused WebSocket prompt is answered with. */
    static final String WEBSOCKET_REFUSAL_MESSAGE = "Prompt not delivered: this connection is no longer"
            + " registered on the server; reconnect and send it again";

    /**
     * The terminal streaming-protocol error frame a refused WebSocket prompt is
     * answered with. It opens and ends a session of its own ({@code sessionId},
     * {@code seq} 1): atmosphere.js {@code subscribeStreaming} (and every hook
     * built on it) reports only frames that name a session, taking the first
     * one after a send as that send's reply, so a session-less frame was dropped
     * and the client kept waiting. The Console reports it like any turn error.
     */
    static String webSocketRefusalFrame(String sessionId) {
        return "{\"type\":\"error\",\"data\":\"" + WEBSOCKET_REFUSAL_MESSAGE
                + "\",\"sessionId\":\"" + sessionId + "\",\"seq\":1}";
    }

    /**
     * Refuses a WebSocket prompt frame whose connection resolves to nothing, for
     * instance one the server already unregistered. Unlike a long-polling POST it
     * is not waited for: the frame's own socket is the connection, so no later
     * poll can bring it back (a connection still being set up is waited for
     * first, see {@link #awaitWebSocketSetUp}). Nor is it answered with an HTTP status: the
     * WebSocket processor only logs a status of 400 or more, and the client would
     * wait for a reply forever. The refusal goes back over the socket instead, as
     * {@link #webSocketRefusalFrame}.
     */
    private void refuseWebSocketFrame(AtmosphereResource resource) {
        logger.warn("WebSocket prompt on {} names no registered connection; answering it with an error frame",
                pathTemplate);
        resource.write(webSocketRefusalFrame(UUID.randomUUID().toString()));
    }

    /**
     * The connection a WebSocket {@code frame} arrived on, when that connection
     * was still being set up as the frame was resolved: the frame waits for the
     * set-up to end, as a POST does, within the prompt wait. Any other frame
     * that resolved to nothing is not waited for: no later connection can carry
     * it. {@code null} when there is no such connection, or the wait ended
     * without it.
     */
    private AtmosphereResource awaitWebSocketSetUp(AtmosphereResource frame, long since) {
        var uuid = suspendedUuid(frame.getRequest());
        if (uuid == null) {
            return null;
        }
        var live = liveConnections.get(uuid);
        if (live == null) {
            return null;
        }
        boolean settingUp;
        try {
            settingUp = live.getRequest().getAttribute(CONNECTION_SETTING_UP_ATTRIBUTE) != null;
        } catch (IllegalStateException e) {
            logger.debug("Request of connection {} is no longer usable; not a prompt target", uuid, e);
            return null;
        }
        if (!settingUp) {
            // Set up since the frame was first resolved, or not a target at all.
            return resolveTrackingId(frame, uuid);
        }
        return repollGate.await(uuid, since, () -> resolveTrackingId(frame, uuid),
                frame.getAtmosphereConfig()).target();
    }

    private static String suspendedUuid(AtmosphereRequest req) {
        var value = req.getAttribute(ApplicationConfig.SUSPENDED_ATMOSPHERE_RESOURCE_UUID);
        return value instanceof String s && !s.isEmpty() ? s : null;
    }

    private static String headerTrackingId(AtmosphereRequest req) {
        var value = req.getHeader(HeaderConfig.X_ATMOSPHERE_TRACKING_ID);
        return value != null && !value.isEmpty() && !"0".equals(value) ? value : null;
    }

    /**
     * The connection {@code trackingId} names, if this endpoint suspended it and
     * it is still suspended. A connection of another endpoint is never a prompt's
     * target here: its own handler, with its own {@code @Prompt} and
     * {@code broadcastReply}, serves it. Nor is one that is no longer suspended —
     * a long-polling poll that just returned (resumed), a cancelled or closed
     * connection — even while the factory still lists it: the container may have
     * recycled its request already, and reading that throws. Its state is checked
     * before its request is touched; a request that throws anyway is treated the
     * same way. The caller then waits for the client's next connection.
     *
     * <p>Nor is a connection of another identity: a tracking id is no proof of
     * who holds the connection, since a client may name any id, and a later
     * connection under that id replaces the earlier one in the factory. The
     * connection's identity, recorded when it was suspended, must be the
     * prompt's sender's (see {@link #sameIdentity}). Otherwise the prompt would
     * run as that connection's user and stream its reply to them.</p>
     *
     * <p>Nor is one still being set up ({@link #CONNECTION_SETTING_UP_ATTRIBUTE}):
     * its client may post as soon as the protocol handshake gives it its id,
     * before {@code @Ready}, the path params and the system prompt are on the
     * connection. The caller then waits for the set-up to end.</p>
     */
    private AtmosphereResource resolveTrackingId(AtmosphereResource resource, String trackingId) {
        var found = resource.getAtmosphereConfig().resourcesFactory().findResource(trackingId).orElse(null);
        if (found == null || !found.isSuspended()) {
            return null;
        }
        Object owner;
        try {
            if (found.getRequest().getAttribute(ENDPOINT_HANDLER_ATTRIBUTE) != this) {
                return null;
            }
            if (found.getRequest().getAttribute(CONNECTION_SETTING_UP_ATTRIBUTE) != null) {
                logger.debug("Connection {} is still being set up; not a prompt target yet", trackingId);
                return null;
            }
            owner = found.getRequest().getAttribute(CONNECTION_OWNER_ATTRIBUTE);
        } catch (IllegalStateException e) {
            logger.debug("Request of connection {} is no longer usable; not a prompt target", trackingId, e);
            return null;
        }
        if (!sameIdentity(owner, resource.getRequest())) {
            // Not logged with the identities: one of them is another user's.
            logger.warn("Prompt on {} names a connection of another identity; not a prompt target",
                    pathTemplate);
            return null;
        }
        return found;
    }

    /**
     * Whether a prompt {@code sender} may run on a connection suspended under
     * {@code owner} (the {@link #CONNECTION_OWNER_ATTRIBUTE}). An identified
     * connection takes only a sender of the same identity. An anonymous one
     * takes only a sender that carries no authenticated principal: an
     * authenticated user's prompt never runs as nobody on a connection nobody
     * authenticated. The sender's {@code ai.userId} is not consulted there: a
     * WebSocket frame reads its connection's attributes through its wrapped
     * request, and {@code @Ready} code may have set {@code ai.userId} on that
     * connection after it was suspended.
     */
    static boolean sameIdentity(Object owner, AtmosphereRequest sender) {
        if (owner == null) {
            return authenticatedIdentity(sender) == null;
        }
        return owner.equals(requestIdentity(sender));
    }

    /**
     * The identity a request carries: its authenticated principal's name, else
     * its {@code ai.userId}, else {@code null} for none.
     */
    static Object requestIdentity(AtmosphereRequest request) {
        var authenticated = authenticatedIdentity(request);
        if (authenticated != null) {
            return authenticated;
        }
        var userId = request.getAttribute("ai.userId");
        return userId != null && !userId.toString().isBlank() ? userId.toString() : null;
    }

    /**
     * The {@link FrameworkConfig#AUTH_PRINCIPAL} name, else the servlet
     * principal's name, else {@code null}. A principal that cannot be read
     * yields {@link #UNRESOLVED_IDENTITY}, which matches nothing.
     */
    private static Object authenticatedIdentity(AtmosphereRequest request) {
        if (request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL) instanceof Principal p
                && p.getName() != null && !p.getName().isBlank()) {
            return p.getName();
        }
        try {
            var principal = request.getUserPrincipal();
            if (principal != null && principal.getName() != null && !principal.getName().isBlank()) {
                return principal.getName();
            }
            return null;
        } catch (RuntimeException e) {
            logger.debug("Unable to read the principal of a request; its identity is unresolved", e);
            return UNRESOLVED_IDENTITY;
        }
    }

    /**
     * The rule the framework applies before adopting a client's tracking id as a
     * connection uuid (letters, digits, {@code -} and {@code _}, at most 128
     * characters): an id that breaks it can never name a connection.
     */
    static boolean isWellFormedTrackingId(String trackingId) {
        if (trackingId.isEmpty() || trackingId.length() > 128) {
            return false;
        }
        for (int i = 0; i < trackingId.length(); i++) {
            char c = trackingId.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '-' && c != '_') {
                return false;
            }
        }
        return true;
    }

    /**
     * An interceptor for this endpoint's mapping that records the tracking id the
     * server assigns in an atmosphere.js protocol handshake. The long-polling
     * handshake is answered and ended by {@code JavaScriptProtocol}, so it never
     * reaches {@link #onRequest}: without this, a prompt the client posts right
     * after the handshake, before its first real poll, would name an id the gate
     * never saw and be refused instead of waiting for that poll. It runs before
     * the default interceptors and only records: the id is server-generated (the
     * client sent {@code "0"}), so only the client the handshake answers knows it.
     */
    public AtmosphereInterceptor protocolHandshakeRecorder() {
        return new HandshakeRecorder(repollGate);
    }

    private static final class HandshakeRecorder implements AtmosphereInterceptor, InvokationOrder {

        private final PromptRepollGate gate;

        private HandshakeRecorder(PromptRepollGate gate) {
            this.gate = gate;
        }

        @Override
        public void configure(AtmosphereConfig config) {
        }

        @Override
        public Action inspect(AtmosphereResource r) {
            // WebSocket, SSE and streaming handshakes continue to onRequest, which
            // records the id before suspending the connection, and again once
            // it is set up.
            var transport = r.transport();
            if (transport != AtmosphereResource.TRANSPORT.WEBSOCKET
                    && transport != AtmosphereResource.TRANSPORT.SSE
                    && transport != AtmosphereResource.TRANSPORT.STREAMING) {
                var req = r.getRequest();
                if ("0".equals(req.getHeader(HeaderConfig.X_ATMOSPHERE_TRACKING_ID))
                        && req.getHeader(HeaderConfig.X_ATMO_PROTOCOL) != null) {
                    gate.idAssigned(r.uuid());
                }
            }
            return Action.CONTINUE;
        }

        @Override
        public void postInspect(AtmosphereResource r) {
        }

        @Override
        public void destroy() {
        }

        @Override
        public PRIORITY priority() {
            return InvokationOrder.BEFORE_DEFAULT;
        }

        @Override
        public String toString() {
            return "AiEndpoint protocol handshake recorder";
        }
    }

    /**
     * The concrete request path, resolved the same way on every transport.
     *
     * <p>{@code getRequestURI()} is populated by the WebSocket / SSE / streaming / long-polling
     * paths but NOT by WebTransport: {@code ReactorNettyTransportServer} fills
     * {@code pathInfo} from the HTTP/3 CONNECT {@code :path}. Reading only the URI
     * therefore yielded the empty string for every WebTransport client, so
     * {@link #assignPerPathBroadcaster} bailed and every room shared one broadcaster
     * with an empty id, and {@link #extractPathParams} never set a value so
     * {@code @PathParam} injected null.</p>
     *
     * <p>{@link Utils#pathInfo} is the framework's transport-agnostic resolver
     * (servletPath + pathInfo) and is what {@code PathParamIntrospector} already
     * uses; the URI is kept as the first choice so no existing behaviour shifts.</p>
     */
    private static String resolvePath(AtmosphereRequest request) {
        var uri = request.getRequestURI();
        if (uri != null && !uri.isEmpty()) {
            return uri;
        }
        return Utils.pathInfo(request);
    }

    /**
     * When the path template contains {@code {param}} placeholders, each unique
     * request path (e.g. {@code /classroom/math} vs {@code /classroom/code})
     * gets its own {@link org.atmosphere.cpr.Broadcaster}. This provides
     * per-path message isolation — messages broadcast in one room stay in that room.
     */
    private void assignPerPathBroadcaster(AtmosphereResource resource) {
        if (pathTemplate == null || !pathTemplate.contains("{")) {
            return;
        }
        var requestUri = resolvePath(resource.getRequest());
        if (requestUri == null || requestUri.isEmpty() || requestUri.equals(pathTemplate)) {
            return;
        }
        var factory = resource.getAtmosphereConfig().getBroadcasterFactory();
        var broadcaster = factory.lookup(requestUri, true);
        resource.setBroadcaster(broadcaster);
    }

    /**
     * Extracts path parameters from the request URI by matching it against the
     * {@link #pathTemplate}. Each {@code {param}} placeholder is resolved and
     * stored as a request attribute under the key
     * {@code org.atmosphere.ai.pathParam.<name>}.
     */
    private void extractPathParams(AtmosphereResource resource) {
        if (pathTemplate == null || !pathTemplate.contains("{")) {
            return;
        }
        var requestUri = resolvePath(resource.getRequest());
        if (requestUri == null || requestUri.isEmpty()) {
            return;
        }
        var templateParts = pathTemplate.split("/");
        var uriParts = requestUri.split("/");
        var len = Math.min(templateParts.length, uriParts.length);
        for (var i = 0; i < len; i++) {
            var tpl = templateParts[i];
            if (tpl.startsWith("{") && tpl.endsWith("}")) {
                var name = tpl.substring(1, tpl.length() - 1);
                resource.getRequest().setAttribute(PATH_PARAM_ATTRIBUTE_PREFIX + name, uriParts[i]);
            }
        }
    }

    /**
     * Convenience method for {@link AiInterceptor} implementations to retrieve
     * a path parameter set by this handler.
     *
     * @param resource the current atmosphere resource
     * @param name     the parameter name (e.g. "room")
     * @return the parameter value, or {@code null} if not present
     */
    public static String pathParam(AtmosphereResource resource, String name) {
        return (String) resource.getRequest().getAttribute(PATH_PARAM_ATTRIBUTE_PREFIX + name);
    }

    @Override
    public void onHeartbeat(AtmosphereResourceEvent event) {
        if (lifecycle != null) {
            lifecycle.onHeartbeat(target, event);
        }
    }
}
