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
package org.atmosphere.ai;

import org.atmosphere.ai.approval.ApprovalRegistry;
import org.atmosphere.ai.approval.ApprovalStrategy;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.PolicyAsGuardrail;
import org.atmosphere.ai.governance.scope.ScopePolicy;
import org.atmosphere.ai.governance.scope.ScopePolicyInstaller;
import org.atmosphere.ai.tool.ToolRegistry;
import org.atmosphere.cpr.AtmosphereResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A {@link StreamingSession} wrapper that adds {@link #stream(String)} support.
 * Created by the {@code @AiEndpoint} infrastructure to enable the simple pattern:
 *
 * <pre>{@code
 * @Prompt
 * public void onPrompt(String message, StreamingSession session) {
 *     session.stream(message);
 * }
 * }</pre>
 *
 * <p>When {@code stream(message)} is called, this session:</p>
 * <ol>
 *   <li>Loads conversation history from {@link AiConversationMemory} (if enabled)</li>
 *   <li>Builds an {@link AiRequest} from the message + stored system prompt + model + history</li>
 *   <li>Runs {@link AiInterceptor#preProcess} in FIFO order</li>
 *   <li>Wraps the delegate in a {@link MemoryCapturingSession} to capture the response</li>
 *   <li>Wraps the {@link AiRequest} in an {@link AgentExecutionContext} and delegates to
 *       {@link AgentRuntime#executeWithHandle(AgentExecutionContext, StreamingSession)},
 *       retaining the returned {@link ExecutionHandle} so a client disconnect can cancel
 *       the in-flight upstream call</li>
 *   <li>Runs {@link AiInterceptor#beforeCompletion} in LIFO order from inside the
 *       terminal {@link #complete()} — before the terminal complete frame is
 *       forwarded, while the delegate still accepts outbound frames</li>
 *   <li>Runs {@link AiInterceptor#postProcess} in LIFO order, after the terminal
 *       frame has been forwarded</li>
 * </ol>
 */
public class AiStreamingSession implements StreamingSession {

    private static final Logger logger = LoggerFactory.getLogger(AiStreamingSession.class);

    /**
     * Active sessions keyed by {@link AtmosphereResource#uuid()}. The value is a
     * {@link java.util.concurrent.CopyOnWriteArrayList} because Atmosphere
     * explicitly allows overlapping prompts on a single resource (AG-UI,
     * streaming-chat): two concurrent {@code @Prompt} invocations register two
     * sessions under the same UUID, and registering the second must not clobber
     * the first. Identity-checked removal on complete/error ensures prompt A
     * finishing after prompt B started does not remove B's mapping. Approval
     * routing walks every session in the list for the target UUID and
     * short-circuits only on {@link ApprovalRegistry.ResolveResult#RESOLVED}.
     */
    private static final ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<AiStreamingSession>> ACTIVE_SESSIONS =
            new ConcurrentHashMap<>();

    /**
     * The sessions of the runs registered with the {@code RunRegistry}, keyed
     * by run id ({@link #setRunId}): how the reattach of a run's own client
     * ({@link #reattached(String, String)}) and the idle sweep reach a run's
     * session once a lost connection took it out of {@link #ACTIVE_SESSIONS}.
     * An entry leaves when its session's turn ends, or, for a session that
     * never ends its turn, at the first sweep after its run left the live
     * runs, so the map holds at most the sessions of live runs (Correctness
     * Invariant #3).
     */
    private static final ConcurrentHashMap<String, AiStreamingSession> RUN_SESSIONS = new ConcurrentHashMap<>();

    /**
     * The session ids of the turns a turn-ending cancel reached, with when it
     * did: what {@link StreamingSession#isTurnCancelled()} answers for a
     * decorator of the turn's session (a runtime's tool loop holds one), also
     * once the turn ended and its session left {@link #ACTIVE_SESSIONS}.
     * Entries leave after {@link #CANCELLED_TURN_RETENTION_MS} at the idle
     * sweep, and the map is capped at {@link #CANCELLED_TURNS_CAP} entries.
     */
    private static final ConcurrentHashMap<String, Long> CANCELLED_TURNS = new ConcurrentHashMap<>();
    private static final long CANCELLED_TURN_RETENTION_MS = 15 * 60_000L;
    private static final int CANCELLED_TURNS_CAP = 10_000;

    /**
     * Whether a turn-ending cancel reached the turn of session {@code sessionId}
     * (see {@link StreamingSession#isTurnCancelled()}).
     *
     * @param sessionId the session id of the turn, may be {@code null}
     * @return {@code true} when that turn was cancelled
     */
    public static boolean isTurnCancelled(String sessionId) {
        return sessionId != null && CANCELLED_TURNS.containsKey(sessionId);
    }

    private static void recordCancelledTurn(String sessionId) {
        if (sessionId == null) {
            return;
        }
        if (CANCELLED_TURNS.size() >= CANCELLED_TURNS_CAP) {
            pruneCancelledTurns(System.currentTimeMillis(), true);
        }
        CANCELLED_TURNS.put(sessionId, System.currentTimeMillis());
    }

    private static void pruneCancelledTurns(long now, boolean all) {
        CANCELLED_TURNS.entrySet().removeIf(e ->
                all || now - e.getValue() > CANCELLED_TURN_RETENTION_MS);
    }

    /**
     * Request attribute key under which the active {@link StreamingSession} is stored.
     * The stored value is the composed decorator target for the current turn — the
     * same session {@link AiInterceptor#beforeCompletion} receives as a parameter.
     * By {@link AiInterceptor#postProcess} time the terminal frame has already been
     * forwarded and the session drops outbound frames, so client-visible metadata
     * belongs in {@code beforeCompletion}.
     */
    public static final String STREAMING_SESSION_ATTR = "ai.streaming.session";

    private final StreamingSession delegate;
    private final AgentRuntime runtime;
    /** The endpoint's system prompt; with the request's facts once the endpoint resolved them. */
    private volatile String systemPrompt;
    private final String model;
    private final List<AiInterceptor> interceptors;
    private final AtmosphereResource resource;
    /**
     * The resource as the run reads its request ({@link RunScopedResource}): the
     * request a reload cancels stays readable for the rest of the run, the
     * interceptors' hooks and the session's own reads included.
     */
    private final AtmosphereResource runResource;
    private final AiConversationMemory memory;
    /**
     * The key the conversation memory is read and written under, when not the
     * resource's id ({@link #setMemoryKey}).
     */
    private volatile String memoryKey;
    /**
     * The conversation the turn's request names, when not the one the
     * resource's request carries ({@link #setConversationId}).
     */
    private volatile String conversationId;
    private final ToolRegistry toolRegistry;
    private final List<AiGuardrail> guardrails;
    /**
     * The endpoint's scope policies — the {@link ScopePolicy} each
     * {@link PolicyAsGuardrail} in {@link #guardrails} wraps. They prepend the
     * scope-confinement block to every request's system prompt, as
     * {@code AiPipeline} does for the scopes in its chain (Mode Parity, #7).
     */
    private final List<GovernancePolicy> endpointScopes;
    /**
     * The scope decisions {@link #admitScope(String)} took on the turn's inbound
     * message, applied by {@link #stream(String, List)} in place of evaluating
     * those guardrails again; {@code null} until the handler admits the turn.
     */
    private volatile ScopeAdmission scopeAdmission;
    private final List<ContextProvider> contextProviders;
    private final AiMetrics metrics;
    private final Class<?> responseType;
    private final AtomicReference<PostPromptHook> preStreamHook = new AtomicReference<>();
    // Multi-modal input parts decoded from the inbound frame by the @AiEndpoint
    // handler (MultiModalInput.decode). Consumed once by the next stream(message)
    // call so a @Prompt method that simply calls session.stream(text) still
    // threads the uploaded image/audio onto the model request. One-shot: reset to
    // empty on read so parts never leak into a subsequent turn on the same session.
    private final AtomicReference<List<Content>> pendingInputParts =
            new AtomicReference<>(List.of());
    /**
     * The echo of the turn's prompt to the room its reply is broadcast to, set
     * by the {@code @AiEndpoint(broadcastReply = true)} handler and sent at most
     * once, by the first {@link #stream(String, List)} call, when it admits the
     * prompt the member typed; dropped by a {@code stream} call that refuses the
     * turn or streams another text, never sent without {@code stream}.
     */
    private final AtomicReference<PromptEcho> promptEcho = new AtomicReference<>();
    private final AtomicBoolean handoffInProgress = new AtomicBoolean();
    /**
     * Per-{@code stream()} state consumed atomically ({@code getAndSet(null)})
     * by the first terminal call. {@link #complete()} / {@link #complete(String)}
     * consume it and run {@link AiInterceptor#beforeCompletion} while the
     * delegate still accepts outbound frames; {@link #error(Throwable)} consumes
     * it WITHOUT firing — no hook on error, by contract — so a later
     * {@code complete()} from a runtime bridge (caller-initiated cancel completes
     * the session after the error) cannot fire the hook for a turn that never
     * completed. Re-armed on every {@code stream()} invocation — a
     * {@code @Prompt} body may call {@code stream()} twice on one session and
     * the hook must fire on each turn, exactly once.
     */
    private final AtomicReference<BeforeCompletionContext> beforeCompletionContext =
            new AtomicReference<>();
    /**
     * Latched while {@link #fireBeforeCompletion} runs the hooks so a hook
     * that (illegally) invokes a terminal method on its session cannot
     * re-enter terminal processing — the re-entrant call logs WARN and
     * returns, and the OUTER invocation forwards the terminal frame once the
     * hooks finish. Hooks must not invoke terminal methods; see
     * {@link AiInterceptor#beforeCompletion}. Holds the thread running the
     * hooks: a terminal call from another thread (the {@code @Prompt}
     * watchdog ending a turn whose hook hangs) is not the hook's and ends the turn.
     */
    private volatile Thread firingBeforeCompletion;
    private final ApprovalRegistry approvalRegistry = new ApprovalRegistry();
    /**
     * Session-scoped resources registered via {@link #onTerminate(AutoCloseable)},
     * closed exactly once when the session reaches a terminal state. Copy-on-write
     * because registration (a @Prompt VT) and teardown (complete/error, possibly a
     * different thread) race.
     */
    private final java.util.concurrent.CopyOnWriteArrayList<AutoCloseable> terminateHooks =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final AtomicBoolean terminated = new AtomicBoolean();
    /** Endpoint-configured prompt cache policy from {@code @AiEndpoint.promptCache()}. */
    private volatile org.atmosphere.ai.llm.CacheHint.CachePolicy cachePolicy;
    /**
     * Endpoint-level response cache. Mirrors {@link AiPipeline}'s cache source so
     * the same {@code atmosphere.ai.cache.*} configuration reaches both dispatch
     * paths (Correctness Invariant #7). Null disables the gate, which is the
     * default — an endpoint with no cache installed behaves exactly as before.
     */
    private volatile org.atmosphere.ai.cache.ResponseCache responseCache;
    private volatile java.time.Duration responseCacheTtl = java.time.Duration.ofMinutes(5);
    /** Endpoint-configured per-request retry policy from {@code @AiEndpoint.retry()}. */
    private volatile org.atmosphere.ai.RetryPolicy endpointRetryPolicy;
    /** Endpoint-scoped structured-output reprompt budget; 0 disables the loop. */
    private volatile int endpointStructuredRetries;

    /** Endpoint-scoped cap on tools injected per turn; 0 injects every tool. */
    private volatile int endpointMaxToolsPerRequest;

    /** The agent a lineage entry names when the request carries no agent id. */
    private volatile String lineageAgentId;

    /**
     * Most tool events kept for a turn's lineage entry before its model call
     * composes the lineage layer; a {@code @Prompt} method emitting more than
     * this before calling {@code stream()} has the rest left out of the entry.
     */
    static final int MAX_PENDING_LINEAGE_TOOL_EVENTS = 256;

    /** Guards {@link #turnLineage}, {@link #pendingLineageToolEvents} and {@link #lineageAttachments}. */
    private final Object lineageLock = new Object();

    /**
     * The lineage layer of the model call in progress, once it is composed;
     * dropped once that layer recorded its entry, so the events after it wait
     * for the next {@code stream()}'s layer.
     */
    private org.atmosphere.ai.lineage.LineageCapturingSession turnLineage;

    /** How many lineage layers {@code stream()} attached to this session. */
    private int lineageAttachments;

    /**
     * Tool events the {@code @Prompt} method emitted while no lineage layer was
     * attached (a coordinator's fleet calls before its synthesis call), each
     * with the moment it was emitted; handed to the next layer when it is
     * composed. Kept only while a lineage recorder is installed.
     */
    private final List<PendingToolEvent> pendingLineageToolEvents = new java.util.ArrayList<>();
    private boolean pendingLineageOverflowLogged;

    /** A tool event kept for the next lineage layer, with the moment it was emitted. */
    private record PendingToolEvent(AiEvent event, java.time.Instant at) {
    }

    /**
     * Endpoint-scoped over-fetch + rerank retrieval policy resolved from
     * {@code org.atmosphere.ai.rag.*} by the endpoint processor. The
     * {@link RagRetrieval#disabled()} default preserves the legacy fetch-k
     * behavior byte for byte — over-fetch only happens when a configured
     * reranker will actually run.
     */
    private volatile RagRetrieval ragRetrieval = RagRetrieval.disabled();
    /**
     * Endpoint-scoped intent routing from {@code @AiEndpoint(intentRouting = ...)};
     * the {@code ai.intent.routing} request metadata wins per request.
     */
    private volatile org.atmosphere.ai.intent.IntentRouting intentRouting;
    /**
     * When the surface ends this turn on its own (the {@code @AiEndpoint}
     * prompt watchdog), or {@code null}; a CONFIRM-tier intent confirmation
     * wait is cut short to end before it.
     */
    private volatile java.time.Instant turnDeadline;
    /**
     * The principal the run of this turn belongs to, as the surface that started
     * it resolved it ({@code @AiEndpoint}: the run owner), or {@code null} when
     * none was declared; read by the turn's {@code HumanDesk} and by
     * {@link #tryResolveRelayedApproval}.
     */
    private volatile String runPrincipal;
    /**
     * Where this turn's run may park on a human's question: set by the
     * endpoint for a drive it can park (a first drive, or the wake or restore
     * drive of a run that parked), {@code null} otherwise (a pipeline, a room,
     * a handoff, a crash resume's re-drive).
     */
    private volatile org.atmosphere.ai.resume.ParkSite parkSite;
    /** Set once the run parked: what the turn would still send is dropped. */
    private volatile boolean parked;
    /**
     * The question whose answer woke this drive of a parked run: until its
     * body reaches that question again, what it sends repeats what the run's
     * client was sent before the question, and is dropped. {@code null}
     * when nothing is muted.
     */
    private volatile String mutedUntil;
    /**
     * What waits inside this turn for its cancel ({@code HumanDesk} questions):
     * told the reason of a cancel that ends the turn. Removed by the waiter
     * when its wait ends; bounded by the waits in progress.
     */
    private final java.util.concurrent.CopyOnWriteArrayList<
            java.util.function.Consumer<RunCancelledException.Reason>> turnCancelListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    /**
     * The request ids of the human input questions this turn waits on; bounded
     * by the questions in progress, each removed when it ends.
     */
    private final java.util.Set<String> pendingHumanInputs = ConcurrentHashMap.newKeySet();
    /**
     * Framework-scoped injectables stashed by the endpoint handler and
     * threaded into {@code @AiTool} dispatch so tool methods can declare
     * {@code AgentFleet}, {@code AgentIdentity}, etc. directly as parameters.
     * Copied defensively by {@link #setInjectables(java.util.Map)}.
     */
    private volatile java.util.Map<Class<?>, Object> injectables = java.util.Map.of();

    /**
     * The runId assigned by {@code RunRegistry} when the endpoint handler
     * registered this run; surfaced via {@link #runId()} so the client's
     * first response carries the id and subsequent reconnects can reattach
     * via {@code X-Atmosphere-Run-Id}.
     */
    private volatile String runId;
    /** The registry the run was registered in, or {@code null} (see {@link #runRegistry()}). */
    private volatile org.atmosphere.ai.resume.RunRegistry runRegistry;

    /**
     * Handle returned by the runtime for the currently in-flight prompt.
     * Captured inside {@link #stream(String)} so {@link #cancelInflight()}
     * (called from the disconnect cleanup path) can abort the upstream LLM
     * HTTP request and refund any tokens that would otherwise have been
     * burned for a client who is no longer listening. Volatile because the
     * disconnect path runs on a different thread (Atmosphere's lifecycle
     * dispatcher) than the @Prompt VT.
     */
    private volatile ExecutionHandle currentHandle;

    /**
     * Latches a {@link #cancelInflight()} call that arrived before
     * {@link #currentHandle} was published. Runtimes that publish their
     * handle from a side channel (e.g. by completing a {@code CompletableFuture}
     * inside {@code executeWithHandle}) can unblock the disconnect path
     * before the @Prompt VT has assigned {@code this.currentHandle}. Without
     * this latch the cancellation would be silently dropped and the VT would
     * park on {@code whenDone().join()} forever. After assigning
     * {@code currentHandle}, {@link #stream(String)} re-reads this flag and
     * fires the cancel if it was set during the race window.
     */
    private final java.util.concurrent.atomic.AtomicBoolean cancelPending =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Set once the {@code @Prompt} method of this session's turn returned with
     * the session still open, its reply left to other threads
     * ({@link #promptReturnedOpen()}).
     */
    private volatile boolean promptReturnedOpen;

    /**
     * When the {@code @Prompt} method returned leaving the session open
     * (epoch millis): the idle sweep ends such a turn once it is open longer
     * than the session TTL after that return, however often it writes.
     * Package-private volatile so tests can age it.
     */
    volatile long promptReturnedAtMillis;

    /**
     * Set by the first terminal frame forwarded to the delegate of a turn
     * whose {@code @Prompt} method returned open: a terminal call after it
     * (the writer completing a turn already cancelled) reaches neither the
     * delegate nor the metrics and tracing decorators under it.
     */
    private final AtomicBoolean openTurnEnded = new AtomicBoolean();

    /**
     * Set when a cancel ended the turn while its {@code @Prompt} method was
     * still running (a coordinator between delegations): the method's later
     * terminal call is dropped, as for a turn that returned open.
     */
    private volatile boolean turnEndedByCancel;

    /**
     * The tracking ids, other than its own resource's, this session was
     * registered under in {@link #ACTIVE_SESSIONS} because the run's own
     * client reattached to it on another connection
     * ({@link #reattached(String, String)}); removed with the session.
     */
    private final java.util.Set<String> reattachedUnder = ConcurrentHashMap.newKeySet();

    /** Message of a client that disconnected while its model call was in flight. */
    public static final String CANCELLED_BY_DISCONNECT = RunCancelledException.Reason.DISCONNECT.message();
    /** Message of a model call an operator cancelled through the admin plane. */
    public static final String CANCELLED_BY_OPERATOR = RunCancelledException.Reason.OPERATOR.message();
    /** Message of a model call the idle-session sweep cancelled. */
    public static final String CANCELLED_BY_SWEEP = RunCancelledException.Reason.SWEEP.message();

    /** Serialises {@link #endCancelledCall()} with the terminal calls that consult it. */
    private final Object cancelledCallLock = new Object();
    /** Set once {@link #endCancelledCall()} wrote the cancelled frame: a later complete() is dropped. */
    private volatile boolean cancelledCallEnded;
    /**
     * Why {@link #cancelInflight(RunCancelledException.Reason)} cut the
     * in-flight model call short, until the turn's terminal frame consumes it.
     * Runtimes complete normally on a caller-initiated cancel; a
     * {@code complete} would present the cut answer as finished, so the first
     * terminal frame after the cancel is sent as the {@code cancelled} frame of
     * this reason instead — to the client and to the run's replay buffer alike.
     */
    private final java.util.concurrent.atomic.AtomicReference<RunCancelledException.Reason> cancelledReason =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * The reason of a {@link #cancelInflight(RunCancelledException.Reason)}
     * that arrived while no model call had published its handle yet;
     * {@link #stream(String)} cancels the call it then publishes under it, so
     * that call ends as cancelled too.
     */
    private final java.util.concurrent.atomic.AtomicReference<RunCancelledException.Reason> pendingCancelReason =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * The metrics layer of the latest model call {@link #stream(String)}
     * composed over this session, or {@code null} before the first. This
     * session writes a cancelled call's terminal under that layer, so it ends
     * the layer as cancelled as it writes it: with no tracing session under
     * this one to meter the turn, the layer would otherwise count the
     * runtime's {@code complete} as an answered prompt, or nothing when the
     * runtime sends no terminal. A layer a terminal already ended ignores it.
     */
    private volatile MetricsCapturingSession callMeter;

    /**
     * Last-activity timestamp (epoch millis), refreshed on every delegated
     * outbound call and on approval routing so {@link #sweepExpired} never
     * reaps a session that is still in use. Package-private volatile so
     * tests can age a session directly.
     */
    volatile long lastActivityMillis = System.currentTimeMillis();

    /**
     * @param delegate     the underlying streaming session
     * @param runtime    the resolved AI support implementation
     * @param systemPrompt the system prompt from {@code @AiEndpoint}
     * @param model        the model name (may be null for provider default)
     * @param interceptors the interceptor chain
     * @param resource     the atmosphere resource for this client
     */
    public AiStreamingSession(StreamingSession delegate, AgentRuntime runtime,
                              String systemPrompt, String model,
                              List<AiInterceptor> interceptors,
                              AtmosphereResource resource) {
        this(delegate, runtime, systemPrompt, model, interceptors, resource, null,
                null, List.of(), List.of(), AiMetrics.NOOP, null);
    }

    /**
     * @param delegate     the underlying streaming session
     * @param runtime    the resolved AI support implementation
     * @param systemPrompt the system prompt from {@code @AiEndpoint}
     * @param model        the model name (may be null for provider default)
     * @param interceptors the interceptor chain
     * @param resource     the atmosphere resource for this client
     * @param memory       conversation memory (may be null if disabled)
     */
    public AiStreamingSession(StreamingSession delegate, AgentRuntime runtime,
                              String systemPrompt, String model,
                              List<AiInterceptor> interceptors,
                              AtmosphereResource resource,
                              AiConversationMemory memory) {
        this(delegate, runtime, systemPrompt, model, interceptors, resource, memory,
                null, List.of(), List.of(), AiMetrics.NOOP, null);
    }

    /**
     * Full constructor with tools, guardrails, context providers, and metrics.
     */
    public AiStreamingSession(StreamingSession delegate, AgentRuntime runtime,
                              String systemPrompt, String model,
                              List<AiInterceptor> interceptors,
                              AtmosphereResource resource,
                              AiConversationMemory memory,
                              ToolRegistry toolRegistry,
                              List<AiGuardrail> guardrails,
                              List<ContextProvider> contextProviders) {
        this(delegate, runtime, systemPrompt, model, interceptors, resource, memory,
                toolRegistry, guardrails, contextProviders, AiMetrics.NOOP, null);
    }

    /**
     * Full constructor with metrics and structured output.
     */
    public AiStreamingSession(StreamingSession delegate, AgentRuntime runtime,
                              String systemPrompt, String model,
                              List<AiInterceptor> interceptors,
                              AtmosphereResource resource,
                              AiConversationMemory memory,
                              ToolRegistry toolRegistry,
                              List<AiGuardrail> guardrails,
                              List<ContextProvider> contextProviders,
                              AiMetrics metrics,
                              Class<?> responseType) {
        this.delegate = delegate;
        this.runtime = runtime;
        this.systemPrompt = systemPrompt != null ? systemPrompt : "";
        this.model = model;
        this.interceptors = interceptors != null ? interceptors : List.of();
        this.resource = resource;
        this.runResource = RunScopedResource.of(resource);
        this.memory = memory;
        this.toolRegistry = toolRegistry;
        this.guardrails = guardrails != null ? guardrails : List.of();
        this.endpointScopes = this.guardrails.stream()
                .filter(PolicyAsGuardrail.class::isInstance)
                .map(g -> ((PolicyAsGuardrail) g).policy())
                .filter(ScopePolicy.class::isInstance)
                .toList();
        this.contextProviders = contextProviders != null ? contextProviders : List.of();
        this.metrics = org.atmosphere.ai.jfr.CompositeAiMetrics.withJfr(
                metrics != null ? metrics : AiMetrics.NOOP);
        this.responseType = responseType;
    }

    /**
     * Register a session as an active session for its resource. Called by the
     * handler after construction so approval responses can be routed to it.
     * Multiple sessions may be registered under the same UUID (overlapping
     * prompts on one resource); each registration appends to the list.
     *
     * @param session the session to register
     */
    public static void registerActive(AiStreamingSession session) {
        var uuid = session.resource.uuid();
        if (uuid != null) {
            session.lastActivityMillis = System.currentTimeMillis();
            ACTIVE_SESSIONS
                    .computeIfAbsent(uuid, k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                    .add(session);
            StreamingSessionSweeper.ensureStarted();
        }
    }

    /**
     * Remove sessions whose last activity is older than {@code ttlMs}.
     * Invoked by {@link StreamingSessionSweeper} so a prompt whose runtime
     * never fires a terminal event — or whose disconnect the container never
     * delivered — cannot grow the process-global active map without bound
     * (Correctness Invariant #3). A reaped session gets the same treatment
     * as the disconnect path: {@link #cancelInflight()} aborts the upstream
     * LLM call and releases parked approval futures, and the terminate hooks
     * fire so session-scoped resources are closed (Invariant #2). Live
     * sessions are safe: the TTL clock refreshes on every outbound frame and
     * on approval routing, and pending approvals time out after minutes, not
     * the 30-minute default TTL.
     *
     * <p>A turn whose {@code @Prompt} method returned with the session open
     * ({@link #promptReturnedOpen()}) is reached through its run, also once a
     * lost connection took it out of the active sessions: it is ended with
     * the {@code cancelled} frame of the sweep when idle longer than
     * {@code ttlMs}, and with that of {@link RunCancelledException.Reason#TIMEOUT}
     * once open longer than {@code ttlMs} after that return, however often it
     * writes.</p>
     *
     * @param ttlMs the idle TTL in milliseconds; also how long a turn may stay
     *              open after its {@code @Prompt} method returned
     * @return the number of sessions removed
     */
    static int sweepExpired(long ttlMs) {
        var now = System.currentTimeMillis();
        pruneCancelledTurns(now, false);
        var cutoff = now - ttlMs;
        var removed = 0;
        for (var entry : ACTIVE_SESSIONS.entrySet()) {
            var sessions = entry.getValue();
            for (var session : sessions) {
                var reason = expiry(session, cutoff);
                if (reason == null || !sessions.remove(session)) {
                    continue;
                }
                removed++;
                try {
                    session.cancelInflight(reason);
                } catch (RuntimeException e) {
                    logger.trace("cancelInflight threw during TTL sweep for {}: {}",
                            entry.getKey(), e.getMessage(), e);
                }
                session.fireTerminate();
                logger.debug("Swept idle AI session for resource {}", entry.getKey());
            }
            if (sessions.isEmpty()) {
                // Only remove the outer entry if the list is still empty — a
                // concurrent registerActive may have appended in between.
                ACTIVE_SESSIONS.remove(entry.getKey(), sessions);
            }
        }
        return removed + sweepRunSessions(cutoff);
    }

    /**
     * The part of {@link #sweepExpired} that reaches turns through their run:
     * a turn left open past its idle TTL or its lifetime after the
     * {@code @Prompt} return ({@code cutoff} for both) is ended, and the
     * entry of a session whose turn ended, or whose run is no longer live, is
     * dropped.
     */
    private static int sweepRunSessions(long cutoff) {
        var removed = 0;
        for (var entry : RUN_SESSIONS.entrySet()) {
            var session = entry.getValue();
            // The run is in the registry of the session's own application.
            var registry = session.runRegistry();
            if (session.terminated.get()) {
                RUN_SESSIONS.remove(entry.getKey(), session);
                continue;
            }
            if (!session.promptReturnedOpen) {
                if (registry.lookup(entry.getKey()).isEmpty()) {
                    // Its run ended (or another registry holds it): nothing reaches it through the run.
                    RUN_SESSIONS.remove(entry.getKey(), session);
                }
                continue;
            }
            var reason = expiry(session, cutoff);
            if (reason == null) {
                continue;
            }
            removed++;
            try {
                session.cancelInflight(reason);
            } catch (RuntimeException e) {
                logger.trace("cancelInflight threw during TTL sweep for run {}: {}",
                        entry.getKey(), e.getMessage(), e);
            }
            session.fireTerminate();
            removeActiveSession(session);
            RUN_SESSIONS.remove(entry.getKey(), session);
            logger.debug("Swept AI session of run {} left open after its @Prompt returned ({})",
                    entry.getKey(), reason.wire());
        }
        return removed;
    }

    /** Whether the run {@code runId} reaches a session through the run map. Visible for testing. */
    static boolean reachableThroughRun(String runId) {
        return RUN_SESSIONS.containsKey(runId);
    }

    /**
     * Why the sweep ends {@code session}, or {@code null} while it may go on:
     * idle since before {@code cutoff}, or left open by its {@code @Prompt}
     * method since before it.
     */
    private static RunCancelledException.Reason expiry(AiStreamingSession session, long cutoff) {
        // A turn waiting for a human's answer (HumanDesk) writes nothing while it
        // waits, yet is in use: its question's own deadline, never longer than
        // the turn's, ends the wait, and the idle clock restarts when it ends.
        if (session.lastActivityMillis < cutoff && session.pendingHumanInputs.isEmpty()) {
            return RunCancelledException.Reason.SWEEP;
        }
        if (session.promptReturnedOpen && session.promptReturnedAtMillis < cutoff) {
            return RunCancelledException.Reason.TIMEOUT;
        }
        return null;
    }

    /**
     * Try to resolve an approval message against every session currently
     * registered for the given resource UUID. Walks the list in registration
     * order and short-circuits only on
     * {@link ApprovalRegistry.ResolveResult#RESOLVED} so a newer session whose
     * registry does not own the pending ID cannot swallow the message before
     * an older overlapping session has a chance to claim it.
     *
     * @param resourceUuid the atmosphere resource UUID
     * @param message      the incoming approval message
     * @return {@code true} iff some session's registry owned the pending ID and
     *     completed the approval future
     */
    public static boolean tryResolveApprovalForResource(String resourceUuid, String message) {
        if (resourceUuid == null) {
            return false;
        }
        var sessions = ACTIVE_SESSIONS.get(resourceUuid);
        if (sessions == null) {
            return false;
        }
        for (var session : sessions) {
            if (session.approvalRegistry.resolve(message) == ApprovalRegistry.ResolveResult.RESOLVED) {
                session.lastActivityMillis = System.currentTimeMillis();
                return true;
            }
        }
        return false;
    }

    /**
     * Take an approval response another node relayed
     * ({@link org.atmosphere.ai.approval.ClusterApprovalRelay}) as an answer
     * from {@code answerer}, when a session registered in this JVM for the
     * application {@code config} belongs to waits for it.
     *
     * <p>The answerer is checked before anything is resolved, so an answer
     * from anyone else, malformed or not, leaves the approval pending for the
     * run's owner: it must be the session's {@link #runPrincipal()}, by the
     * rule an answer to a {@code HumanDesk} question follows
     * ({@link org.atmosphere.ai.human.HumanInputs.Answerer#ownsRun}). A session
     * with no declared principal is answered by nobody here, only on its own
     * connection ({@link #tryResolveApprovalForResource}). The sessions of
     * another application in the JVM are never looked at: each authenticates
     * its own users.</p>
     *
     * @param config   the configuration of the application the relay belongs to
     * @param message  the approval response, as it arrived on the other node
     * @param answerer who sent it, as that node authenticated them
     * @return {@code true} iff the answer was taken and completed the approval
     */
    public static boolean tryResolveRelayedApproval(org.atmosphere.cpr.AtmosphereConfig config, String message,
                                                    org.atmosphere.ai.human.HumanInputs.Answerer answerer) {
        java.util.Objects.requireNonNull(answerer, "answerer");
        var approvalId = ApprovalRegistry.approvalIdOf(message).orElse(null);
        if (config == null || approvalId == null) {
            return false;
        }
        for (var sessions : ACTIVE_SESSIONS.values()) {
            for (var session : sessions) {
                if (!session.approvalRegistry.isPending(approvalId) || !session.belongsTo(config)) {
                    continue;
                }
                if (!answerer.ownsRun(session.runPrincipal, uuid -> servesConnection(uuid, session))) {
                    logger.warn("Relayed answer to approval {} refused: {} may not answer it; it stays pending",
                            approvalId, answerer.principal());
                    continue;
                }
                if (session.approvalRegistry.resolve(message) == ApprovalRegistry.ResolveResult.RESOLVED) {
                    session.lastActivityMillis = System.currentTimeMillis();
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether this session serves a connection of the application {@code config} belongs to. */
    private boolean belongsTo(org.atmosphere.cpr.AtmosphereConfig config) {
        return resource != null && resource.getAtmosphereConfig() == config;
    }

    /**
     * Remove every session registered for a given resource UUID and cancel its
     * in-flight model call at once. Equivalent to
     * {@link #removeAllForResource(String, java.time.Duration)} with no grace.
     *
     * @param resourceUuid the atmosphere resource UUID (may be null)
     */
    public static void removeAllForResource(String resourceUuid) {
        removeAllForResource(resourceUuid, java.time.Duration.ZERO);
    }

    /**
     * Remove every session registered for a given resource UUID. Called by
     * {@code AiEndpointHandler#handleDisconnect} when the underlying socket
     * is going away.
     *
     * <p>A session whose run a client can reattach to (the run is live in the
     * {@link org.atmosphere.ai.resume.RunRegistry}) is detached for
     * {@code grace}, bounded by the registry TTL: the run keeps going into its
     * replay buffer, and its model call is cancelled when the grace expires
     * unless a client reattached meanwhile
     * ({@link org.atmosphere.ai.resume.RunDisconnectGrace}). Every other
     * session — and every session when {@code grace} is zero — has
     * {@link #cancelInflight()} fired at once, so any in-flight LLM call is
     * aborted (refunding tokens for a client that is no longer listening) and
     * any virtual thread parked on a {@code @RequiresApproval} future unblocks
     * instead of waiting out its 5-minute timeout. A cancelled call ends with
     * the {@code cancelled} frame of {@link RunCancelledException.Reason#DISCONNECT}
     * (Correctness Invariant #2).</p>
     *
     * <p>A session registered under the connection only because its run's
     * own client reattached on it ({@link #reattached(String, String)}) is
     * neither detached nor cancelled: that registration is dropped, and the
     * run goes on while the connection it started on is live.</p>
     *
     * @param resourceUuid the atmosphere resource UUID (may be null)
     * @param grace        how long a reattachable run keeps going; zero cancels at once
     * @return the ids of the runs detached rather than cancelled
     */
    public static List<String> removeAllForResource(String resourceUuid, java.time.Duration grace) {
        if (resourceUuid == null) {
            return List.of();
        }
        var sessions = ACTIVE_SESSIONS.remove(resourceUuid);
        if (sessions == null) {
            return List.of();
        }
        var detached = new java.util.ArrayList<String>();
        for (var session : sessions) {
            // A session its run's client reattached to on this connection is
            // no longer registered under it, and nothing more: the connection
            // the run started on may still be live. The reattach's own
            // listener detaches the run again or cancels it when nobody is
            // left listening and that connection is gone too.
            if (session.reattachedUnder.remove(resourceUuid)) {
                continue;
            }
            try {
                var detachedRun = session.detachForReattach(grace);
                if (detachedRun != null) {
                    detached.add(detachedRun);
                } else {
                    session.cancelInflight(RunCancelledException.Reason.DISCONNECT);
                }
            } catch (RuntimeException e) {
                // Best-effort cleanup. Swallowing here would violate the
                // project's no-swallow rule, so log at TRACE — the disconnect
                // path is already past the point where errors can be returned
                // to the client.
                logger.trace("cancelInflight threw during disconnect cleanup for {}: {}",
                        resourceUuid, e.getMessage(), e);
            }
        }
        return List.copyOf(detached);
    }

    /**
     * The run registry the session's run was registered in
     * ({@link #setRunId(String, org.atmosphere.ai.resume.RunRegistry)}), else
     * that of the application its resource belongs to, else the process
     * default: the registry the handler registered the run in, so the sweep and
     * a detach find the run where it is.
     */
    public org.atmosphere.ai.resume.RunRegistry runRegistry() {
        var registeredIn = this.runRegistry;
        if (registeredIn != null) {
            return registeredIn;
        }
        return org.atmosphere.ai.resume.RunRegistries.of(
                resource != null ? resource.getAtmosphereConfig() : null);
    }

    /**
     * Detach this session's run for {@code grace} when a client can reattach
     * to it: the run is registered and still live. A run a reattached client
     * already listens to is kept going without a grace.
     *
     * @return the run id when the run was detached or is listened to,
     *         {@code null} when the caller must cancel it now
     */
    private String detachForReattach(java.time.Duration grace) {
        var id = this.runId;
        if (id == null || grace == null || grace.isZero() || grace.isNegative()) {
            return null;
        }
        var registry = runRegistry();
        var run = registry.lookup(id);
        if (run.isEmpty()) {
            return null;
        }
        var buffer = run.get().replayBuffer();
        var bounded = grace.compareTo(registry.ttl()) > 0 ? registry.ttl() : grace;
        // A client that already reattached on a new connection (the loss of this
        // one was noticed late) is listening: no grace runs while it does.
        return org.atmosphere.ai.resume.RunDisconnectGrace.detach(id, bounded,
                () -> cancelInflight(RunCancelledException.Reason.DISCONNECT),
                () -> buffer.subscriberCount() > 0) ? id : null;
    }

    /**
     * Abort the in-flight LLM call (if any) and release every pending tool
     * approval registered on this session. Called from the disconnect cleanup
     * path so the upstream HTTP request to the model provider is cancelled
     * — refunding tokens for a client who has gone away — and any virtual
     * thread parked on {@link ApprovalRegistry#awaitApproval} unblocks
     * immediately with a denial outcome instead of waiting out its
     * per-approval timeout.
     *
     * <p>Idempotent: subsequent calls are no-ops once {@link ExecutionHandle}
     * is done. Safe to invoke from any thread.</p>
     */
    public void cancelInflight() {
        cancelInflight(RunCancelledException.Reason.CALLER);
    }

    /**
     * {@link #cancelInflight()}, ending a model call it cuts short with the
     * {@code cancelled} frame of {@code reason} rather than the
     * {@code complete} the runtime sends on a cancel. A call that already
     * finished is not cut short, and its turn ends as it did.
     *
     * <p>With no model call in flight, as when the {@code @Prompt} method
     * writes the reply itself or returned leaving it to other threads, the
     * turn is ended here with that {@code cancelled} frame when nothing else
     * would end it: for a session that broadcasts its turn to a room
     * ({@link StreamingSessions#startRoomBroadcast}), and for any session
     * whose {@code @Prompt} method returned with the session still open
     * ({@link #promptReturnedOpen()}), when its prompter is gone
     * ({@link RunCancelledException.Reason#DISCONNECT}: it left, or its grace
     * expired), an operator cancelled the turn
     * ({@link RunCancelledException.Reason#OPERATOR}), or the idle sweep reaps
     * the session ({@link RunCancelledException.Reason#SWEEP}, or
     * {@link RunCancelledException.Reason#TIMEOUT} for a turn open past its
     * lifetime after the {@code @Prompt} return). The room, the
     * client and the run's replay are told the run was cut short, the session
     * is closed, and what is sent on it after that is dropped. A model call in
     * flight ends the turn with that frame itself.</p>
     *
     * @param reason why the call is cancelled
     */
    public void cancelInflight(RunCancelledException.Reason reason) {
        java.util.Objects.requireNonNull(reason, "reason");
        // Set the latch BEFORE reading currentHandle so that a concurrent
        // stream() VT publishing its handle after this read still observes
        // the cancel intent and self-cancels post-publish. The reason is
        // recorded before the latch, so the stream() that sees the latch
        // sees the reason. The caller's own cancel only cuts a call short: a
        // later reason that ends the turn (the prompter gone, an operator,
        // the sweep) takes its place, so the method returning open still ends
        // the turn for it; any other first reason is kept.
        var effective = pendingCancelReason.accumulateAndGet(reason, (first, next) ->
                first == null || first == RunCancelledException.Reason.CALLER ? next : first);
        cancelPending.set(true);
        if (effective != RunCancelledException.Reason.CALLER) {
            // The turn is cancelled: what its @Prompt method has yet to start
            // (a delegation, a tool, an approval, a model call) must not start.
            recordCancelledTurn(sessionId());
            // What waits inside the turn for a human (a HumanDesk question) is
            // withdrawn, never answered: nobody is left to answer it.
            for (var listener : turnCancelListeners) {
                try {
                    listener.accept(effective);
                } catch (RuntimeException e) {
                    logger.warn("A turn-cancel listener of session {} failed: {}", sessionId(), e.toString(), e);
                }
            }
        }
        var handle = this.currentHandle;
        var inFlight = handle != null && !handle.isDone();
        logger.debug("Cancel ({}) of session {}: model call in flight: {}", reason, sessionId(), inFlight);
        if (inFlight) {
            // Before the cancel: a runtime completes the session from inside it.
            cancelledReason.compareAndSet(null, reason);
            handle.cancel();
        }
        int cancelledApprovals = approvalRegistry.cancelAllPending();
        if (cancelledApprovals > 0 && logger.isDebugEnabled()) {
            logger.debug("Disconnect cancelled {} pending approval(s) for resource {}",
                    cancelledApprovals, resource != null ? resource.uuid() : "null");
        }
        if (!inFlight && endsTurnOnCancel(effective)
                && (effective != RunCancelledException.Reason.DISCONNECT
                        || promptReturnedOpen || broadcastsToRoom())) {
            // No model call is left to end the turn: end it now, so the client
            // learns of the cancel at once rather than when the @Prompt method
            // next calls stream(); what the method still sends is dropped. A
            // prompter that left a unicast turn has no client to tell: its run
            // records what the method still writes and ends when it returns.
            endCancelledTurn(effective);
        }
    }

    /**
     * Tell {@code listener} the reason of a cancel that ends this turn (the
     * prompter gone for good, an operator, the idle sweep, the endpoint torn
     * down); a {@link RunCancelledException.Reason#CALLER} cancel only cuts a
     * model call short and is not told. Not told of a cancel that came before.
     *
     * @param listener told the reason, on the cancelling thread; must not block
     * @return removes the listener; the caller runs it when its wait ends
     */
    public Runnable onTurnCancelled(java.util.function.Consumer<RunCancelledException.Reason> listener) {
        java.util.Objects.requireNonNull(listener, "listener");
        turnCancelListeners.add(listener);
        return () -> turnCancelListeners.remove(listener);
    }

    /**
     * Withdraw what waits inside this turn for a human ({@code HumanDesk}
     * questions) for {@code reason} without cancelling the turn: the endpoint
     * that runs it is torn down, and nobody can answer through it any more.
     *
     * @param reason why the waits end
     */
    public void withdrawHumanWaits(RunCancelledException.Reason reason) {
        java.util.Objects.requireNonNull(reason, "reason");
        for (var listener : turnCancelListeners) {
            try {
                listener.accept(reason);
            } catch (RuntimeException e) {
                logger.warn("A turn-cancel listener of session {} failed: {}", sessionId(), e.toString(), e);
            }
        }
    }

    /**
     * Why this session's turn was cancelled, when a cancel ended it
     * ({@link #isTurnCancelled()}); empty otherwise.
     */
    public java.util.Optional<RunCancelledException.Reason> turnCancelReason() {
        var reason = pendingCancelReason.get();
        return isTurnCancelled() ? java.util.Optional.ofNullable(reason) : java.util.Optional.empty();
    }

    /**
     * Declare the principal the run of this turn belongs to (the
     * {@code @AiEndpoint} run owner): who may answer what the turn asks a
     * human ({@code HumanDesk}), and its tool approvals when the answer is
     * relayed from another node ({@link #tryResolveRelayedApproval}). Declared
     * before the session is registered ({@link #registerActive}).
     *
     * @param principal the run's principal, or {@code null} for none declared
     */
    public void setRunPrincipal(String principal) {
        this.runPrincipal = principal;
    }

    /** The principal declared by {@link #setRunPrincipal}, if any. */
    public java.util.Optional<String> runPrincipal() {
        return java.util.Optional.ofNullable(runPrincipal);
    }

    /**
     * Let the run of this turn park on a human's question that outlives the
     * turn ({@code HumanDesk}), at {@code site}. Only the endpoint calls it,
     * for a drive of a durable run that may park (its first drive, or the
     * wake or restore drive of a run that parked) whose {@code @Prompt}
     * method it dispatches itself; a session it was not called on never parks.
     *
     * @param site where the run parks
     */
    public void allowParking(org.atmosphere.ai.resume.ParkSite site) {
        this.parkSite = java.util.Objects.requireNonNull(site, "site");
    }

    /** Where the run of this turn may park, when the endpoint allowed it ({@link #allowParking}). */
    public java.util.Optional<org.atmosphere.ai.resume.ParkSite> parkSite() {
        return java.util.Optional.ofNullable(parkSite);
    }

    /**
     * The run of this turn parked on a human's question: from now on what the
     * turn sends, emits or ends with is dropped, and a model call it starts
     * ({@link #stream}) or a handoff throws
     * {@link org.atmosphere.ai.human.HumanInputParked}. Sticky. The run's
     * replay buffer is left open: the run is not over.
     */
    public void enterParked() {
        parked = true;
    }

    /** Whether the run of this turn parked ({@link #enterParked}). */
    public boolean isParked() {
        return parked;
    }

    /**
     * Whether this turn ended: it completed, failed, was handed off, timed
     * out, or parked. Its deadline is gone with it
     * ({@link #turnDeadline()} is empty), so this, not the deadline, tells a
     * turn that ended from one that never had a deadline.
     */
    public boolean isTurnEnded() {
        return terminated.get();
    }

    /**
     * The parked turn leaves every place a live turn is reached through: its
     * connections, its run id and its deadline, without a frame, its
     * session-scoped resources closed, and its endpoint's own hold on it
     * dropped ({@link org.atmosphere.ai.resume.ParkSite#detach()}). The run
     * stays registered with its buffer open; a later drive of its body serves
     * it.
     */
    public void detachParked() {
        fireTerminate();
        removeActiveSession(this);
        var site = parkSite;
        if (site != null && site.detach() != null) {
            try {
                site.detach().run();
            } catch (RuntimeException e) {
                logger.warn("Run {}: its endpoint could not let go of its parked turn: {}", runId, e.toString(), e);
            }
        }
    }

    /**
     * This drive of a run that parked repeats, from the top, what its earlier
     * drive sent before the question {@code requestId}, whose answer woke it:
     * what it sends is dropped until its body reaches that question again
     * ({@link #answerReplayed}) or asks a question live ({@link #unmute()}).
     * The run's end, complete or error, always gets through.
     */
    public void muteUntilAnswered(String requestId) {
        this.mutedUntil = java.util.Objects.requireNonNull(requestId, "requestId");
    }

    /**
     * The body read back the recorded answer to {@code requestId}: when that
     * is the question whose answer woke this drive, what it sends from now on
     * reaches the run.
     */
    public void answerReplayed(String requestId) {
        if (requestId != null && requestId.equals(mutedUntil)) {
            mutedUntil = null;
        }
    }

    /**
     * What this drive sends reaches the run again, whatever it was muted until:
     * its body asks a question live, so it went past what the earlier drive
     * sent (it reached a new question, or took another path).
     */
    public void unmute() {
        if (mutedUntil != null) {
            logger.debug("Run {}: its body asks a question live; what it sends is no longer dropped", runId);
            mutedUntil = null;
        }
    }

    /** Whether what this drive sends is dropped until its body reaches the question that woke it. */
    public boolean isMuted() {
        return mutedUntil != null;
    }

    /** Throw the park signal when the run parked: a call that would start work must not. */
    private void refuseWhenParked() {
        if (parked) {
            throw org.atmosphere.ai.human.HumanInputParked.signal();
        }
    }

    /**
     * Whether {@code session} is registered as a session of the connection
     * {@code resourceUuid} now: the connection that started its turn, or the one
     * a reloaded client reattached its run to. The connection an approval
     * answer of the session is routed from.
     *
     * @param resourceUuid the connection's uuid
     * @param session      the session
     */
    public static boolean servesConnection(String resourceUuid, AiStreamingSession session) {
        if (resourceUuid == null || session == null) {
            return false;
        }
        var sessions = ACTIVE_SESSIONS.get(resourceUuid);
        return sessions != null && sessions.contains(session);
    }

    /** Whether this session's turn is broadcast to a room rather than to its prompter only. */
    private boolean broadcastsToRoom() {
        var id = sessionId();
        return id != null && DefaultStreamingSession.deliveryForSession(id)
                .map(DefaultStreamingSession.Delivery::toRoom)
                .orElse(false);
    }

    /**
     * End a turn no model call is left to end with the {@code cancelled} frame
     * of {@code reason}, unless it already ended or the cancel is the caller's
     * own ({@link RunCancelledException.Reason#CALLER}, which only cuts a call
     * short). The reason is recorded first, so a {@code complete()} racing
     * this on the {@code @Prompt}'s thread ends the turn as cancelled too; the
     * run's capture writes one terminal frame either way.
     */
    private void endCancelledTurn(RunCancelledException.Reason reason) {
        if (!endsTurnOnCancel(reason)) {
            return;
        }
        cancelledReason.compareAndSet(null, reason);
        turnEndedByCancel = true;
        error(new RunCancelledException(reason));
    }

    /**
     * {@inheritDoc}
     *
     * <p>{@code true} once {@link #cancelInflight(RunCancelledException.Reason)}
     * was called for a reason other than
     * {@link RunCancelledException.Reason#CALLER}.</p>
     */
    @Override
    public boolean isTurnCancelled() {
        var reason = pendingCancelReason.get();
        return cancelPending.get() && reason != null && reason != RunCancelledException.Reason.CALLER;
    }

    /** Whether a cancel for {@code reason} ends a turn no model call is left to end. */
    private boolean endsTurnOnCancel(RunCancelledException.Reason reason) {
        return reason != null && reason != RunCancelledException.Reason.CALLER && !terminated.get();
    }

    /**
     * The {@code @AiEndpoint} handler reports that the {@code @Prompt} method
     * of this session's turn returned with the session still open: what it
     * started on other threads (a model call streaming on a thread of its own,
     * the callbacks of an asynchronous client) writes the rest of the reply,
     * and the run goes on until the session's own terminal frame. A
     * {@link #cancelInflight(RunCancelledException.Reason)} for the prompter
     * gone, an operator or the idle sweep that finds no model call in flight
     * then ends the turn with the {@code cancelled} frame, so the run does not
     * outlive its prompter; so does the sweep, with the {@code cancelled}
     * frame of {@link RunCancelledException.Reason#TIMEOUT}, once the turn is
     * open longer than the session TTL after this call, however often it
     * writes. Terminal calls made after the turn ended are dropped, so its
     * metrics and tracing record one end.
     */
    public void promptReturnedOpen() {
        promptReturnedAtMillis = System.currentTimeMillis();
        promptReturnedOpen = true;
        // A prompter that went for good, an operator or the sweep while the
        // method still ran ended the turn at once (cancelInflight); this ends
        // it should that not have happened: nothing would call for its end again.
        var current = this.currentHandle;
        if (cancelPending.get() && (current == null || current.isDone())) {
            endCancelledTurn(pendingCancelReason.get());
        }
    }

    /** The deadlines of the turns that have one ({@link #setTurnDeadline}), by session id. */
    private static final ConcurrentHashMap<String, java.time.Instant> TURN_DEADLINES = new ConcurrentHashMap<>();

    /**
     * The deadline of the turn of session {@code sessionId}, if it has one
     * (see {@link StreamingSession#turnDeadline()}).
     *
     * @param sessionId the session id of the turn, may be {@code null}
     */
    public static java.util.Optional<java.time.Instant> turnDeadline(String sessionId) {
        return sessionId == null ? java.util.Optional.empty()
                : java.util.Optional.ofNullable(TURN_DEADLINES.get(sessionId));
    }

    @Override
    public java.util.Optional<java.time.Instant> turnDeadline() {
        return turnDeadline(sessionId());
    }

    /**
     * Whether the approval {@code approvalId} of run {@code runId} still waits
     * for its answer: a reattached client is shown its card only then.
     *
     * @param runId      the run
     * @param approvalId the approval's id
     */
    public static boolean approvalPending(String runId, String approvalId) {
        if (runId == null || approvalId == null) {
            return false;
        }
        var session = RUN_SESSIONS.get(runId);
        return session != null && !session.terminated.get() && session.approvalRegistry.isPending(approvalId);
    }

    /**
     * Whether the human input question {@code requestId} the turn of run
     * {@code runId} asked ({@code HumanDesk}) still waits for its answer: a
     * reattached client is shown its card only then.
     *
     * @param runId     the run
     * @param requestId the question's request id
     */
    public static boolean humanInputPending(String runId, String requestId) {
        if (runId == null || requestId == null) {
            return false;
        }
        var session = RUN_SESSIONS.get(runId);
        return session != null && !session.terminated.get() && session.pendingHumanInputs.contains(requestId);
    }

    /**
     * Whether a turn whose streaming session is {@code sessionId} waits for a
     * human's answer ({@link #awaitingHumanInput}): the idle sweep of the
     * streaming sessions leaves that session open, so the reply the answer
     * lets the turn write still reaches its client. Scans the registered turns;
     * called by the sweep only for a session it found idle.
     *
     * @param sessionId the streaming session's id
     */
    static boolean awaitsHumanInput(String sessionId) {
        if (sessionId == null) {
            return false;
        }
        for (var sessions : ACTIVE_SESSIONS.values()) {
            for (var session : sessions) {
                if (!session.pendingHumanInputs.isEmpty() && sessionId.equals(session.sessionId())) {
                    return true;
                }
            }
        }
        for (var session : RUN_SESSIONS.values()) {
            if (!session.pendingHumanInputs.isEmpty() && sessionId.equals(session.sessionId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Note that this turn waits for the answer to the human input question
     * {@code requestId} ({@link #humanInputPending}). While the note is held the
     * idle sweep leaves the session alone ({@link #sweepExpired}): the wait
     * writes nothing, and its question's deadline bounds it.
     *
     * @param requestId the question's request id
     * @return ends the note and restarts the session's idle clock; the asker
     *         runs it when the question ends
     */
    public Runnable awaitingHumanInput(String requestId) {
        java.util.Objects.requireNonNull(requestId, "requestId");
        lastActivityMillis = System.currentTimeMillis();
        pendingHumanInputs.add(requestId);
        return () -> {
            lastActivityMillis = System.currentTimeMillis();
            pendingHumanInputs.remove(requestId);
        };
    }

    /**
     * The run {@code runId}'s own client reattached to it on the connection
     * {@code resourceUuid} (its tracking id, or a reloaded page's new one):
     * the run's session, while its turn goes on, is registered under that
     * connection as under the one that started it. An operator's cancel
     * addressed to that connection (the admin plane's
     * {@code cancel-inflight}) and approval responses arriving on it reach
     * the session. A connection other than the one that started the run
     * departing drops its registration and nothing more: the run's end is
     * the business of the connection it started on, and of the reattach's
     * own listener, which detaches the run again (a lost connection) or
     * cancels it (a leave) when nobody else listens and the connection it
     * started on is gone too. The registration goes when the turn ends or
     * that connection departs.
     *
     * @param runId        the run reattached to
     * @param resourceUuid the tracking id of the connection it reattached on
     */
    public static void reattached(String runId, String resourceUuid) {
        if (runId == null || resourceUuid == null) {
            return;
        }
        var session = RUN_SESSIONS.get(runId);
        if (session == null || session.terminated.get() || session.resource == null) {
            return;
        }
        session.lastActivityMillis = System.currentTimeMillis();
        if (!resourceUuid.equals(session.resource.uuid())) {
            session.reattachedUnder.add(resourceUuid);
        }
        ACTIVE_SESSIONS.computeIfAbsent(resourceUuid, k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                .addIfAbsent(session);
        StreamingSessionSweeper.ensureStarted();
        if (session.terminated.get()) {
            // The turn ended meanwhile: its terminal path may have run before this registration.
            removeActiveSession(session);
        }
    }

    /**
     * @param resourceUuid the atmosphere resource UUID
     * @return {@code true} if at least one {@link AiStreamingSession} is
     *     registered for that uuid — the run's own client reattached on it
     *     included ({@link #reattached(String, String)}); {@code false}
     *     otherwise. Used by the admin
     *     {@code cancel-inflight} endpoint to distinguish "no such session"
     *     (404) from "session present, cancellation fired" (200).
     */
    public static boolean resourceHasActiveSessions(String resourceUuid) {
        if (resourceUuid == null) {
            return false;
        }
        var sessions = ACTIVE_SESSIONS.get(resourceUuid);
        return sessions != null && !sessions.isEmpty();
    }

    /**
     * Cancel the in-flight LLM call on every session registered for
     * {@code resourceUuid} WITHOUT removing them from the active map. Used by
     * the admin {@code POST /sessions/{uuid}/cancel-inflight} endpoint when
     * an operator wants to abort the upstream call (refunding tokens,
     * releasing approval futures) but keep the socket open for the next
     * turn.
     *
     * <p>A session the run's own client reattached to on that connection is
     * registered under it ({@link #reattached(String, String)}), so the cancel
     * reaches it there too.</p>
     *
     * <p>Contrast with {@link #removeAllForResource} which is fired from the
     * full disconnect path — that variant cancels AND drops the map entry
     * because the transport itself is going away.</p>
     */
    public static void cancelInflightForResource(String resourceUuid) {
        if (resourceUuid == null) {
            return;
        }
        var sessions = ACTIVE_SESSIONS.get(resourceUuid);
        if (sessions == null) {
            return;
        }
        for (var session : sessions) {
            try {
                session.cancelInflight(RunCancelledException.Reason.OPERATOR);
            } catch (RuntimeException e) {
                logger.trace("cancelInflight threw during admin cancel-inflight for {}: {}",
                        resourceUuid, e.getMessage(), e);
            }
        }
    }

    /**
     * Remove a specific session from the active map on completion/error. Uses
     * identity-checked removal so prompt A finishing after prompt B started on
     * the same resource does not clobber B's mapping. When the list for a UUID
     * becomes empty, the entry is removed from the outer map.
     *
     * @param session the session to remove (identity-checked)
     */
    public static void removeActiveSession(AiStreamingSession session) {
        if (session == null || session.resource == null) {
            return;
        }
        // Also the connections its run's client reattached on.
        for (var reattachedUuid : session.reattachedUnder) {
            session.reattachedUnder.remove(reattachedUuid);
            removeActiveSession(session, reattachedUuid);
        }
        removeActiveSession(session, session.resource.uuid());
    }

    private static void removeActiveSession(AiStreamingSession session, String uuid) {
        if (uuid == null) {
            return;
        }
        var sessions = ACTIVE_SESSIONS.get(uuid);
        if (sessions == null) {
            return;
        }
        sessions.remove(session);
        if (sessions.isEmpty()) {
            // Only remove the outer entry if the list is still empty — another
            // thread may have appended between the isEmpty check and the remove.
            ACTIVE_SESSIONS.remove(uuid, sessions);
        }
    }

    /** Sets a hook to fire once at the start of the first {@code stream()} call. */
    public void setPreStreamHook(PostPromptHook hook) {
        this.preStreamHook.set(hook);
    }

    /**
     * Set the endpoint-scoped prompt cache policy from {@code @AiEndpoint.promptCache()}.
     * Every request built by this session attaches a {@link org.atmosphere.ai.llm.CacheHint}
     * with the given policy to the context metadata.
     */
    public void setCachePolicy(org.atmosphere.ai.llm.CacheHint.CachePolicy policy) {
        this.cachePolicy = policy;
    }

    /**
     * Attach an endpoint-level {@link org.atmosphere.ai.cache.ResponseCache}, the
     * websocket-path twin of {@link AiPipeline#setResponseCache}. When set AND the
     * request's {@link org.atmosphere.ai.llm.CacheHint} is opted in, the session
     * consults the cache before calling the runtime; on a miss it wraps the target
     * in a {@link org.atmosphere.ai.cache.CachingStreamingSession} to capture the
     * response for replay.
     *
     * <p>Before this existed the response cache was reachable only from
     * {@code AiPipeline}, so an application that configured
     * {@code atmosphere.ai.cache.semantic=true} got a cache on its
     * {@code @Coordinator}/channel traffic and silently none on its
     * {@code @AiEndpoint} traffic (Correctness Invariant #7).</p>
     *
     * @param cache cache instance, or {@code null} to disable
     * @param ttl   entry TTL; defaults to 5 minutes when {@code null}
     */
    public void setResponseCache(org.atmosphere.ai.cache.ResponseCache cache,
                                 java.time.Duration ttl) {
        this.responseCache = cache;
        if (ttl != null) {
            this.responseCacheTtl = ttl;
        }
    }

    /** The installed endpoint-level response cache, or {@code null} when none. */
    public org.atmosphere.ai.cache.ResponseCache responseCache() {
        return responseCache;
    }

    /**
     * Set the endpoint-scoped per-request retry policy from {@code @AiEndpoint.retry()}.
     * Every context built by this session uses this policy instead of the client-level default.
     */
    public void setRetryPolicy(org.atmosphere.ai.RetryPolicy policy) {
        this.endpointRetryPolicy = policy;
    }

    /**
     * Set the endpoint-scoped structured-output reprompt budget from
     * {@code @AiEndpoint.structuredOutputRetries()}. Applies only to endpoints
     * that declare a typed response; {@code 0} disables the self-healing loop.
     * A per-request {@code ai.structured.retry} metadata override still wins.
     */
    public void setStructuredOutputRetries(int retries) {
        this.endpointStructuredRetries = Math.max(0, retries);
    }

    /**
     * Set the endpoint-scoped per-turn tool cap from
     * {@code @AiEndpoint.maxToolsPerRequest()}. When the registered catalog
     * exceeds the cap, tools are pre-filtered to the most relevant for the
     * message; {@code 0} injects every tool.
     */
    public void setMaxToolsPerRequest(int maxToolsPerRequest) {
        this.endpointMaxToolsPerRequest = Math.max(0, maxToolsPerRequest);
    }

    /**
     * Name the agent this endpoint serves on the lineage entries of its turns
     * when the request carries no {@code ai.agentId} of its own, as
     * {@link AiPipeline#setLineageAgentId(String)} does on the pipeline path
     * (Mode Parity, Invariant #7). Only the lineage record reads it.
     *
     * @param agentId the {@code @Agent} / {@code @Coordinator} name; {@code null}
     *                or blank names none
     */
    public void setLineageAgentId(String agentId) {
        this.lineageAgentId = agentId == null || agentId.isBlank() ? null : agentId;
    }

    /**
     * Read and write the conversation memory under {@code key} rather than the
     * resource's id: a crashed durable run resumed over another connection
     * keeps the history of the connection that started it. Approvals, the
     * active-session registry and the request's identity stay the resource's.
     *
     * @param key the memory key; {@code null} or blank restores the resource's id
     */
    public void setMemoryKey(String key) {
        this.memoryKey = key == null || key.isBlank() ? null : key;
    }

    /**
     * Name {@code id} as the conversation of the turn's request
     * ({@code AiRequest.conversationId()}) rather than the one the resource's
     * request carries: a crashed durable run resumed over another connection
     * stays in the conversation of the connection that started it.
     *
     * @param id the conversation id; {@code null} or blank restores the resource's
     */
    public void setConversationId(String id) {
        this.conversationId = id == null || id.isBlank() ? null : id;
    }

    /** The key the conversation memory is read and written under. */
    private String memoryKey() {
        var key = memoryKey;
        return key != null ? key : resource.uuid();
    }

    /**
     * Install the endpoint-scoped {@link org.atmosphere.ai.intent.IntentRouting}:
     * every admitted turn is routed to a deterministic handler, the LLM, or the
     * human route before dispatch — the same step {@link AiPipeline} runs. An
     * {@link AiInterceptor} may override it per request through the
     * {@code ai.intent.routing} metadata key.
     *
     * @param routing the routing, or {@code null} for none
     */
    public void setIntentRouting(org.atmosphere.ai.intent.IntentRouting routing) {
        this.intentRouting = routing;
    }

    /**
     * Declare when the surface ends this turn on its own — the
     * {@code @AiEndpoint} prompt watchdog. A CONFIRM-tier intent confirmation
     * then waits at most until shortly before it, so an unanswered
     * confirmation escalates to the human route instead of being cut off by
     * the watchdog with no route run; the approval frame advertises the wait
     * actually kept. A tool's approval waits at most until shortly before it
     * too ({@link StreamingSession#turnDeadline()}).
     *
     * @param deadline the deadline, or {@code null} for none
     */
    public void setTurnDeadline(java.time.Instant deadline) {
        this.turnDeadline = deadline;
        var id = sessionId();
        if (id == null) {
            return;
        }
        if (deadline == null || terminated.get()) {
            TURN_DEADLINES.remove(id);
        } else {
            TURN_DEADLINES.put(id, deadline);
        }
    }

    /** The session this one writes to; read by {@link TracingCapturingSession#under}. */
    StreamingSession delegate() {
        return delegate;
    }

    /**
     * Set the endpoint-scoped over-fetch + rerank retrieval policy resolved
     * from {@code org.atmosphere.ai.rag.*} (see {@link RagRetrieval}). With an
     * active reranker each provider fetches {@code k * overfetch} candidates
     * and the reranker scores them back down to {@code k}; {@code null} or a
     * disabled policy restores the legacy fetch-k behavior.
     */
    public void setRagRetrieval(RagRetrieval retrieval) {
        this.ragRetrieval = retrieval != null ? retrieval : RagRetrieval.disabled();
    }

    /**
     * Publish the framework-scoped injectables the endpoint handler collected
     * (live {@code AgentFleet}, {@code AgentIdentity}, {@code AgentState},
     * ...). Threaded into the tool-call loop so {@code @AiTool} methods can
     * declare these types directly — no {@link ThreadLocal} shim. Copied
     * defensively so the handler can mutate its source map without affecting
     * the session. The durable scope of the session's run, when it carries
     * one, stays: replacing the tool injectables never makes a durable run
     * non-durable.
     */
    public void setInjectables(java.util.Map<Class<?>, Object> source) {
        var next = new java.util.LinkedHashMap<Class<?>, Object>(source != null ? source : java.util.Map.of());
        var scope = this.injectables.get(org.atmosphere.ai.resume.DurableRunContext.class);
        if (scope != null) {
            next.putIfAbsent(org.atmosphere.ai.resume.DurableRunContext.class, scope);
        }
        this.injectables = java.util.Map.copyOf(next);
    }

    /**
     * Replace (or add) a single injectable entry, e.g. so {@code @Prompt} can
     * swap a fleet wrapped in a {@code StreamingActivityListener} before tools
     * dispatch. The internal map stays immutable-at-publish via copy-on-write
     * so concurrent tool invocations see a consistent snapshot.
     */
    public void putInjectable(Class<?> key, Object value) {
        var next = new java.util.LinkedHashMap<Class<?>, Object>(this.injectables);
        next.put(key, value);
        this.injectables = java.util.Map.copyOf(next);
    }

    /** Withdraw the instance this session carries for {@code key}, if any. */
    public void removeInjectable(Class<?> key) {
        if (!this.injectables.containsKey(key)) {
            return;
        }
        var next = new java.util.LinkedHashMap<Class<?>, Object>(this.injectables);
        next.remove(key);
        this.injectables = java.util.Map.copyOf(next);
    }

    @Override
    public java.util.Map<Class<?>, Object> injectables() {
        return injectables;
    }

    /** Publish the runId the {@code RunRegistry} assigned on registration. */
    public void setRunId(String runId) {
        setRunId(runId, null);
    }

    /**
     * {@link #setRunId(String)} for a run registered in {@code registry}: the
     * session's sweep and detach look the run up there.
     *
     * @param registry the registry the run was registered in, or {@code null}
     *                 for that of the resource's application
     */
    public void setRunId(String runId, org.atmosphere.ai.resume.RunRegistry registry) {
        this.runRegistry = registry;
        this.runId = runId;
        // Surface the assigned run id to the client as a metadata frame so a
        // reconnect carries it back (X-Atmosphere-Run-Id) and a server with
        // durable runs enabled resumes the in-flight run from its effect journal.
        // The atmosphere.js streaming client captures this key into request.runId
        // and re-sends it as the X-Atmosphere-Run-Id query parameter on reconnect.
        if (runId != null && !runId.isBlank()) {
            // The run reaches its session from now on, until its turn ends.
            if (!terminated.get()) {
                RUN_SESSIONS.put(runId, this);
                if (terminated.get()) {
                    RUN_SESSIONS.remove(runId, this);
                }
            }
            delegate.sendMetadata(
                    org.atmosphere.ai.resume.RunReattachSupport.RUN_ID_HEADER, runId);
        }
    }

    /**
     * Replace the system prompt this session's turn sends the model. The
     * endpoint handler starts the session with the endpoint's system prompt,
     * announces the run, then sets the prompt with the request's resolved
     * facts appended, before the {@code @Prompt} method runs.
     *
     * @param systemPrompt the system prompt; {@code null} for none
     */
    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt != null ? systemPrompt : "";
    }

    @Override
    public java.util.Optional<String> runId() {
        return java.util.Optional.ofNullable(runId);
    }

    /**
     * Admit the turn's inbound user message against the endpoint scope
     * (the {@link ScopePolicy} guardrails) before the {@code @Prompt} method
     * runs. Scope confines what the user asked, so it is decided here, once,
     * rather than on the prompts the method later composes — a coordinator's
     * synthesis prompt quotes agent and web-search output that is not the
     * user's request. The decisions are kept for this session:
     * {@link #stream(String, List)} applies them instead of evaluating the
     * scope guardrails again, the admitted decision to every prompt of the
     * turn and a breach decision to the inbound message it was taken on.
     *
     * @param message the inbound user message
     * @return {@code true} when every scope guardrail admitted the message and
     *         the {@code @Prompt} method may run; {@code false} when one blocked
     *         or rewrote it, or failed — the caller then streams the inbound
     *         message, which renders the recorded block or redirect
     */
    public boolean admitScope(String message) {
        if (endpointScopes.isEmpty()) {
            return true;
        }
        var request = turnRequest(message);
        var decisions = new java.util.IdentityHashMap<AiGuardrail, AiGuardrail.GuardrailResult>();
        for (var guardrail : guardrails) {
            if (!(guardrail instanceof PolicyAsGuardrail wrapper)
                    || !(wrapper.policy() instanceof ScopePolicy)) {
                continue;
            }
            AiGuardrail.GuardrailResult result;
            try {
                result = guardrail.inspectRequest(request);
            } catch (RuntimeException e) {
                // Fail closed: nothing is recorded, so stream(message) evaluates
                // the guardrail again and routes its failure to the client.
                logger.error("Scope admission of the inbound message failed in {}",
                        wrapper.policy().name(), e);
                return false;
            }
            decisions.put(guardrail, result);
            if (!(result instanceof AiGuardrail.GuardrailResult.Pass)) {
                scopeAdmission = new ScopeAdmission(message, false, decisions);
                // The @Prompt method will not run, so the hook that emits its
                // work (e.g. the coordination journal) has nothing to emit.
                preStreamHook.set(null);
                return false;
            }
        }
        scopeAdmission = new ScopeAdmission(message, true, decisions);
        return true;
    }

    /**
     * The decision {@link #admitScope(String)} recorded for {@code guardrail},
     * or {@code null} when it must be evaluated: no admission was taken, the
     * guardrail is not a scope guardrail, or the admission was a breach and
     * {@code message} is not the inbound message it was taken on.
     */
    private AiGuardrail.GuardrailResult admittedScopeResult(AiGuardrail guardrail, String message) {
        var admission = scopeAdmission;
        if (admission == null) {
            return null;
        }
        var result = admission.decisions().get(guardrail);
        if (result == null || (!admission.admitted() && !admission.message().equals(message))) {
            return null;
        }
        return result;
    }

    /**
     * Build the turn's request for {@code message}: conversation history,
     * identity from the resource, the system prompt fronted by the endpoint
     * scopes' confinement block, and the selected tools.
     */
    private AiRequest turnRequest(String message) {
        // Load conversation history if memory is enabled
        var history = memory != null
                ? memory.getHistory(memoryKey())
                : List.<org.atmosphere.ai.llm.ChatMessage>of();

        // Populate identity fields from the AtmosphereResource
        var userId = extractAttribute(runResource, "ai.userId");
        var sessionId = resource.uuid();
        var agentId = extractAttribute(runResource, "ai.agentId");
        var conversationId = this.conversationId;
        if (conversationId == null) {
            conversationId = extractAttribute(runResource, "ai.conversationId");
        }
        if (conversationId == null) {
            conversationId = sessionId;
        }

        // The endpoint scopes front the system prompt with their confinement
        // block (and its redirect text) exactly as AiPipeline does, so the
        // model also keeps to the scope on a request the classifier admitted.
        var effectiveSystemPrompt = endpointScopes.isEmpty()
                ? systemPrompt
                : ScopePolicyInstaller.hardenSystemPrompt(systemPrompt, endpointScopes);
        var request = new AiRequest(message, effectiveSystemPrompt, model,
                userId, sessionId, agentId, conversationId, Map.of(), history);

        // Attach available tools, dynamically pre-filtered to the most relevant
        // when maxToolsPerRequest caps a large catalog (Mode Parity with
        // AiPipeline; <= 0 injects every tool).
        if (toolRegistry != null && !toolRegistry.allTools().isEmpty()) {
            request = request.withTools(org.atmosphere.ai.tool.ToolSelection.select(
                    toolRegistry, message, endpointMaxToolsPerRequest));
        }
        return request;
    }

    /**
     * End the turn with a scope breach's redirect text, sent verbatim. The
     * turn ends like a denied one, before the model (and, for the endpoint
     * scope, before the interceptors' pre-processing), but completes instead
     * of failing: no {@link AiInterceptor#beforeCompletion} or
     * {@link AiInterceptor#postProcess} hook fires and nothing is added to the
     * conversation memory.
     */
    private void sendScopeRedirect(String redirect) {
        logger.debug("Scope breach on {}: sending the redirect verbatim", resource.uuid());
        beforeCompletionContext.set(null);
        send(redirect);
        complete();
    }

    /**
     * The application this session's turns belong to: that of the resource's
     * framework ({@link AiEnvironment#of(org.atmosphere.cpr.AtmosphereConfig)},
     * created when the framework has none yet, as
     * {@link org.atmosphere.ai.governance.PolicyAdmissionGate} does; the
     * process default, with nothing created, once the framework was
     * destroyed), else,
     * for a resource with no framework, that of the runtime. Its per-request
     * scope guardrails and an intent routing without a decision model of its
     * own use that application's models, never those of another open
     * application the static API would read; it is resolved only for them.
     */
    private AiEnvironment environment() {
        var config = resource != null ? resource.getAtmosphereConfig() : null;
        return config != null && config.framework() != null
                ? AiEnvironment.of(config) : AiEnvironment.of(runtime);
    }

    /** Scope decisions taken on a turn's inbound message by {@link #admitScope(String)}. */
    private record ScopeAdmission(String message, boolean admitted,
                                  Map<AiGuardrail, AiGuardrail.GuardrailResult> decisions) {
    }

    /** The turn's prompt {@code text}, and what echoes a text to the room. */
    private record PromptEcho(String text, java.util.function.Consumer<String> send) {
    }

    /**
     * Echo the turn's prompt to the room its reply is broadcast to, once the
     * turn's own admission admitted it: when {@link #stream(String, List)},
     * called with the prompt as the member typed it (compared after
     * {@code strip()}), passed every admission step (the guardrails, the
     * governance policies, a per-request scope), before the model is called and
     * so before any reply frame, whatever the reply turns out to be (text, an
     * image, a structured entity, a bare {@code complete}). The room is shown
     * the prompt as admission left it (a guardrail's or policy's rewrite, such
     * as a PII redaction). Nothing is evaluated a second time for the echo:
     * a prompt that admission refused, a {@code @Prompt} method that answers
     * without {@code stream}, and one that streams another text (a
     * coordinator's synthesis, a context prefix) echo nothing — fail closed.
     *
     * <p>Set by the {@code @AiEndpoint} handler for a
     * {@code broadcastReply = true} endpoint only.</p>
     *
     * @param text the prompt, as the client sent it (the text of a multi-modal
     *             envelope); nothing is echoed when blank
     * @param send echoes a text to the room
     */
    public void setPromptEcho(String text, java.util.function.Consumer<String> send) {
        java.util.Objects.requireNonNull(send, "send");
        promptEcho.set(text == null || text.isBlank() ? null : new PromptEcho(text, send));
    }

    @Override
    public void stream(String message) {
        // Drain any multi-modal parts the @AiEndpoint handler decoded from the
        // inbound frame and stashed via setPendingInputParts. getAndSet keeps the
        // consumption one-shot: the next plain stream(message) turn on this
        // session starts clean (no stale image bleeding across prompts).
        stream(message, pendingInputParts.getAndSet(List.of()));
    }

    /**
     * Stash the multi-modal input parts decoded from the inbound frame so the
     * next {@link #stream(String)} call threads them onto the model request.
     * Set by the {@code @AiEndpoint} handler after
     * {@link MultiModalInput#decode(String)} yields image/audio/file parts; the
     * {@code @Prompt} method then only has to call {@code session.stream(text)}
     * for the upload to reach the model (e.g. the OpenAI {@code image_url}
     * block). A {@code null} or empty list clears the stash.
     *
     * @param parts the decoded parts, or {@code null}/empty to clear
     */
    public void setPendingInputParts(List<Content> parts) {
        this.pendingInputParts.set(parts == null || parts.isEmpty()
                ? List.of() : List.copyOf(parts));
    }

    @Override
    public void stream(String message, List<Content> inputParts) {
        refuseWhenParked();
        int attachedBefore;
        synchronized (lineageLock) {
            attachedBefore = lineageAttachments;
        }
        try (var admission = new org.atmosphere.ai.governance.TurnAdmission()) {
            streamTurn(message, inputParts, admission);
        } finally {
            discardUnattachedLineageEvents(attachedBefore);
        }
    }

    /**
     * The body of {@link #stream(String, List)}: admission, then the model call.
     * What the policies hold in {@code admission} is given back when the reply has
     * ended, before the interceptors post-process it, or else when this returns.
     */
    private void streamTurn(String message, List<Content> inputParts,
                            org.atmosphere.ai.governance.TurnAdmission admission) {
        if (isTurnCancelled()) {
            // The turn was cancelled while its @Prompt method still ran (a
            // coordinator between delegations): no model call starts for it.
            // The turn ends here with the cancelled frame, if nothing ended it.
            logger.debug("Turn of session {} was cancelled; not starting its model call",
                    sessionId());
            endCancelledTurn(pendingCancelReason.get());
            return;
        }
        // The room is shown the turn's prompt only once the admission steps
        // below admitted it; a return before that drops the echo.
        var echo = promptEcho.getAndSet(null);
        // Fire pre-stream hook (e.g., journal emit) before LLM call starts.
        // By the time stream() is called, all coordinator/agent work is done.
        var hook = preStreamHook.getAndSet(null);
        if (hook != null) {
            hook.afterPrompt(this);
        }

        var request = turnRequest(message);

        // Before-admission interceptors stamp the identity the guardrails and
        // policies below read (tenant, roles), as an auth layer would. They may
        // not change the message: the admission steps judge what the user
        // typed, so a rewrite here fails the turn closed.
        for (var interceptor : interceptors) {
            if (!interceptor.runsBeforeAdmission()) {
                continue;
            }
            try {
                var stamped = interceptor.preProcess(request, runResource);
                if (stamped == null || !request.message().equals(stamped.message())) {
                    logger.error("Before-admission AiInterceptor {} changed the message; failing the turn closed",
                            interceptor.getClass().getName());
                    delegate.error(new SecurityException("Before-admission interceptor "
                            + interceptor.getClass().getName() + " must not change the message"));
                    return;
                }
                request = stamped;
            } catch (Exception e) {
                logger.error("AiInterceptor.preProcess failed: {}", interceptor.getClass().getName(), e);
                delegate.error(e);
                return;
            }
        }
        var userId = request.userId();
        var agentId = request.agentId();
        var conversationId = request.conversationId();

        // Guardrails: inspect request (pre)
        for (var guardrail : guardrails) {
            try {
                var admitted = admittedScopeResult(guardrail, message);
                var result = admitted != null ? admitted
                        : guardrail instanceof PolicyAsGuardrail policy
                                ? policy.inspectRequest(request, admission)
                                : guardrail.inspectRequest(request);
                switch (result) {
                    case AiGuardrail.GuardrailResult.Block block -> {
                        logger.warn("Request blocked by guardrail {}: {}",
                                guardrail.getClass().getSimpleName(), block.reason());
                        delegate.error(new RequestDeniedException("Request blocked: " + block.reason()));
                        return;
                    }
                    case AiGuardrail.GuardrailResult.Modify modify -> {
                        var redirect = ScopePolicy.redirectText(modify.modifiedRequest());
                        if (redirect.isPresent()) {
                            // A scope breach decides the turn: the client gets
                            // the redirect text verbatim and the model is not
                            // called, so no later step sees the message.
                            sendScopeRedirect(redirect.get());
                            return;
                        }
                        request = modify.modifiedRequest();
                    }
                    case AiGuardrail.GuardrailResult.Pass ignored -> { }
                }
            } catch (Exception e) {
                logger.error("AiGuardrail.inspectRequest failed: {}",
                        guardrail.getClass().getName(), e);
                delegate.error(e);
                return;
            }
        }
        // The message as the guardrails and policies left it (a PII redaction
        // rewrote it), then as the per-request scope leaves it below: what the
        // room is shown of a prompt streamed as received.
        String echoText = request.message();

        // Pre-process: FIFO order (the before-admission interceptors already ran)
        for (var interceptor : interceptors) {
            if (interceptor.runsBeforeAdmission()) {
                continue;
            }
            try {
                request = interceptor.preProcess(request, runResource);
            } catch (Exception e) {
                logger.error("AiInterceptor.preProcess failed: {}", interceptor.getClass().getName(), e);
                delegate.error(e);
                return;
            }
        }

        // Per-request ScopePolicy install — interceptors may have set a
        // ScopeConfig under ScopePolicy.REQUEST_SCOPE_METADATA_KEY. Consume
        // it now (mutating a copy of the metadata map) so the governance-
        // internal key does not leak to the provider, then run pre-admission
        // evaluate + system-prompt hardening, and append a PolicyAsGuardrail
        // to the capturing list so the streamed response is measured against
        // the narrowed scope when @AgentScope.postResponseCheck is enabled.
        List<AiGuardrail> effectiveGuardrails = guardrails;
        var mutableMeta = new java.util.HashMap<String, Object>(
                request.metadata() != null ? request.metadata() : Map.of());
        // Resolved only when a scope is installed, so a turn without one opens
        // no environment for a framework that has none.
        var requestScopePolicy = mutableMeta.containsKey(ScopePolicy.REQUEST_SCOPE_METADATA_KEY)
                ? org.atmosphere.ai.governance.scope.ScopePolicyInstaller.extract(mutableMeta, environment())
                : null;
        if (requestScopePolicy != null) {
            request = new AiRequest(request.message(), request.systemPrompt(),
                    request.model(), request.userId(), request.sessionId(),
                    request.agentId(), request.conversationId(),
                    Map.copyOf(mutableMeta), request.history());
            var ctx = org.atmosphere.ai.governance.PolicyContext.preAdmission(request, admission);
            var tracer = org.atmosphere.ai.governance.GovernanceTracer.start(requestScopePolicy, ctx);
            var startNs = System.nanoTime();
            try {
                var decision = requestScopePolicy.evaluate(ctx);
                var evalMs = (System.nanoTime() - startNs) / 1_000_000.0;
                switch (decision) {
                    case org.atmosphere.ai.governance.PolicyDecision.Deny deny -> {
                        logger.warn("Request denied by per-request scope {}: {}",
                                requestScopePolicy.name(), deny.reason());
                        org.atmosphere.ai.governance.GovernanceDecisionLog.installed().record(
                                org.atmosphere.ai.governance.GovernanceDecisionLog.entry(
                                        requestScopePolicy, ctx, "deny", deny.reason(), evalMs));
                        tracer.end("deny", deny.reason());
                        delegate.error(new RequestDeniedException("Request denied by per-request scope "
                                + requestScopePolicy.name() + ": " + deny.reason()));
                        return;
                    }
                    case org.atmosphere.ai.governance.PolicyDecision.Transform transform -> {
                        org.atmosphere.ai.governance.GovernanceDecisionLog.installed().record(
                                org.atmosphere.ai.governance.GovernanceDecisionLog.entry(
                                        requestScopePolicy, ctx, "transform",
                                        "request rewritten", evalMs));
                        tracer.end("transform", "request rewritten");
                        var redirect = ScopePolicy.redirectText(transform.modifiedRequest());
                        if (redirect.isPresent()) {
                            sendScopeRedirect(redirect.get());
                            return;
                        }
                        if (!transform.modifiedRequest().message().equals(request.message())) {
                            // The scope rewrote the prompt: the room is shown its rewrite.
                            echoText = transform.modifiedRequest().message();
                        }
                        request = transform.modifiedRequest();
                    }
                    case org.atmosphere.ai.governance.PolicyDecision.Prefer prefer -> {
                        // Soft governance: admit unchanged, record the preferred path.
                        org.atmosphere.ai.governance.GovernanceDecisionLog.installed().record(
                                org.atmosphere.ai.governance.GovernanceDecisionLog.preferEntry(
                                        requestScopePolicy, ctx, prefer.preferred(),
                                        prefer.reason(), evalMs));
                        tracer.end("prefer", prefer.reason());
                    }
                    case org.atmosphere.ai.governance.PolicyDecision.Admit ignored -> {
                        org.atmosphere.ai.governance.GovernanceDecisionLog.installed().record(
                                org.atmosphere.ai.governance.GovernanceDecisionLog.entry(
                                        requestScopePolicy, ctx, "admit", "", evalMs));
                        tracer.end("admit", "");
                    }
                }
            } catch (RuntimeException e) {
                var evalMs = (System.nanoTime() - startNs) / 1_000_000.0;
                logger.error("Per-request scope {} evaluate failed — fail-closed",
                        requestScopePolicy.name(), e);
                org.atmosphere.ai.governance.GovernanceDecisionLog.installed().record(
                        org.atmosphere.ai.governance.GovernanceDecisionLog.entry(
                                requestScopePolicy, ctx, "error",
                                "evaluate threw: " + e.getMessage(), evalMs));
                tracer.end("error", e.getMessage(), e);
                delegate.error(new SecurityException("Per-request scope " + requestScopePolicy.name()
                        + " evaluation failed: " + e.getMessage(), e));
                return;
            }
            // Prepend the confinement preamble so the LLM call is fronted
            // by the narrowed scope even when the interceptor overwrote
            // the endpoint's @AiEndpoint.systemPromptResource.
            var hardened = org.atmosphere.ai.governance.scope.ScopePolicyInstaller
                    .hardenSystemPrompt(request.systemPrompt(), List.of(requestScopePolicy));
            request = request.withSystemPrompt(hardened);
            var augmented = new java.util.ArrayList<AiGuardrail>(guardrails.size() + 1);
            augmented.addAll(guardrails);
            augmented.add(new org.atmosphere.ai.governance.PolicyAsGuardrail(requestScopePolicy));
            effectiveGuardrails = List.copyOf(augmented);
        }

        // The turn is admitted: the room sees its prompt as admission left it,
        // here, on this thread, before the model is called — so before any
        // reply frame of the turn, whatever the reply is. Only the prompt the
        // member typed was admitted: a @Prompt method that streams a text of
        // its own (a coordinator's synthesis, a context prefix) echoes nothing,
        // and nothing is evaluated again for the echo (stateful policies such
        // as rate and concurrency limits count each turn once).
        if (echo != null && message.strip().equals(echo.text().strip()) && !echoText.isBlank()) {
            echo.send().accept(echoText);
        } else if (echo != null) {
            logger.debug("Not echoing the prompt of {}: the turn streamed another text", resource.uuid());
        }

        // Intent routing — after every admission step (guardrails, policies,
        // per-request scope), before the LLM chain is composed. The same step
        // runs on AiPipeline (Mode Parity, Invariant #7). Request metadata set by
        // an interceptor wins over the endpoint default, and the key is consumed
        // so the routing never reaches the provider request metadata.
        var routing = IntentDispatch.resolve(request.metadata(), this.intentRouting).orElse(null);
        if (request.metadata() != null
                && request.metadata().containsKey(org.atmosphere.ai.intent.IntentRouting.METADATA_KEY)) {
            var stripped = new java.util.HashMap<String, Object>(request.metadata());
            stripped.remove(org.atmosphere.ai.intent.IntentRouting.METADATA_KEY);
            request = new AiRequest(request.message(), request.systemPrompt(),
                    request.model(), request.userId(), request.sessionId(),
                    request.agentId(), request.conversationId(),
                    Map.copyOf(stripped), request.history());
        }
        if (routing != null) {
            // Arm beforeCompletion for a handler-answered turn; the LLM path
            // re-arms it with its composed target below.
            beforeCompletionContext.set(new BeforeCompletionContext(request, this));
            // The classified text is the message as every admission step left
            // it (guardrails, interceptors, per-request scope) and before RAG
            // augmentation — exactly what AiPipeline classifies, since its
            // context providers run inside the runtime after routing.
            // A routing with its own decision model never reads the
            // application's, so it opens no environment for the framework.
            var outcome = IntentDispatch.route(new IntentDispatch.Step(routing,
                    request.message(), message, request, this, memory, memoryKey(),
                    approvalRegistry, cancelPending::get, turnDeadline,
                    routing.decisionModel() != null ? null : environment()));
            if (outcome == IntentDispatch.Outcome.HANDLED) {
                admission.close();
                postProcess(request);
                return;
            }
        }

        // The message as admission left it, before RAG augments it: what a
        // durable model turn is recorded and replayed for, as on AiPipeline,
        // whose context providers run inside the runtime (Mode Parity,
        // Invariant #7). Retrieval that differs between drives does not keep
        // a committed turn from replaying.
        var admittedMessage = request.message();

        // RAG runs after admission and intent routing, on the LLM path only: a
        // request a handler or a person answers pays no retrieval or rerank
        // model call. AiPipeline hands its context providers to the runtime
        // after the same steps (Mode Parity, Invariant #7). Context providers:
        // RAG augmentation with query transform + filter/rerank/post-process
        if (!contextProviders.isEmpty()) {
            // Collect each retriever's ranked list, then fuse with Reciprocal
            // Rank Fusion when more than one retriever is wired so documents the
            // retrievers agree on rank first. A single retriever needs no fusion.
            var perProvider = new java.util.ArrayList<java.util.List<ContextProvider.Document>>();
            var retrieval = ragRetrieval;
            for (var provider : contextProviders) {
                try {
                    var query = ContextProvider.normalizeQuery(provider.transformQuery(request.message()));
                    if (!ContextProvider.shouldRetrieve(query)) {
                        continue;
                    }
                    // With a configured reranker (org.atmosphere.ai.rag.reranker),
                    // over-fetch k*overfetch candidates and rerank them back down
                    // to top-k — per ranked list, before RRF fusion below, so the
                    // fused order is built from already-reranked lists. Without
                    // one, fetchSize(k) == k and retrieval.rerank is a pass-
                    // through: legacy behavior, no extra model call. A
                    // SafetyContextProvider wraps retrieve(), so injection
                    // screening always runs before reranking.
                    var docs = provider.retrieve(query,
                            retrieval.fetchSize(RagRetrieval.DEFAULT_TOP_K));
                    docs = provider.filter(query, docs);
                    docs = provider.rerank(query, docs);
                    docs = retrieval.rerank(query, docs, RagRetrieval.DEFAULT_TOP_K);
                    docs = provider.postProcess(query, docs);
                    perProvider.add(docs);
                } catch (Exception e) {
                    logger.error("ContextProvider.retrieve failed: {}",
                            provider.getClass().getName(), e);
                    delegate.sendMetadata("rag.error",
                            provider.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }
            var fused = perProvider.size() > 1
                    ? RrfFusion.fuse(perProvider, RrfFusion.DEFAULT_K, 8)
                    : (perProvider.isEmpty() ? java.util.List.<ContextProvider.Document>of()
                            : perProvider.get(0));
            var contextBuilder = new StringBuilder();
            for (var doc : fused) {
                contextBuilder.append("\n---\nSource: ").append(ContextProvider.formatCitation(doc))
                        .append("\n").append(doc.content());
            }
            if (!contextBuilder.isEmpty()) {
                var augmented = request.message()
                        + "\n\nRelevant context:" + contextBuilder;
                request = request.withMessage(augmented);
            }
        }

        // Snapshot the system prompt as the developer (and ScopePolicy) shaped
        // it, before structured-output / confidence augmentation appends text.
        // The per-stage telemetry below attributes the input bill to the stage
        // that introduced it instead of lumping schema into "system".
        var baseSystemPrompt = request.systemPrompt();
        var effectiveResponseType = responseType != null ? responseType : request.responseType();

        // The shared decorator chain — ONE composer for both dispatch entry
        // modes (Mode Parity, Invariant #7); see DispatchDecorators for the
        // canonical order and rationale. The chain starts at `this` rather
        // than `delegate` so every delegating method — critically,
        // `injectables()` — reaches AiStreamingSession's live map. Existing
        // capturing sessions forward all StreamingSession methods to their
        // delegate, so starting at `this` doesn't change observable behaviour
        // on any other method. The budget (ai.budget request metadata) and
        // confidence-elicitation layers now apply on this path exactly as on
        // the pipeline path — before the composer existed, @AiEndpoint could
        // not enforce a budget at all.
        var composed = DispatchDecorators.compose(this, new DispatchDecorators.Spec(
                memory, memoryKey(), message,
                userId, agentId != null ? agentId : lineageAgentId, conversationId,
                metrics, model, runtime != null ? runtime.name() : "unknown",
                request.model() != null ? request.model() : model,
                AiBudget.from(request.metadata()),
                effectiveGuardrails,
                effectiveResponseType,
                AiConfidenceElicitation.from(request.metadata()),
                request,
                ConfidenceRouting.from(request.metadata())));
        StreamingSession target = composed.target();
        callMeter = composed.metricsLayer();
        attachTurnLineage(composed.lineage());
        var structuredSchemaText = composed.structuredSchemaText();
        if (structuredSchemaText != null) {
            // appendStableText keeps a trailing grounded-facts block the
            // absolute suffix: schema text is stable per endpoint, so it must
            // land inside the provider's cacheable prompt prefix, not after
            // the volatile facts (cache-prefix contract).
            request = request.withSystemPrompt(
                    org.atmosphere.ai.facts.FactResolver.FactBundle.appendStableText(
                            request.systemPrompt(), structuredSchemaText));
        }
        if (composed.confidenceCueText() != null) {
            // Same cache-prefix splice as the schema branch above.
            request = request.withSystemPrompt(
                    org.atmosphere.ai.facts.FactResolver.FactBundle.appendStableText(
                            request.systemPrompt(), composed.confidenceCueText()));
        }

        // Expose the session to interceptors via request attribute
        runResource.getRequest().setAttribute(STREAMING_SESSION_ATTR, target);

        // Build execution context and delegate to runtime.
        // The session-scoped ApprovalStrategy is carried on the context so every
        // runtime bridge routes tool execution through ToolExecutionHelper.executeWithApproval().
        // Tools come from the (potentially guardrail-modified) request, NOT from
        // re-reading the registry, so a guardrail that narrows the tool set via
        // {@code AiRequest#withTools} actually takes effect — without this,
        // guardrails could only block the whole request, not drop specific tools.
        var finalRequest = request;
        // Arm the beforeCompletion hook for THIS stream() invocation. The
        // terminal complete()/complete(String) consumes it exactly once —
        // including the response-cache-hit early return below, which also
        // routes through complete() on the composed target. The target is
        // the same composed decorator chain stored under
        // STREAMING_SESSION_ATTR: frames sent from the hook reach the wire
        // and the streaming observers, but layers that finalize on complete()
        // (e.g. LineageCapturingSession) have already snapshotted their state
        // by the time the hook runs.
        beforeCompletionContext.set(new BeforeCompletionContext(finalRequest, target));
        var tools = finalRequest.tools() != null
                ? finalRequest.tools()
                : java.util.List.<org.atmosphere.ai.tool.ToolDefinition>of();
        var strategy = ApprovalStrategy.virtualThread(approvalRegistry);
        // Merge endpoint-scoped CacheHint into request metadata if configured.
        java.util.Map<String, Object> effectiveMetadata = request.metadata();
        var policy = this.cachePolicy;
        if (policy != null && policy != org.atmosphere.ai.llm.CacheHint.CachePolicy.NONE) {
            var merged = new java.util.HashMap<String, Object>(
                    effectiveMetadata != null ? effectiveMetadata : java.util.Map.of());
            merged.putIfAbsent(org.atmosphere.ai.llm.CacheHint.METADATA_KEY,
                    new org.atmosphere.ai.llm.CacheHint(policy,
                            java.util.Optional.empty(), java.util.Optional.empty()));
            effectiveMetadata = merged;
        }
        var context = new AgentExecutionContext(
                request.message(), request.systemPrompt(), request.model(),
                request.agentId(), request.sessionId(), request.userId(),
                request.conversationId(),
                java.util.List.copyOf(tools), null, memory,
                contextProviders, effectiveMetadata, request.history(),
                effectiveResponseType, strategy);
        // Multi-modal input: attach the image/audio/file parts the caller passed
        // to stream(message, parts) so the runtime can encode them onto the
        // provider wire request (e.g. OpenAiCompatibleClient → input_audio /
        // image_url). Empty on the text-only stream(message) path.
        if (inputParts != null && !inputParts.isEmpty()) {
            context = context.withParts(inputParts);
        }
        // Apply endpoint-scoped retry policy if configured.
        var endpointRetry = this.endpointRetryPolicy;
        if (endpointRetry != null) {
            context = context.withRetryPolicy(endpointRetry);
        }
        // Lift the tool-loop ceiling for code-as-action: an agent that drives a
        // sandbox iterates many write→run→observe rounds, far more than the
        // default five. Keyed off the tool's presence (only registered when the
        // feature is enabled); an explicitly-attached policy is left untouched.
        if (org.atmosphere.ai.llm.ToolLoopPolicies.from(context) == null
                && tools.stream().anyMatch(
                        t -> org.atmosphere.ai.code.CodeExecTool.TOOL_NAME.equals(t.name()))) {
            context = org.atmosphere.ai.llm.ToolLoopPolicies.attach(context,
                    org.atmosphere.ai.llm.ToolLoopPolicy.maxIterations(
                            org.atmosphere.ai.code.CodeExecSupport.CODE_ACTION_MAX_ROUNDS));
        }
        // Per-stage input breakdown — emitted on the websocket @AiEndpoint
        // path to match AiPipeline's channel-bridge instrumentation. Mode
        // parity (Invariant #7): runtime turn-cost telemetry must look the
        // same regardless of which entry the request came in on.
        InputAssemblyTelemetry.emit(metrics, request.model(),
                baseSystemPrompt, structuredSchemaText, composed.confidenceCueText(),
                tools, request.history(), request.message());

        // Durable model-turn memo (Mode Parity with AiPipeline): the turn takes
        // its ordinal in the run here, before the response cache answers it or
        // not, so the same turns count on a first drive and on a resume. Null
        // off the durable path.
        var modelTurn = org.atmosphere.ai.resume.ModelTurnMemo.begin(this,
                request.model() != null ? request.model() : model, admittedMessage);
        // The memory layer writes the turn's exchange once per run, so a
        // resume that drives the turn again does not write it a second time.
        composed.bindTurn(modelTurn);

        // Endpoint-level response cache — the websocket twin of AiPipeline's gate
        // (Correctness Invariant #7). Same five safety preconditions, same keying,
        // same ai.cache.hit wire signal, so a request behaves identically whichever
        // entry mode it arrived on. Caching is skipped in any of these cases because
        // CachingStreamingSession only captures text via send()/usage() — tool calls,
        // tool results, structured-output field events and intermediate lifecycle
        // frames are NOT replayable, so serving a cached text-only response for any
        // of them would silently drop frames and could produce wrong answers:
        //   1. this turn's tools non-empty      2. registry holds latent tools
        //   3. structured output declared        4. RAG providers augment the prompt
        //   5. guardrails may mutate the request at runtime
        var cache = responseCache;
        var cacheHint = org.atmosphere.ai.llm.CacheHint.from(context);
        var hasTools = tools != null && !tools.isEmpty();
        var registryHasTools = toolRegistry != null && !toolRegistry.allTools().isEmpty();
        var hasStructuredForCache = effectiveResponseType != null
                && effectiveResponseType != Void.class;
        var hasRag = contextProviders != null && !contextProviders.isEmpty();
        var hasGuardrailsForCache = (effectiveGuardrails != null && !effectiveGuardrails.isEmpty())
                || requestScopePolicy != null;
        var cacheSafe = !hasTools && !registryHasTools && !hasStructuredForCache
                && !hasRag && !hasGuardrailsForCache;
        org.atmosphere.ai.cache.CachingStreamingSession cacheCaptor = null;
        StreamingSession cacheTarget = target;
        if (cache != null && cacheHint.enabled() && cacheSafe) {
            // A SemanticResponseCache matches near-duplicate prompts by embedding
            // similarity, so it keys on the RAW message rather than the exact
            // CacheKey hash. Exact caches (the default) key on the hash.
            var cacheKey = cache instanceof org.atmosphere.ai.cache.SemanticResponseCache
                    ? request.message()
                    : org.atmosphere.ai.cache.CacheKey.compute(context);
            var hit = cache.get(cacheKey);
            if (hit.isPresent()) {
                logger.debug("Endpoint response-cache HIT: key={}", cacheKey);
                var cached = hit.get();
                var cacheTurn = new org.atmosphere.ai.jfr.AgentTurnEvent();
                cacheTurn.runtime = runtime != null ? runtime.name() : "unknown";
                cacheTurn.model = request.model() != null ? request.model()
                        : (model != null ? model : "unknown");
                cacheTurn.clientId = resource != null ? resource.uuid() : null;
                cacheTurn.cacheHit = true;
                cacheTurn.begin();
                // Fire lifecycle listeners so observers see a clean start/completion
                // pair on the hit path too — on a miss AbstractAgentRuntime.execute
                // fires these internally. Without it, audit/metrics observers go
                // blind on exactly the requests the cache serves.
                AbstractAgentRuntime.fireStart(context);
                try {
                    target.sendMetadata(AiPipeline.CACHE_HIT_METADATA_KEY, Boolean.TRUE);
                    target.send(cached.text());
                    if (cached.usage() != null) {
                        target.usage(cached.usage());
                    }
                    target.complete();
                    AbstractAgentRuntime.fireCompletion(context);
                    cacheTurn.status = "success";
                } catch (RuntimeException e) {
                    cacheTurn.status = "error";
                    cacheTurn.errorType = e.getClass().getSimpleName();
                    AbstractAgentRuntime.fireError(context, e);
                    throw e;
                } finally {
                    cacheTurn.commit();
                    if (modelTurn != null) {
                        modelTurn.settle(false);
                    }
                }
                return;
            }
            logger.debug("Endpoint response-cache MISS: key={}", cacheKey);
            // Emit the false signal on miss too so a client can distinguish
            // "consulted but missed" from "skipped entirely" (gate short-circuited).
            target.sendMetadata(AiPipeline.CACHE_HIT_METADATA_KEY, Boolean.FALSE);
            cacheCaptor = new org.atmosphere.ai.cache.CachingStreamingSession(
                    target, cacheKey, responseCacheTtl, cache::put);
            cacheTarget = cacheCaptor;
        } else if (cache != null && cacheHint.enabled() && logger.isDebugEnabled()) {
            logger.debug("Endpoint response-cache SKIP: hasTools={} registryHasTools={} "
                            + "hasStructured={} hasRag={} hasGuardrails={}",
                    hasTools, registryHasTools, hasStructuredForCache, hasRag,
                    hasGuardrailsForCache);
        }

        var streamingTarget = cacheTarget;
        // Session tape: record the final input prompt (system + history + user)
        // as an `input` step so the tape captures both sides of the turn — the
        // self-contained (prompt → completion) record the distillation extractor
        // reads. The tape sits at `delegate`; no-op when the tape is not installed.
        if (delegate instanceof org.atmosphere.ai.tape.TapeRecordingSession tape) {
            tape.recordInput(request.systemPrompt(), request.history(), request.message());
        }

        // A cancel that landed while the call was being set up (interceptors,
        // memory, context) starts no model call: the runtime is not invoked,
        // so no agent is built for a turn that is over.
        if (isTurnCancelled()) {
            logger.debug("Turn of session {} cancelled before its model call: not starting it",
                    sessionId());
            if (modelTurn != null) {
                modelTurn.settle(false);
            }
            endCancelledTurn(pendingCancelReason.get());
            return;
        }

        // A model turn the run committed before a crash is written on the
        // turn's decorated session from the journal, as the response-cache hit
        // is: the guardrails and output decorators see the recorded raw text,
        // and the runtime is not called.
        var recordedTurn = modelTurn != null
                ? modelTurn.replay() : java.util.Optional.<org.atmosphere.ai.resume.ModelTurnFrames.Turn>empty();
        if (recordedTurn.isPresent()) {
            replayModelTurn(modelTurn, recordedTurn.get(), context, target,
                    request.model() != null ? request.model() : model);
            admission.close();
            postProcess(finalRequest);
            return;
        }
        if (modelTurn != null) {
            streamingTarget = modelTurn.record(streamingTarget);
        }
        var turnClean = false;

        var turnEvent = new org.atmosphere.ai.jfr.AgentTurnEvent();
        turnEvent.runtime = runtime != null ? runtime.name() : "unknown";
        turnEvent.model = request.model() != null ? request.model() : (model != null ? model : "unknown");
        turnEvent.clientId = resource != null ? resource.uuid() : null;
        turnEvent.cacheHit = false;
        turnEvent.begin();
        try {
            // executeWithHandle returns a handle the disconnect path can
            // use to abort the upstream LLM call. For runtimes that haven't
            // overridden it (default impl) execute() runs synchronously and
            // a COMPLETED handle is returned — whenDone().join() is a no-op
            // and the cancel knob is harmless. Runtimes that override it
            // (BuiltInAgentRuntime, etc.) return a real handle backed by
            // their native cancel primitive, so cancelInflight() actually
            // closes the HTTP stream and unwinds the tool loop.
            // Self-healing structured-output reprompt loop (Mode Parity with the
            // AiPipeline channel-bridge path). Only active when a typed response
            // is declared AND a retry budget is configured — endpoint-scoped via
            // @AiEndpoint.structuredOutputRetries(), per-request override via the
            // ai.structured.retry metadata key. Disabled → identical single-shot
            // behavior.
            var hasStructured = effectiveResponseType != null
                    && effectiveResponseType != Void.class;
            var requestRetry = AiStructuredRetry.from(effectiveMetadata);
            var effectiveRetries = requestRetry != null
                    ? requestRetry.maxRetries()
                    : endpointStructuredRetries;
            var handle = hasStructured && effectiveRetries > 0
                    ? StructuredOutputRetry.executeWithHandle(runtime, context, streamingTarget,
                            StructuredOutputParser.resolve(), effectiveResponseType, effectiveRetries)
                    : runtime.executeWithHandle(context, streamingTarget);
            this.currentHandle = handle;
            // Bind the budget's cancel hook to the runtime handle so a
            // wall-clock or token trip cancels the in-flight runtime call
            // instead of leaving the provider hung after the error frame
            // (Terminal Path, Invariant #2 — same binding as AiPipeline).
            if (composed.budgetSession() != null) {
                composed.budgetSession().setOnTrip(handle::cancel);
            }
            // Close the publish-then-cancel race: a disconnect that fired
            // between executeWithHandle returning and currentHandle being
            // assigned would have read null and dropped the cancel. Re-check
            // the latch here so we catch up on that intent before parking.
            if (cancelPending.get() && !handle.isDone()) {
                cancelledReason.compareAndSet(null, pendingCancelReason.get());
                handle.cancel();
            }
            try {
                handle.whenDone().join();
                // A runtime that ends a cancelled call without any terminal
                // frame still leaves the turn ended, as cancelled.
                endCancelledCall();
                turnEvent.status = streamingTarget.hasErrored() ? "error" : "success";
                // Persist the captured response only after the runtime returned
                // without throwing and the session is not errored. complete() is
                // NOT a valid commit signal — runtime bridges call it on a
                // caller-initiated cancel, which would cache a partial answer and
                // replay it as authoritative. The captor reference is held
                // directly rather than recovered with instanceof, so a later
                // re-wrap of the target cannot silently skip the commit.
                if (cacheCaptor != null && !cacheCaptor.hasErrored()) {
                    cacheCaptor.commit();
                }
                // The durable record of the turn, like the cache entry, is kept
                // only for a turn that ended cleanly: not errored, not cancelled.
                turnClean = !streamingTarget.hasErrored() && !cancelledCallEnded && !isTurnCancelled();
            } catch (java.util.concurrent.CompletionException ce) {
                // Runtime completed exceptionally via Settable.completeExceptionally.
                // The streamingTarget.error(...) path was already invoked by the
                // runtime, so the client has been notified (as cancelled when a
                // cancel cut the call short). A cancelled call whose runtime
                // failed without any terminal frame still ends as cancelled.
                endCancelledCall();
                turnEvent.status = "error";
                var cause = ce.getCause();
                turnEvent.errorType = cause != null ? cause.getClass().getSimpleName() : ce.getClass().getSimpleName();
                if (logger.isTraceEnabled()) {
                    logger.trace("Execution completed exceptionally for {}: {}",
                            resource != null ? resource.uuid() : "null",
                            cause != null ? cause.getMessage() : ce.getMessage());
                }
            }
        } catch (Exception e) {
            turnEvent.status = "error";
            turnEvent.errorType = e.getClass().getSimpleName();
            if (e instanceof AiProviderException.RateLimited limited) {
                // An expected refusal: the session's own line says so, no stack here.
                logger.debug("Streaming turn rate limited: {}", limited.getMessage());
            } else {
                logger.error("Streaming error", e);
            }
            // A runtime that threw has usually ended the session already
            // (AbstractAgentRuntime does): end it here only if it has not.
            // Either way the turn ends through its session, whose meter counts
            // that end once: the failure is not counted a second time here.
            if (!streamingTarget.isClosed()) {
                streamingTarget.error(e);
            }
        } finally {
            turnEvent.commit();
            if (modelTurn != null) {
                modelTurn.settle(turnClean);
            }
        }
        // Post-process follows execution
        // The user has the reply: a slow interceptor does not hold back the next turn.
        admission.close();
        postProcess(finalRequest);
    }

    /**
     * Write a model turn the run committed on the turn's decorated session,
     * with the lifecycle a live turn reports, and no runtime call. A decorator
     * failing the replay ends the turn as a runtime failure would.
     */
    private void replayModelTurn(org.atmosphere.ai.resume.ModelTurnMemo memo,
                                 org.atmosphere.ai.resume.ModelTurnFrames.Turn turn,
                                 AgentExecutionContext context, StreamingSession target, String turnModel) {
        var turnEvent = new org.atmosphere.ai.jfr.AgentTurnEvent();
        turnEvent.runtime = runtime != null ? runtime.name() : "unknown";
        turnEvent.model = turnModel != null ? turnModel : "unknown";
        turnEvent.clientId = resource != null ? resource.uuid() : null;
        turnEvent.cacheHit = false;
        turnEvent.begin();
        AbstractAgentRuntime.fireStart(context);
        try {
            org.atmosphere.ai.resume.ModelTurnFrames.replay(turn, target);
            AbstractAgentRuntime.fireCompletion(context);
            turnEvent.status = target.hasErrored() ? "error" : "success";
        } catch (RuntimeException e) {
            turnEvent.status = "error";
            turnEvent.errorType = e.getClass().getSimpleName();
            AbstractAgentRuntime.fireError(context, e);
            logger.error("Streaming error replaying a recorded model turn", e);
            // As on a live turn, the session's meter counts the end once.
            if (!target.isClosed()) {
                target.error(e);
            }
        } finally {
            turnEvent.commit();
            memo.settle(true);
        }
    }

    /** Post-process: LIFO order (matching AtmosphereInterceptor convention). */
    private void postProcess(AiRequest finalRequest) {
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            try {
                interceptors.get(i).postProcess(finalRequest, runResource);
            } catch (Exception e) {
                logger.error("AiInterceptor.postProcess failed: {}",
                        interceptors.get(i).getClass().getName(), e);
            }
        }
    }

    @Override
    public void handoff(String agentName, String message) {
        refuseWhenParked();
        if (!handoffInProgress.compareAndSet(false, true)) {
            throw new IllegalStateException("Nested handoffs not supported");
        }

        logger.info("Handoff from {} to agent '{}'", resource.uuid(), agentName);
        emit(new AiEvent.Handoff(
                extractAttribute(runResource, "ai.agentId"),
                agentName,
                "User request routed to " + agentName));

        // Copy conversation history to the target agent's memory
        if (memory != null) {
            var fromId = resource.uuid();
            var toId = agentName + ":" + fromId;
            memory.copyTo(memoryKey(), toId);
        }

        // Dispatch to the target agent via its handler. We look up the
        // AtmosphereHandlerWrapper and invoke the handler's onStateChange
        // with the message, so the target's @Prompt method runs — including
        // demo mode, tool registration, and all pipeline hooks.
        var framework = resource.getAtmosphereConfig().framework();
        var targetPath = "/atmosphere/agent/" + agentName;
        var handlerWrapper = framework.getAtmosphereHandlers().get(targetPath);
        if (handlerWrapper == null) {
            delegate.error(new IllegalArgumentException(
                    "Agent '" + agentName + "' not found at " + targetPath));
            handoffInProgress.set(false);
            return;
        }

        try {
            // Run the message as a prompt of this connection on the target's
            // handler, so the target's @Prompt method runs with its own
            // runtime, tools and pipeline hooks. A broadcast on the target's
            // path never runs as a prompt, so the handler must take it directly.
            if (!(handlerWrapper.atmosphereHandler() instanceof HandoffTarget target)) {
                delegate.error(new IllegalArgumentException(
                        "Agent '" + agentName + "' at " + targetPath + " cannot accept a handoff"));
            } else {
                // The target's run is recorded as where this run's turn went: a
                // client reattaching to this run by its id follows it there.
                var handoffRequest = runResource.getRequest();
                if (runId != null) {
                    handoffRequest.setAttribute(
                            org.atmosphere.ai.resume.RunReattachSupport.HANDOFF_FROM_ATTRIBUTE, runId);
                }
                try {
                    if (!target.acceptHandoff(runResource, message)) {
                        delegate.error(new IllegalStateException(
                                "Handoff to '" + agentName + "' failed: the connection is no longer available"));
                    }
                } finally {
                    handoffRequest.removeAttribute(org.atmosphere.ai.resume.RunReattachSupport.HANDOFF_FROM_ATTRIBUTE);
                }
            }
        } catch (Exception e) {
            logger.error("Handoff to '{}' failed", agentName, e);
            delegate.error(e);
        } finally {
            handoffInProgress.set(false);
        }
    }

    /**
     * Check if an incoming message is an approval response and route it
     * to the approval registry. Called by the handler before dispatching to @Prompt.
     *
     * <p>Only returns {@code true} when the registry matched and resolved a
     * pending approval in <em>this</em> session. Stale / unknown IDs and
     * non-approval messages fall through so the handler dispatches them to
     * @Prompt as normal user input.
     *
     * @param message the incoming message
     * @return true if the message resolved a pending approval in this session
     */
    public boolean tryResolveApproval(String message) {
        return approvalRegistry.resolve(message) == ApprovalRegistry.ResolveResult.RESOLVED;
    }

    /** The session-scoped approval registry, exposed for the endpoint handler to route responses. */
    public ApprovalRegistry approvalRegistry() {
        return approvalRegistry;
    }

    /**
     * Resolve the {@code AiStreamingSession} behind an arbitrarily-decorated
     * session. A session handed to application code may be wrapped in
     * decorators (an application's own, or a bridge's), so application code
     * that needs the session-scoped machinery — above all
     * {@link #approvalRegistry()}, the registry the endpoint handler routes
     * {@code /__approval/<id>/...} client responses to — must unwrap the
     * decorator chain first. Returns empty when no {@code AiStreamingSession}
     * is behind the chain (ad-hoc test sessions, channel-bridge leaves).
     *
     * @param session the (possibly decorated) session, may be {@code null}
     * @return the underlying {@code AiStreamingSession}, if present
     */
    public static java.util.Optional<AiStreamingSession> unwrap(StreamingSession session) {
        var current = session;
        while (current != null) {
            if (current instanceof AiStreamingSession ai) {
                return java.util.Optional.of(ai);
            }
            if (current instanceof DelegatingStreamingSession decorator) {
                current = decorator.delegate;
                continue;
            }
            return java.util.Optional.empty();
        }
        return java.util.Optional.empty();
    }

    // -- Delegate all StreamingSession methods --

    @Override
    public String sessionId() {
        return delegate.sessionId();
    }

    @Override
    public void send(String text) {
        if (parked || mutedUntil != null) {
            return;
        }
        lastActivityMillis = System.currentTimeMillis();
        delegate.send(text);
    }

    @Override
    public void sendContent(Content content) {
        // Forward multi-modal content to the wrapped leaf session. Without
        // this override AiStreamingSession inherits the interface default,
        // which drops binary parts to a metadata breadcrumb — that is the
        // wrong shape for an AiEndpoint-attached session where the delegate
        // is typically a DefaultStreamingSession that can emit the binary
        // frame on the wire.
        if (parked || mutedUntil != null) {
            return;
        }
        lastActivityMillis = System.currentTimeMillis();
        delegate.sendContent(content);
    }

    @Override
    public void sendMetadata(String key, Object value) {
        if (parked || mutedUntil != null) {
            return;
        }
        lastActivityMillis = System.currentTimeMillis();
        delegate.sendMetadata(key, value);
    }

    @Override
    public void progress(String message) {
        if (parked || mutedUntil != null) {
            return;
        }
        lastActivityMillis = System.currentTimeMillis();
        delegate.progress(message);
    }

    @Override
    public void onTerminate(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        if (terminated.get()) {
            // Already terminated — close immediately rather than leak.
            closeQuietly(resource);
            return;
        }
        terminateHooks.add(resource);
        if (terminated.get() && terminateHooks.remove(resource)) {
            // Lost the race with fireTerminate(); ensure it still gets closed.
            closeQuietly(resource);
        }
    }

    /**
     * Close every registered teardown resource exactly once. Invoked from all
     * terminal paths so a session-scoped resource is released on success,
     * failure, and cancel alike (Correctness Invariant #2).
     */
    private void fireTerminate() {
        if (!terminated.compareAndSet(false, true)) {
            return;
        }
        var turn = sessionId();
        if (turn != null) {
            TURN_DEADLINES.remove(turn);
        }
        var id = this.runId;
        if (id != null) {
            RUN_SESSIONS.remove(id, this);
        }
        for (var resource : terminateHooks) {
            closeQuietly(resource);
        }
        terminateHooks.clear();
    }

    private void closeQuietly(AutoCloseable resource) {
        try {
            resource.close();
        } catch (Exception e) {
            // Best-effort per resource: one failure must not block the rest.
            logger.warn("Failed to close session-scoped resource {}: {}",
                    resource.getClass().getName(), e.getMessage(), e);
        }
    }

    /**
     * Send the {@code cancelled} frame of a model call
     * {@link #cancelInflight(RunCancelledException.Reason)} cut short, once.
     * Returns {@code true} when it did, so the caller drops the
     * {@code complete} it was about to send.
     */
    private boolean endCancelledCall() {
        // One at a time: a runtime's own complete() racing the waiter that
        // writes the cancelled frame (a cancelled handle settles at once, its
        // model call unwinds after) waits for that frame, then is dropped.
        synchronized (cancelledCallLock) {
            var reason = cancelledReason.getAndSet(null);
            if (reason == null) {
                return cancelledCallEnded;
            }
            cancelledCallEnded = true;
            error(new RunCancelledException(reason));
            return true;
        }
    }

    /**
     * The turn of this session was handed off to another agent's run, which
     * answers it and writes its terminal frame: this session's part of the
     * turn ends here, with no frame of its own, its session-scoped resources
     * closed and the session no longer reached through its connection.
     */
    public void endHandedOffTurn() {
        fireTerminate();
        removeActiveSession(this);
    }

    @Override
    public void complete() {
        if (parked) {
            return;
        }
        if (firingBeforeCompletion == Thread.currentThread()) {
            logger.warn("AiInterceptor.beforeCompletion invoked complete() on its session; "
                    + "ignoring — hooks must not invoke terminal methods");
            return;
        }
        if (endCancelledCall()) {
            return;
        }
        fireBeforeCompletion();
        fireTerminate();
        removeActiveSession(this);
        if (afterOpenTurnEnded("complete")) {
            return;
        }
        delegate.complete();
    }

    @Override
    public void complete(String summary) {
        if (parked) {
            return;
        }
        if (firingBeforeCompletion == Thread.currentThread()) {
            logger.warn("AiInterceptor.beforeCompletion invoked complete(summary) on its session; "
                    + "ignoring — hooks must not invoke terminal methods");
            return;
        }
        if (endCancelledCall()) {
            return;
        }
        fireBeforeCompletion();
        fireTerminate();
        removeActiveSession(this);
        if (afterOpenTurnEnded("complete")) {
            return;
        }
        delegate.complete(summary);
    }

    @Override
    public void error(Throwable t) {
        if (parked) {
            logger.trace("Dropping an error of parked run {}", runId, t);
            return;
        }
        if (firingBeforeCompletion == Thread.currentThread()) {
            logger.warn("AiInterceptor.beforeCompletion invoked error() on its session; "
                    + "ignoring — hooks must not invoke terminal methods");
            return;
        }
        if (cancelledCallEnded && !(t instanceof RunCancelledException)) {
            // The cancelled frame already ended the call: the failure its
            // runtime reports for the cut is not a second terminal.
            logger.trace("Dropping an error after the cancelled frame", t);
            return;
        }
        // The hook's contract is "the turn completed", so the error terminal
        // path never fires it — but it MUST consume the armed context, or a
        // later complete() from a runtime bridge (caller-initiated cancel
        // completes the session after the error) would fire the hook for a
        // turn that did not complete.
        beforeCompletionContext.set(null);
        fireTerminate();
        removeActiveSession(this);
        // A call cut short by cancelInflight ends as cancelled even when its
        // runtime reports the cancel as a failure of its own: one terminal
        // frame, the cancelled one.
        var reason = cancelledReason.getAndSet(null);
        if (afterOpenTurnEnded("error")) {
            return;
        }
        var ending = reason != null && !(t instanceof RunCancelledException)
                ? new RunCancelledException(reason) : t;
        var meter = callMeter;
        if (meter != null && ending instanceof RunCancelledException cancelled) {
            meter.cancelled(cancelled.reason());
        }
        delegate.error(ending);
    }

    /**
     * Whether a terminal call comes after the end of a turn whose
     * {@code @Prompt} method returned with the session open, the end its
     * session already forwarded (a writer completing a turn that was
     * cancelled): it is dropped, so the decorators under this session —
     * metrics and tracing among them — see the turn end once. The first
     * terminal call of such a turn claims its end.
     */
    private boolean afterOpenTurnEnded(String call) {
        if (!(promptReturnedOpen || turnEndedByCancel) || openTurnEnded.compareAndSet(false, true)) {
            return false;
        }
        logger.trace("Dropping a {} of session {}: its turn already ended", call, sessionId());
        return true;
    }

    /**
     * Run {@link AiInterceptor#beforeCompletion} in LIFO order (mirroring
     * postProcess) against the composed decorator target of the current turn,
     * BEFORE the terminal complete frame is forwarded to the delegate — the
     * last moment {@code sendMetadata}/{@code emit} still reach the wire. The
     * armed context is CONSUMED atomically ({@code getAndSet(null)}), so
     * concurrent or repeated terminal calls can never double-fire the hooks.
     * A throwing hook — including an {@link Error} such as
     * {@link AssertionError} — is logged and skipped so it can never suppress
     * the terminal frame (Correctness Invariant #2). No-op when no
     * {@code stream()} armed a context (e.g. a {@code @Prompt} that completes
     * without streaming).
     *
     * <p>Bounded residual edge: a pathological trailing terminal call from a
     * cancelled PRIOR turn may consume the context the next {@code stream()}
     * just armed, firing that turn's hooks early. The atomic consume bounds
     * the damage to one early fire — never two fires, never a hang.</p>
     */
    private void fireBeforeCompletion() {
        var ctx = beforeCompletionContext.getAndSet(null);
        if (ctx == null) {
            return;
        }
        firingBeforeCompletion = Thread.currentThread();
        try {
            for (int i = interceptors.size() - 1; i >= 0; i--) {
                try {
                    interceptors.get(i).beforeCompletion(ctx.request(), ctx.target(), runResource);
                } catch (Throwable t) {
                    // Throwable, not Exception: an AssertionError escaping here
                    // would skip the terminal frame below and hang the client.
                    logger.warn("AiInterceptor.beforeCompletion failed: {}",
                            interceptors.get(i).getClass().getName(), t);
                }
            }
        } finally {
            firingBeforeCompletion = null;
        }
    }

    /**
     * The final {@link AiRequest} and composed decorator target of one
     * {@code stream()} turn. Consumed atomically from
     * {@link #beforeCompletionContext} by the first terminal call, so
     * overlapping terminal calls (a runtime that calls {@code complete()}
     * twice) fire the hook once.
     */
    private record BeforeCompletionContext(AiRequest request, StreamingSession target) {
    }

    @Override
    public void emit(AiEvent event) {
        if (parked) {
            return;
        }
        if (mutedUntil != null && !(event instanceof AiEvent.Complete) && !(event instanceof AiEvent.Error)) {
            return;
        }
        lastActivityMillis = System.currentTimeMillis();
        if ((event instanceof AiEvent.Complete || event instanceof AiEvent.Error)
                && (endCancelledCall() || afterOpenTurnEnded("terminal event"))) {
            return;
        }
        observeLineageToolEvent(event);
        delegate.emit(event);
    }

    /**
     * Hand a tool event to the turn's lineage layer. Every event of the turn
     * reaches this session once: those the runtime emits through the composed
     * chain, and those the {@code @Prompt} method emits on the session
     * directly, before or after it calls {@code stream()}, which never cross
     * the chain. One emitted before the chain exists is kept until it does.
     */
    private void observeLineageToolEvent(AiEvent event) {
        if (!(event instanceof AiEvent.ToolStart || event instanceof AiEvent.ToolResult
                || event instanceof AiEvent.ToolError)) {
            return;
        }
        synchronized (lineageLock) {
            if (turnLineage != null && turnLineage.isRecorded()) {
                // That model call's entry is written: this event belongs to
                // whatever the @Prompt method dispatches next.
                turnLineage = null;
            }
            if (turnLineage != null) {
                turnLineage.observeToolEvent(event);
                return;
            }
            if (org.atmosphere.ai.lineage.LineageRecorderHolder.get()
                    == org.atmosphere.ai.lineage.LineageRecorder.NOOP) {
                return;
            }
            if (pendingLineageToolEvents.size() < MAX_PENDING_LINEAGE_TOOL_EVENTS) {
                pendingLineageToolEvents.add(new PendingToolEvent(event, java.time.Instant.now()));
            } else if (!pendingLineageOverflowLogged) {
                pendingLineageOverflowLogged = true;
                logger.warn("Session {} emitted more than {} tool events before its model call; "
                        + "the rest are left out of its lineage entry",
                        sessionId(), MAX_PENDING_LINEAGE_TOOL_EVENTS);
            }
        }
    }

    /** Make {@code lineage} the turn's lineage layer and replay the events kept for it. */
    private void attachTurnLineage(org.atmosphere.ai.lineage.LineageCapturingSession lineage) {
        if (lineage == null) {
            return;
        }
        synchronized (lineageLock) {
            turnLineage = lineage;
            lineageAttachments++;
            for (var pending : pendingLineageToolEvents) {
                lineage.observeToolEvent(pending.event(), pending.at());
            }
            pendingLineageToolEvents.clear();
            pendingLineageOverflowLogged = false;
        }
    }

    /**
     * Drop the kept tool events when a {@code stream()} ended without attaching
     * a lineage layer (the turn was cancelled, refused or denied before its
     * model call): they belong to that turn, which records no entry, and must
     * not be replayed as the next turn's.
     *
     * @param attachedBefore {@link #lineageAttachments} when that call began
     */
    private void discardUnattachedLineageEvents(int attachedBefore) {
        synchronized (lineageLock) {
            if (lineageAttachments == attachedBefore) {
                pendingLineageToolEvents.clear();
                pendingLineageOverflowLogged = false;
            }
        }
    }

    @Override
    public boolean isClosed() {
        return delegate.isClosed();
    }

    @Override
    public boolean hasErrored() {
        return delegate.hasErrored();
    }

    // visible for testing
    ExecutionHandle currentHandle() {
        return currentHandle;
    }

    // visible for testing
    AgentRuntime runtime() {
        return runtime;
    }

    List<AiInterceptor> interceptors() {
        return interceptors;
    }

    String systemPrompt() {
        return systemPrompt;
    }

    private static String extractAttribute(org.atmosphere.cpr.AtmosphereResource resource, String key) {
        var attr = resource.getRequest().getAttribute(key);
        return attr != null ? attr.toString() : null;
    }
}
