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
import org.atmosphere.ai.governance.GovernanceDecisionLog;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.GovernanceTracer;
import org.atmosphere.ai.governance.PolicyAsGuardrail;
import org.atmosphere.ai.governance.PolicyContext;
import org.atmosphere.ai.governance.PolicyDecision;
import org.atmosphere.ai.governance.scope.ScopePolicy;
import org.atmosphere.ai.governance.scope.ScopePolicyInstaller;
import org.atmosphere.ai.tool.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Resource-free AI pipeline that processes messages through the full AI chain
 * (memory, tools, guardrails, RAG, metrics) without requiring an
 * {@link org.atmosphere.cpr.AtmosphereResource}.
 *
 * <p>Used by the channel bridge to route external messaging platform messages
 * (Slack, Telegram, etc.) through the same pipeline as WebSocket clients.
 * {@link AiInterceptor} is intentionally excluded because its interface
 * requires {@code AtmosphereResource}.</p>
 */
public class AiPipeline {

    private static final Logger logger = LoggerFactory.getLogger(AiPipeline.class);

    private final AgentRuntime runtime;
    private final String systemPrompt;
    private final String model;
    private final AiConversationMemory memory;
    private final ToolRegistry toolRegistry;
    private final List<AiGuardrail> guardrails;
    private final List<GovernancePolicy> policies;
    /**
     * The pipeline whose endpoint scope admitted the inbound message of the
     * {@code @Prompt} call running on this thread (see {@link #admitScope}).
     */
    private static final ThreadLocal<AiPipeline> SCOPE_ADMITTED = new ThreadLocal<>();
    private final List<ContextProvider> contextProviders;
    private final AiMetrics metrics;
    private final Class<?> responseType;
    // Phase 0 HITL gap fix: the pipeline owns its own ApprovalRegistry so
    // @Agent / @Coordinator / AG-UI / channel paths honor @RequiresApproval
    // tools identically to the @AiEndpoint websocket path. Each execute()
    // call derives a strategy from this registry and threads it into the
    // 15-arg AgentExecutionContext constructor so ToolExecutionHelper's
    // unified gate actually fires. Callers can route protocol-specific
    // approval messages through {@link #tryResolveApproval(String)}.
    private final ApprovalRegistry approvalRegistry = new ApprovalRegistry();
    /** Pipeline-level response cache. Null by default (cache disabled). */
    private volatile org.atmosphere.ai.cache.ResponseCache responseCache;
    private volatile java.time.Duration responseCacheTtl = java.time.Duration.ofMinutes(5);

    /**
     * Registration-time injectables threaded into the tool-execution scope of
     * the resource-free dispatch paths — see {@link #setToolInjectables}.
     */
    private volatile java.util.Map<Class<?>, Object> toolInjectables = java.util.Map.of();
    /** Where this pipeline's human-input answers go ({@link #setHumanInputs}). */
    private volatile org.atmosphere.ai.human.HumanInputs humanInputs;
    /**
     * Default pipeline-level caching policy. When non-null and non-NONE,
     * every {@link #execute(String, String, StreamingSession)} call seeds a
     * {@link org.atmosphere.ai.llm.CacheHint} into the request metadata so
     * the cache gate becomes reachable on the channel-bridge path. Callers
     * that want per-request control use
     * {@link #execute(String, String, StreamingSession, java.util.Map)}
     * and pass their own {@code ai.cache.hint} entry in the metadata map.
     */
    private volatile org.atmosphere.ai.llm.CacheHint.CachePolicy defaultCachePolicy;
    /**
     * Pipeline-level default {@link AiBudget}. When set and {@link AiBudget#enforced()},
     * every {@link #execute(String, String, StreamingSession)} call wraps its
     * session in a {@link BudgetCapturingSession}. Per-request callers can
     * override via the {@code ai.budget} metadata key supplied to the
     * 4-arg execute overload, mirroring how {@link org.atmosphere.ai.llm.CacheHint}
     * is threaded.
     */
    private volatile AiBudget defaultBudget;
    /**
     * Pipeline-level default {@link AiConfidenceElicitation}. When set,
     * every {@link #execute(String, String, StreamingSession)} call wraps
     * its session in a {@link ConfidenceCapturingSession} and augments
     * the system prompt with the elicitation cue. Per-request callers
     * can override via the {@code ai.confidence.elicitation} metadata
     * key, mirroring how {@link AiBudget} and
     * {@link org.atmosphere.ai.llm.CacheHint} are threaded.
     */
    private volatile AiConfidenceElicitation defaultConfidenceElicitation;
    /**
     * Pipeline-level default {@link ConfidenceRouting}. When set, every
     * completed turn is routed on its confidence; per-request callers
     * override via the {@code ai.confidence.routing} metadata key.
     */
    private volatile ConfidenceRouting defaultConfidenceRouting;
    /**
     * Pipeline-level default {@link org.atmosphere.ai.intent.IntentRouting}.
     * When set, every admitted request is routed to a deterministic handler,
     * the LLM, or a person before dispatch; per-request callers override via
     * the {@code ai.intent.routing} metadata key.
     */
    private volatile org.atmosphere.ai.intent.IntentRouting defaultIntentRouting;
    /**
     * Whether a CONFIRM-tier intent choice can be confirmed on the surface this
     * pipeline serves, i.e. whether anything feeds the requester's answer to
     * {@link #tryResolveApproval(String)}. When {@code false}, CONFIRM escalates
     * at once instead of parking the request until the confirmation expires.
     */
    private volatile boolean intentConfirmationAvailable = true;
    /**
     * Pipeline-level default {@link AiStructuredRetry}. When set and enabled,
     * every {@link #execute(String, String, StreamingSession)} call seeds it
     * into the request metadata so structured-output turns self-heal on schema
     * failures. Per-request callers override via the {@code ai.structured.retry}
     * metadata key, mirroring how {@link AiBudget} is threaded.
     */
    private volatile AiStructuredRetry defaultStructuredRetry;
    /**
     * Cap on tools handed to the model per turn; {@code <= 0} injects every
     * registered tool. When a larger catalog exists, the tools are pre-filtered
     * to the most relevant for the message via {@link org.atmosphere.ai.tool.ToolSelection}.
     */
    private volatile int maxToolsPerRequest;
    /**
     * The agent a lineage entry names when the request carries no agent id of
     * its own: the {@code @Agent} / {@code @Coordinator} this pipeline serves.
     */
    private volatile String lineageAgentId;
    /**
     * Metadata key emitted on both cache hit ({@code true}) and cache miss
     * ({@code false}) when the pipeline's cache gate fires. Mirrors the
     * naming convention of {@code ai.tokens.input}/{@code ai.tokens.output}
     * — a single canonical framework-level signal that observers
     * (e2e specs, metrics, audit) can read without reaching into
     * sample-level shims.
     */
    public static final String CACHE_HIT_METADATA_KEY = "ai.cache.hit";

    /**
     * Metadata key carrying caller-supplied conversation history
     * ({@code List<ChatMessage>}) into {@link #execute(String, String,
     * StreamingSession, Map)}. Applied when the pipeline has no
     * {@link AiConversationMemory} of its own — the OpenAI-compatible
     * endpoint uses it so a standard client's system prompt and prior turns
     * reach the model instead of being silently discarded. Consumed before
     * the metadata map is handed to the provider.
     */
    public static final String REQUEST_HISTORY_METADATA_KEY = "ai.request.history";

    public AiPipeline(AgentRuntime runtime, String systemPrompt, String model,
                      AiConversationMemory memory, ToolRegistry toolRegistry,
                      List<AiGuardrail> guardrails, List<ContextProvider> contextProviders,
                      AiMetrics metrics) {
        this(runtime, systemPrompt, model, memory, toolRegistry, guardrails,
                List.of(), contextProviders, metrics, null);
    }

    public AiPipeline(AgentRuntime runtime, String systemPrompt, String model,
                      AiConversationMemory memory, ToolRegistry toolRegistry,
                      List<AiGuardrail> guardrails, List<ContextProvider> contextProviders,
                      AiMetrics metrics, Class<?> responseType) {
        this(runtime, systemPrompt, model, memory, toolRegistry, guardrails,
                List.of(), contextProviders, metrics, responseType);
    }

    /**
     * Canonical constructor that accepts both imperative guardrails and declarative
     * governance policies. Policies are evaluated after guardrails on the admission
     * path (matching the configured order) and piggy-back on
     * {@link GuardrailCapturingSession} for post-response evaluation via a
     * {@link PolicyAsGuardrail} adapter.
     */
    public AiPipeline(AgentRuntime runtime, String systemPrompt, String model,
                      AiConversationMemory memory, ToolRegistry toolRegistry,
                      List<AiGuardrail> guardrails,
                      List<GovernancePolicy> policies,
                      List<ContextProvider> contextProviders,
                      AiMetrics metrics, Class<?> responseType) {
        this.runtime = runtime;
        this.systemPrompt = systemPrompt != null ? systemPrompt : "";
        this.model = model;
        this.memory = memory;
        this.toolRegistry = toolRegistry;
        this.guardrails = guardrails != null ? guardrails : List.of();
        this.policies = policies != null ? List.copyOf(policies) : List.of();
        this.contextProviders = contextProviders != null ? contextProviders : List.of();
        this.metrics = org.atmosphere.ai.jfr.CompositeAiMetrics.withJfr(
                metrics != null ? metrics : AiMetrics.NOOP);
        this.responseType = responseType;
    }

    /** Declarative policies installed on this pipeline (never {@code null}, may be empty). */
    public List<GovernancePolicy> policies() {
        return policies;
    }

    /**
     * Route a protocol-specific approval message ({@code /__approval/<id>/approve}
     * or {@code /deny}) through the pipeline's approval registry so the parked
     * virtual thread in {@code ToolExecutionHelper.executeWithApproval} resumes.
     * Callers on A2A / @Coordinator / AG-UI / Slack / Telegram / Discord /
     * WhatsApp wire their protocol's approval decision to this method.
     *
     * <p>Only returns {@code true} when the registry actually matched and
     * resolved a pending approval. {@link ApprovalRegistry.ResolveResult#UNKNOWN_ID}
     * (stale, expired, or owned by another registry) and
     * {@link ApprovalRegistry.ResolveResult#NOT_APPROVAL_MESSAGE} both fall through so
     * the message propagates to the rest of the pipeline as normal input.
     *
     * <p>Resolves an approval whichever conversation parked it: for code that
     * has itself decided the sender may answer. A surface that receives answers
     * from clients passes who sent it
     * ({@link #tryResolveApproval(String, PipelineCaller)}).
     *
     * @param message the incoming approval-protocol message
     * @return {@code true} if the message resolved a pending approval in this pipeline
     */
    public boolean tryResolveApproval(String message) {
        return tryResolveApproval(message, null);
    }

    /**
     * {@link #tryResolveApproval(String)} for an answer whose sender the
     * dispatching code knows. A tool approval or an intent confirmation is
     * resolved only when the caller's {@link PipelineCaller#approvalOwner()} is
     * the one of the turn that parked it; otherwise it stays pending. A
     * human-input answer
     * ({@code /__approval/hin_…}, {@link org.atmosphere.ai.human.HumanInputs})
     * goes to the questions of this pipeline's application
     * ({@link #setHumanInputs}), answered by {@code caller}'s user as the code
     * that built it asserts it (anonymous when unknown) with no roles; it is
     * never a tool approval. A surface that receives one must not run it as a
     * prompt, whatever this returns
     * ({@link org.atmosphere.ai.human.HumanInputs#isHumanInputMessage}).
     *
     * @param message the incoming approval-protocol message
     * @param caller  who sent it, or {@code null} when unknown
     * @return {@code true} if the message resolved a pending approval, or a
     *         pending human-input question accepted it
     */
    public boolean tryResolveApproval(String message, PipelineCaller caller) {
        if (org.atmosphere.ai.human.HumanInputs.isHumanInputMessage(message)) {
            var inputs = humanInputs();
            if (inputs == null) {
                logger.warn("Human input answer reached a pipeline with no human input registry; ignored");
                return false;
            }
            var answerer = org.atmosphere.ai.human.HumanInputs.Answerer.pipeline(
                    caller != null ? caller.userId() : null);
            return inputs.answer(message, answerer)
                    == org.atmosphere.ai.human.HumanInputs.AnswerOutcome.ACCEPTED;
        }
        var result = caller != null
                ? approvalRegistry.resolve(message, caller.approvalOwner())
                : approvalRegistry.resolve(message);
        return result == ApprovalRegistry.ResolveResult.RESOLVED;
    }

    /**
     * The human-input questions of this pipeline's application: the registry set
     * by {@link #setHumanInputs}, else the one of the {@code HumanDesk} among
     * its {@linkplain #setToolInjectables tool injectables} (the desk its
     * {@code @Prompt} bodies receive); {@code null} when it has neither.
     */
    public org.atmosphere.ai.human.HumanInputs humanInputs() {
        var own = humanInputs;
        if (own != null) {
            return own;
        }
        return toolInjectables.get(org.atmosphere.ai.human.HumanDesk.class)
                instanceof org.atmosphere.ai.human.HumanDesk desk
                ? org.atmosphere.ai.human.HumanInputs.forDesk(desk).orElse(null) : null;
    }

    /**
     * Set where this pipeline's human-input answers go: the questions of its
     * application ({@link org.atmosphere.ai.human.HumanInputs#of}).
     *
     * @param inputs the registry, or {@code null} to use the desk's
     */
    public void setHumanInputs(org.atmosphere.ai.human.HumanInputs inputs) {
        this.humanInputs = inputs;
    }

    /**
     * Attach a pipeline-level {@link org.atmosphere.ai.cache.ResponseCache}.
     * When set AND the request's {@link org.atmosphere.ai.llm.CacheHint} is
     * opted in, the pipeline consults the cache before calling the runtime;
     * on cache miss, it wraps the target session in a
     * {@link org.atmosphere.ai.cache.CachingStreamingSession} to capture the
     * response for later replay. Works across all runtimes because it lives
     * at the pipeline layer, not the provider wire.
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

    public org.atmosphere.ai.cache.ResponseCache responseCache() {
        return responseCache;
    }

    /**
     * Install a pipeline-level default cache policy. Every
     * {@link #execute(String, String, StreamingSession)} call seeds a
     * {@link org.atmosphere.ai.llm.CacheHint} with this policy into the
     * request metadata before the cache gate runs, so the channel-bridge
     * public entry becomes a first-class cache consumer — closing the gap
     * where {@code execute(...)} previously hardcoded {@code Map.of()} and
     * left the {@code cacheSafe} branch unreachable via the public API.
     *
     * <p>Pass {@link org.atmosphere.ai.llm.CacheHint.CachePolicy#NONE} or
     * {@code null} to disable the default; per-request callers can still
     * supply their own {@link org.atmosphere.ai.llm.CacheHint}
     * via {@link #execute(String, String, StreamingSession, java.util.Map)}.
     *
     * @param policy caller intent; ignored when {@code null}
     */
    public void setDefaultCachePolicy(org.atmosphere.ai.llm.CacheHint.CachePolicy policy) {
        this.defaultCachePolicy = policy;
    }

    /**
     * Install a pipeline-level default {@link AiBudget}. The budget is the
     * framework-level circuit breaker that prevents runaway tool-loops and
     * cost spirals — when an in-flight call exceeds any configured limit
     * (input/output/total tokens, step count, wall clock), the pipeline
     * routes an {@link AiBudgetExceededException} through
     * {@link StreamingSession#error(Throwable)} and short-circuits the
     * remaining stream.
     *
     * <p>Pass {@code null} or {@link AiBudget#UNLIMITED} to disable enforcement.
     * Per-request callers can supply their own budget via the {@code ai.budget}
     * metadata key in the 4-arg {@link #execute(String, String, StreamingSession, java.util.Map)}
     * overload — caller-supplied budgets win over the pipeline default.</p>
     *
     * @param budget budget to enforce, or {@code null} to disable
     */
    public void setDefaultBudget(AiBudget budget) {
        this.defaultBudget = budget;
    }

    /** The currently configured pipeline default budget; {@code null} when none. */
    public AiBudget defaultBudget() {
        return defaultBudget;
    }

    /**
     * Install a pipeline-level default {@link AiConfidenceElicitation}.
     * When non-null, every {@link #execute(String, String, StreamingSession)}
     * call wraps its session in a {@link ConfidenceCapturingSession} that
     * (a) parses the model-reported confidence field on stream completion
     * and (b) fires {@link StreamingSession#confidence(AiConfidence)} with
     * {@link AiConfidence.Source#MODEL_REPORTED_FIELD}. The pipeline also
     * augments the system prompt with {@link AiConfidenceElicitation#effectiveCue()}
     * so the model knows to emit the field.
     *
     * <p>Per-request callers can override via the
     * {@code ai.confidence.elicitation} metadata key in the 4-arg
     * {@link #execute(String, String, StreamingSession, java.util.Map)}
     * overload — caller-supplied elicitations win.</p>
     *
     * @param elicitation elicitation to install, or {@code null} to disable
     */
    public void setDefaultConfidenceElicitation(AiConfidenceElicitation elicitation) {
        this.defaultConfidenceElicitation = elicitation;
    }

    /** The currently configured pipeline default elicitation; {@code null} when none. */
    public AiConfidenceElicitation defaultConfidenceElicitation() {
        return defaultConfidenceElicitation;
    }

    /**
     * Install a pipeline-level default {@link ConfidenceRouting}. When
     * non-null, every {@link #execute(String, String, StreamingSession)}
     * call routes its completed turn to {@link ConfidenceRoute#ACT},
     * {@link ConfidenceRoute#CONFIRM} or {@link ConfidenceRoute#ESCALATE},
     * emits the route as {@value ConfidenceRouting#ROUTE_METADATA_KEY} and
     * calls the routing's decision handler. Installs the default
     * elicitation when none is configured, so a signal exists.
     *
     * <p>Per-request callers can override via the
     * {@code ai.confidence.routing} metadata key — caller-supplied
     * routings win.</p>
     *
     * @param routing routing to install, or {@code null} to disable
     */
    public void setDefaultConfidenceRouting(ConfidenceRouting routing) {
        this.defaultConfidenceRouting = routing;
    }

    /** The currently configured pipeline default routing; {@code null} when none. */
    public ConfidenceRouting defaultConfidenceRouting() {
        return defaultConfidenceRouting;
    }

    /**
     * Install a pipeline-level default {@link org.atmosphere.ai.intent.IntentRouting}.
     * When non-null, every admitted request (after guardrails and governance
     * policies) is classified with one {@code Question.Choice} over the
     * routing's routes and sent to a deterministic handler, the normal LLM
     * path, or the human route — identically to the {@code @AiEndpoint} path.
     * A CONFIRM-tier choice is confirmed through this pipeline's approval
     * registry ({@link #tryResolveApproval(String)}), unless
     * {@link #setIntentConfirmationAvailable(boolean)} says nothing can answer
     * on this surface, in which case it escalates at once.
     *
     * <p>Per-request callers can override via the {@code ai.intent.routing}
     * metadata key — caller-supplied routings win.</p>
     *
     * @param routing routing to install, or {@code null} to disable
     */
    public void setDefaultIntentRouting(org.atmosphere.ai.intent.IntentRouting routing) {
        this.defaultIntentRouting = routing;
    }

    /** The currently configured pipeline default intent routing; {@code null} when none. */
    public org.atmosphere.ai.intent.IntentRouting defaultIntentRouting() {
        return defaultIntentRouting;
    }

    /**
     * Declare whether the surface this pipeline serves can deliver the
     * requester's answer to a CONFIRM-tier intent confirmation through
     * {@link #tryResolveApproval(String)}. Defaults to {@code true}. A surface
     * with no such channel (the OpenAI-compatible and batch serving of an
     * {@code @AiEndpoint}) sets {@code false}: a CONFIRM-tier choice then
     * escalates to the human route immediately — an unconfirmed choice never
     * acts, and no request is parked for a confirmation nobody can send.
     *
     * @param available whether confirmations can be answered on this surface
     */
    public void setIntentConfirmationAvailable(boolean available) {
        this.intentConfirmationAvailable = available;
    }

    /** Whether a CONFIRM-tier intent choice can be confirmed on this pipeline's surface. */
    public boolean intentConfirmationAvailable() {
        return intentConfirmationAvailable;
    }

    /**
     * Install a pipeline-level default {@link AiStructuredRetry}. Applies only
     * to structured-output turns (those with a declared response type). Per-request
     * callers override via the {@code ai.structured.retry} metadata key in the
     * 4-arg execute overload — caller-supplied retry wins.
     *
     * @param retry retry to install, or {@code null} to disable
     */
    public void setDefaultStructuredRetry(AiStructuredRetry retry) {
        this.defaultStructuredRetry = retry;
    }

    /** The currently configured pipeline default structured retry; {@code null} when none. */
    public AiStructuredRetry defaultStructuredRetry() {
        return defaultStructuredRetry;
    }

    /**
     * Cap the number of tools handed to the model per turn (dynamic pre-filtering
     * to the most relevant for the message). {@code <= 0} disables the cap and
     * injects every registered tool.
     */
    public void setMaxToolsPerRequest(int maxToolsPerRequest) {
        this.maxToolsPerRequest = Math.max(0, maxToolsPerRequest);
    }

    /**
     * Name the agent this pipeline serves on the lineage entries of its turns,
     * as the web path does for the same agent, so a turn is attributed to it
     * whichever path dispatched it (Mode Parity, Invariant #7). Only the
     * lineage record reads it: the request and the runtime's execution context
     * keep the agent id the caller supplied.
     *
     * @param agentId the {@code @Agent} / {@code @Coordinator} name; {@code null}
     *                or blank names none
     */
    public void setLineageAgentId(String agentId) {
        this.lineageAgentId = agentId == null || agentId.isBlank() ? null : agentId;
    }

    /** Exposed so callers can share the registry for cross-pipeline deduplication. */
    public ApprovalRegistry approvalRegistry() {
        return approvalRegistry;
    }

    /**
     * The application this pipeline serves: the {@link AiEnvironment} of its
     * runtime, the same one its turns resolve settings and knobs through.
     */
    public AiEnvironment environment() {
        return AiEnvironment.of(runtime);
    }

    /**
     * The structured type this pipeline declares for every turn
     * ({@code responseAs} on {@code @Agent} / {@code @AiEndpoint}); empty when
     * a turn may name its own through {@code ai.responseType}.
     */
    public java.util.Optional<Class<?>> declaredResponseType() {
        return java.util.Optional.ofNullable(responseType);
    }

    /**
     * Thread the endpoint's registration-time injectables (AgentFleet,
     * AgentState, AgentPlanStore, AgentFileSystemProvider, ...) through the
     * tool-execution scope of this pipeline's resource-free dispatch paths
     * (channel bridges, A2A, AG-UI, coordinator-local). The web path gets the
     * same map from {@code AiEndpointHandler}; setting it here keeps the
     * registered tools working identically on every invocation mode
     * (Correctness Invariant #7, Mode Parity). Dispatch-time session entries
     * win on key conflict.
     *
     * @param injectables type-to-instance map, defensively copied;
     *                    {@code null} clears
     */
    public void setToolInjectables(java.util.Map<Class<?>, Object> injectables) {
        this.toolInjectables = injectables == null
                ? java.util.Map.of() : java.util.Map.copyOf(injectables);
    }

    /** The configured tool injectables (never {@code null}, may be empty). */
    public java.util.Map<Class<?>, Object> toolInjectables() {
        return toolInjectables;
    }

    /**
     * Admit the inbound user message of a protocol turn (A2A, AG-UI) against
     * this pipeline's endpoint scope before the bridge invokes the
     * {@code @Prompt} method — the counterpart of the web path's
     * {@code AiStreamingSession.admitScope}. Scope confines what the user asked:
     * an off-scope message must not run the method (a coordinator's fleet
     * dispatch, its tool calls), and the prompts the method composes from agent
     * or web-search output are not the user's request.
     *
     * <p>When every scope policy admits the message, the returned handle marks
     * this pipeline admitted on the calling thread until it is closed: while it
     * is open, {@link #execute} skips this pipeline's endpoint scope policies
     * for prompts streamed from that thread. Per-request scopes, other
     * pipelines and prompts streamed from other threads are evaluated as usual.
     * When a policy rewrites or denies the message the result is empty and the
     * caller streams the inbound message, which renders the redirect or the
     * denial through {@link #execute}.</p>
     *
     * @param clientId conversation key, as passed to {@link #execute}
     * @param message  the inbound user message
     * @return the open admission to close when the {@code @Prompt} call ends,
     *         or empty when the message breached (or a policy failed)
     */
    public java.util.Optional<AdmittedScope> admitScope(String clientId, String message) {
        var scopes = policies.stream()
                .filter(org.atmosphere.ai.governance.scope.ScopePolicy.class::isInstance)
                .toList();
        if (!scopes.isEmpty()) {
            var history = memory != null
                    ? memory.getHistory(clientId)
                    : List.<org.atmosphere.ai.llm.ChatMessage>of();
            var request = new AiRequest(message,
                    ScopePolicyInstaller.hardenSystemPrompt(systemPrompt, policies), model,
                    null, clientId, null, clientId, Map.of(), history);
            var admitted = new ArrayList<Runnable>(scopes.size());
            for (var policy : scopes) {
                var ctx = PolicyContext.preAdmission(request);
                var startNs = System.nanoTime();
                PolicyDecision decision;
                try {
                    decision = policy.evaluate(ctx);
                } catch (RuntimeException e) {
                    // Fail closed: nothing is admitted, so streaming the inbound
                    // message evaluates the policy again and reports its failure.
                    logger.error("Scope admission of the inbound message failed (policy={})",
                            policy.name(), e);
                    return java.util.Optional.empty();
                }
                if (!(decision instanceof PolicyDecision.Admit)) {
                    // Recorded once, by execute, when the caller streams the message.
                    return java.util.Optional.empty();
                }
                var evalMs = (System.nanoTime() - startNs) / 1_000_000.0;
                admitted.add(() -> GovernanceDecisionLog.installed().record(
                        GovernanceDecisionLog.entry(policy, ctx, "admit", "", evalMs)));
            }
            admitted.forEach(Runnable::run);
        }
        var previous = SCOPE_ADMITTED.get();
        SCOPE_ADMITTED.set(this);
        return java.util.Optional.of(new AdmittedScope(previous));
    }

    /**
     * An open admission from {@link #admitScope}: closing it ends the
     * {@code @Prompt} call's admitted turn on the thread that opened it.
     * Close-once; close it on the opening thread.
     */
    public static final class AdmittedScope implements AutoCloseable {
        private final AiPipeline previous;
        private final java.util.concurrent.atomic.AtomicBoolean closed =
                new java.util.concurrent.atomic.AtomicBoolean();

        private AdmittedScope(AiPipeline previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            if (previous != null) {
                SCOPE_ADMITTED.set(previous);
            } else {
                SCOPE_ADMITTED.remove();
            }
        }
    }

    /**
     * Execute the full AI pipeline for the given message. Runs on the caller's
     * thread (typically a virtual thread from the channel bridge).
     *
     * <p>Equivalent to
     * {@link #execute(String, String, StreamingSession, java.util.Map)} with
     * an empty extra-metadata map; callers that want to ride a per-request
     * {@link org.atmosphere.ai.llm.CacheHint} or any other
     * {@code AgentExecutionContext} sidecar must use the 4-arg overload so
     * the metadata actually reaches the cache gate and the runtime bridge.</p>
     *
     * @param clientId conversation key for memory (e.g., "telegram:12345")
     * @param message  the user's message
     * @param session  the streaming session to push tokens through
     */
    public void execute(String clientId, String message, StreamingSession session) {
        execute(clientId, message, session, Map.of());
    }

    /**
     * Execute the full AI pipeline with caller-supplied request metadata.
     *
     * <p>The {@code extraMetadata} map is merged with the pipeline's default
     * cache policy (if any) and threaded through as
     * {@link AiRequest#metadata()} and {@link AgentExecutionContext#metadata()}
     * so downstream components — cache gate, runtime bridge, observability —
     * observe the caller's intent. When both the caller and the pipeline
     * default carry an {@code ai.cache.hint} key, the caller wins.</p>
     *
     * <p>Before this overload existed, {@link #execute(String, String, StreamingSession)}
     * hardcoded an empty metadata map, so
     * {@link org.atmosphere.ai.llm.CacheHint#from(AgentExecutionContext)}
     * always returned {@link org.atmosphere.ai.llm.CacheHint#none()} and the
     * cache branch in this method was dead code via the public API. The 4-arg
     * entry closes that gap and makes the {@code ResponseCache} SPI reachable
     * from channel bridges (Slack, Telegram, Discord, A2A) and from direct
     * test callers.</p>
     *
     * @param clientId      conversation key for memory (e.g., "telegram:12345")
     * @param message       the user's message
     * @param session       the streaming session to push tokens through
     * @param extraMetadata caller-supplied {@code AgentExecutionContext} metadata;
     *                      merged with any pipeline-default {@link org.atmosphere.ai.llm.CacheHint}
     */
    public void execute(String clientId, String message, StreamingSession session,
                        Map<String, Object> extraMetadata) {
        execute(new PipelineCaller(clientId, null), message, session, extraMetadata);
    }

    /**
     * {@link #execute(String, String, StreamingSession, Map)} for a caller
     * that names who it acts for: {@link PipelineCaller#userId()} becomes the
     * request's user, so lineage, audit and per-user state record a subject.
     * The user is asserted by the calling Java code, not authenticated here.
     *
     * @param caller        the conversation key and the user the turn acts for
     * @param message       the user's message
     * @param session       the streaming session to push tokens through
     * @param extraMetadata caller-supplied {@code AgentExecutionContext} metadata
     */
    public void execute(PipelineCaller caller, String message, StreamingSession session,
                        Map<String, Object> extraMetadata) {
        var clientId = caller.conversationId();
        // Session tape: wrap at METHOD ENTRY — before the guardrail / policy
        // admission loops — so pre-admission session.error() denials are taped
        // as ERROR runs (endpoint-path parity: AiStreamingSession routes
        // denials through its delegate, which the endpoint tape wraps). The
        // pipeline has no RunRegistry, so a tape-scoped run id is minted at
        // wrap and the conversation key is the clientId. Zero-cost no-op when
        // nothing is installed.
        if (org.atmosphere.ai.tape.TapeSupport.installed()) {
            // A fan-out child of a multi-agent coordination carries its parent
            // coordinator's tape run id in the request metadata; recording it as
            // parentRunId lets the whole team session replay as a tree.
            Object parentRun = extraMetadata.get(
                    org.atmosphere.ai.tape.TapeSupport.PARENT_RUN_METADATA_KEY);
            session = org.atmosphere.ai.tape.TapeSupport.wrap(session,
                    org.atmosphere.ai.tape.TapeRunInfo.pipeline(clientId, model,
                            runtime != null ? runtime.name() : null,
                            parentRun instanceof String s && !s.isBlank() ? s : null));
        }
        // A run its caller cancels (by interrupting the dispatching thread) ends
        // in the cancelled terminal, as on the @AiEndpoint path (Invariant #7);
        // above the tape so the tape records it too.
        var cancelSession = new PipelineCancelSession(session);
        session = cancelSession;
        try (var admission = new org.atmosphere.ai.governance.TurnAdmission()) {
            executeAdmitted(caller, message, cancelSession, extraMetadata, admission);
        } catch (RuntimeException e) {
            // A step that threw (memory, scope install, tool selection, the
            // runtime) must not leave the client waiting on a session nothing
            // will end; one that already ended it is not reported twice
            // (Correctness Invariant #2).
            if (!session.isClosed()) {
                session.error(e);
            }
            throw e;
        }
    }

    /**
     * The body of {@link #execute(String, String, StreamingSession, Map)} once
     * the session is wrapped: admission, request assembly and the runtime call.
     *
     * @param cancelSession the wrapped session the turn writes to
     * @param admission     what the policies hold until this method returns
     */
    private void executeAdmitted(PipelineCaller caller, String message, PipelineCancelSession cancelSession,
                                 Map<String, Object> extraMetadata,
                                 org.atmosphere.ai.governance.TurnAdmission admission) {
        var clientId = caller.conversationId();
        StreamingSession session = cancelSession;
        // Build the initial request metadata from the caller's map plus the
        // pipeline's default cache policy. When both sides carry an
        // {@code ai.cache.hint} the caller wins (putIfAbsent semantics on the
        // default path so callers can explicitly downgrade to
        // {@code CacheHint.none()} via the 4-arg execute overload).
        var baseMetadata = extraMetadata != null && !extraMetadata.isEmpty()
                ? new java.util.HashMap<String, Object>(extraMetadata)
                : new java.util.HashMap<String, Object>();

        // Client-supplied conversation history (OpenAI-compatible endpoint,
        // protocol bridges) rides REQUEST_HISTORY_METADATA_KEY and applies
        // when the pipeline has no memory of its own — without it, a
        // standard OpenAI client's history was silently discarded. The key
        // is consumed either way so the list never leaks into provider
        // request metadata.
        var suppliedHistory = consumeSuppliedHistory(baseMetadata);
        var history = memory != null
                ? memory.getHistory(clientId)
                : suppliedHistory;
        var pipelinePolicy = this.defaultCachePolicy;
        if (pipelinePolicy != null
                && pipelinePolicy != org.atmosphere.ai.llm.CacheHint.CachePolicy.NONE) {
            baseMetadata.putIfAbsent(
                    org.atmosphere.ai.llm.CacheHint.METADATA_KEY,
                    new org.atmosphere.ai.llm.CacheHint(pipelinePolicy,
                            java.util.Optional.empty(), java.util.Optional.empty()));
        }
        // Seed the pipeline-level default budget into request metadata only
        // when the caller has not provided their own. Caller wins, identical
        // semantics to the cache-hint seeding above.
        var pipelineBudget = this.defaultBudget;
        if (pipelineBudget != null && pipelineBudget.enforced()) {
            baseMetadata.putIfAbsent(AiBudget.METADATA_KEY, pipelineBudget);
        }
        // Same seeding pattern for the confidence elicitation. Caller-supplied
        // elicitation wins over the pipeline default.
        var pipelineElicitation = this.defaultConfidenceElicitation;
        if (pipelineElicitation != null) {
            baseMetadata.putIfAbsent(
                    AiConfidenceElicitation.METADATA_KEY, pipelineElicitation);
        }
        var pipelineRouting = this.defaultConfidenceRouting;
        if (pipelineRouting != null) {
            baseMetadata.putIfAbsent(ConfidenceRouting.METADATA_KEY, pipelineRouting);
        }
        // Seed the structured-output retry default. Caller-supplied retry wins.
        var pipelineRetry = this.defaultStructuredRetry;
        if (pipelineRetry != null && pipelineRetry.enabled()) {
            baseMetadata.putIfAbsent(AiStructuredRetry.METADATA_KEY, pipelineRetry);
        }

        // Intent routing: the caller's per-request routing wins over the
        // pipeline default. The key is consumed here so the routing (and the
        // handlers it carries) never reaches the provider request metadata.
        var intentRouting = IntentDispatch.resolve(baseMetadata, this.defaultIntentRouting)
                .orElse(null);
        baseMetadata.remove(org.atmosphere.ai.intent.IntentRouting.METADATA_KEY);

        // Per-request ScopePolicy install — an interceptor (e.g., classroom's
        // RoomContextInterceptor) may set a ScopeConfig under
        // ScopePolicy.REQUEST_SCOPE_METADATA_KEY to narrow scope for this
        // one turn. Consume the key here so it doesn't leak into the
        // provider request payload, then compose the transient policy ahead
        // of the endpoint-level chain so the scope-hardening preamble and the
        // pre/post-admission seams all observe it.
        // The guardrail is the pipeline's application's, so its embedding
        // runtime or decision model is that application's own.
        var environment = AiEnvironment.of(runtime);
        var requestScopePolicy = ScopePolicyInstaller.extract(baseMetadata, environment);
        var effectivePolicies = ScopePolicyInstaller.compose(requestScopePolicy, policies);

        // System-prompt hardening — ScopePolicy in the policy chain triggers
        // an unbypassable confinement preamble prepended to the developer's
        // system prompt. Runs at the pipeline layer (not the processor) so
        // sample code that calls session.stream(...) directly can't forget
        // or bypass it. Unrestricted ScopePolicies contribute nothing.
        var effectiveSystemPrompt = ScopePolicyInstaller.hardenSystemPrompt(
                systemPrompt, effectivePolicies);

        var request = new AiRequest(message, effectiveSystemPrompt, model,
                caller.userId(), clientId, null, clientId,
                java.util.Map.copyOf(baseMetadata), history);

        // Attach available tools, dynamically pre-filtered to the most relevant
        // when maxToolsPerRequest caps a large catalog (Mode Parity with
        // AiStreamingSession; <= 0 injects every tool).
        if (toolRegistry != null && !toolRegistry.allTools().isEmpty()) {
            request = request.withTools(org.atmosphere.ai.tool.ToolSelection.select(
                    toolRegistry, message, maxToolsPerRequest));
        }

        // Guardrails: inspect request (pre)
        for (var guardrail : guardrails) {
            try {
                var result = guardrail instanceof PolicyAsGuardrail policy
                        ? policy.inspectRequest(request, admission)
                        : guardrail.inspectRequest(request);
                switch (result) {
                    case AiGuardrail.GuardrailResult.Block block -> {
                        logger.warn("Request blocked by guardrail {}: {}",
                                guardrail.getClass().getSimpleName(), block.reason());
                        session.error(new RequestDeniedException("Request blocked: " + block.reason()));
                        return;
                    }
                    case AiGuardrail.GuardrailResult.Modify modify -> {
                        var redirect = ScopePolicy.redirectText(modify.modifiedRequest());
                        if (redirect.isPresent()) {
                            sendScopeRedirect(session, redirect.get());
                            return;
                        }
                        request = modify.modifiedRequest();
                    }
                    case AiGuardrail.GuardrailResult.Pass ignored -> { }
                }
            } catch (Exception e) {
                logger.error("AiGuardrail.inspectRequest failed: {}",
                        guardrail.getClass().getName(), e);
                session.error(e);
                return;
            }
        }

        // Governance policies: pre-admission (runs after guardrails so a guardrail
        // redaction is visible to the policy evaluation). Exceptions fail-closed
        // — a policy that throws denies the turn, matching the guardrail contract.
        // Each evaluation emits an AuditEntry to GovernanceDecisionLog (ring-
        // buffered for /api/admin/governance/decisions) and an OpenTelemetry span.
        var scopeAdmitted = SCOPE_ADMITTED.get() == this;
        for (var policy : effectivePolicies) {
            if (scopeAdmitted && policy instanceof org.atmosphere.ai.governance.scope.ScopePolicy
                    && policy != requestScopePolicy) {
                // admitScope already admitted the turn's inbound message.
                continue;
            }
            var ctx = PolicyContext.preAdmission(request, admission);
            var tracer = GovernanceTracer.start(policy, ctx);
            var startNs = System.nanoTime();
            try {
                var decision = policy.evaluate(ctx);
                var evalMs = (System.nanoTime() - startNs) / 1_000_000.0;
                switch (decision) {
                    case PolicyDecision.Deny deny -> {
                        logger.warn("Request denied by policy {} (source={}, version={}): {}",
                                policy.name(), policy.source(), policy.version(), deny.reason());
                        GovernanceDecisionLog.installed().record(
                                GovernanceDecisionLog.entry(policy, ctx, "deny", deny.reason(), evalMs));
                        tracer.end("deny", deny.reason());
                        session.error(new RequestDeniedException("Request denied by policy "
                                + policy.name() + ": " + deny.reason()));
                        return;
                    }
                    case PolicyDecision.Transform transform -> {
                        GovernanceDecisionLog.installed().record(
                                GovernanceDecisionLog.entry(policy, ctx, "transform",
                                        "request rewritten", evalMs));
                        tracer.end("transform", "request rewritten");
                        var redirect = ScopePolicy.redirectText(transform.modifiedRequest());
                        if (redirect.isPresent()) {
                            // A scope breach decides the turn: the client gets
                            // the redirect text verbatim and the model is not
                            // called, so no later policy sees the message.
                            sendScopeRedirect(session, redirect.get());
                            return;
                        }
                        request = transform.modifiedRequest();
                    }
                    case PolicyDecision.Prefer prefer -> {
                        // Soft governance: admit unchanged (flow identical to Admit) but
                        // record the preferred alternative so it can be fed back to the
                        // agent on a later turn (GovernanceFeedbackInterceptor).
                        GovernanceDecisionLog.installed().record(
                                GovernanceDecisionLog.preferEntry(policy, ctx,
                                        prefer.preferred(), prefer.reason(), evalMs));
                        tracer.end("prefer", prefer.reason());
                    }
                    case PolicyDecision.Admit ignored -> {
                        GovernanceDecisionLog.installed().record(
                                GovernanceDecisionLog.entry(policy, ctx, "admit", "", evalMs));
                        tracer.end("admit", "");
                    }
                }
            } catch (Exception e) {
                var evalMs = (System.nanoTime() - startNs) / 1_000_000.0;
                logger.error("GovernancePolicy.evaluate failed (policy={}): fail-closed",
                        policy.name(), e);
                GovernanceDecisionLog.installed().record(
                        GovernanceDecisionLog.entry(policy, ctx, "error",
                                "evaluate threw: " + e.getMessage(), evalMs));
                tracer.end("error", e.getMessage(), e);
                session.error(new SecurityException("Policy " + policy.name()
                        + " evaluation failed: " + e.getMessage(), e));
                return;
            }
        }

        // Intent routing runs on the admitted request only: a denied request is
        // never classified, and a handler route never reaches the runtime. The
        // same step runs on the @AiEndpoint path (Mode Parity, Invariant #7).
        if (intentRouting != null) {
            // No disconnect latch here: an interrupted dispatching thread (a
            // cancelled batch item) is the pipeline's cancel signal, and
            // IntentDispatch reads it directly. No turn deadline either: the
            // pipeline runs no watchdog, so a confirmation waits confirmTimeout.
            var outcome = IntentDispatch.route(new IntentDispatch.Step(intentRouting,
                    request.message(), message, request, session, memory, clientId,
                    intentConfirmationAvailable ? approvalRegistry : null, () -> false, null,
                    environment, caller.approvalOwner()));
            if (outcome == IntentDispatch.Outcome.HANDLED) {
                return;
            }
        }

        // Snapshot of the system prompt as the developer (ScopePolicy +
        // guardrails + governance policies) shaped it, captured AFTER all
        // request-mutating evaluations have run but BEFORE any pipeline-driven
        // augmentation. The composer's structured-output / confidence layers
        // return their appended text so InputAssemblyTelemetry can attribute
        // the input bill to the stage that introduced it instead of lumping
        // everything into "system" (or worse, missing guardrail / policy
        // mutations entirely — which a snapshot taken before the loops would).
        var baseSystemPrompt = request.systemPrompt();
        var effectiveResponseType = responseType != null ? responseType : request.responseType();

        // The shared decorator chain — ONE composer for both dispatch entry
        // modes (Mode Parity, Invariant #7); see DispatchDecorators for the
        // canonical order and rationale. Post-response checks merge guardrails
        // + governance policies (the latter wrapped so their post-response
        // path flows through the same capturing session). The lineage / cost
        // / dev-inspector layers now apply on this path exactly as on the
        // @AiEndpoint path — before the composer existed, coordinator and
        // channel traffic never accrued cost or lineage audit rows.
        var composed = DispatchDecorators.compose(session, new DispatchDecorators.Spec(
                memory, clientId, message,
                request.userId(),
                request.agentId() != null ? request.agentId() : lineageAgentId,
                clientId,
                metrics, model, runtime != null ? runtime.name() : "unknown",
                request.model() != null ? request.model() : model,
                AiBudget.from(baseMetadata),
                mergeForPostResponse(guardrails, effectivePolicies),
                effectiveResponseType,
                AiConfidenceElicitation.from(baseMetadata),
                request,
                ConfidenceRouting.from(baseMetadata)));
        StreamingSession target = composed.target();
        // The cancelled terminal is written under the metrics layer: writing
        // it ends that layer as cancelled, so the call is metered as the
        // cancelled @Prompt turn is (Invariant #7).
        cancelSession.meteredBy(composed.metricsLayer());
        var budgetSession = composed.budgetSession();
        var structuredSchemaText = composed.structuredSchemaText();
        var confidenceCueText = composed.confidenceCueText();
        if (structuredSchemaText != null) {
            // appendStableText keeps a trailing grounded-facts block the
            // absolute suffix: schema text is stable per endpoint, so it must
            // land inside the provider's cacheable prompt prefix, not after
            // the volatile facts (cache-prefix contract).
            request = request.withSystemPrompt(
                    org.atmosphere.ai.facts.FactResolver.FactBundle.appendStableText(
                            request.systemPrompt(), structuredSchemaText));
        }
        if (confidenceCueText != null) {
            // Same cache-prefix splice as the schema branch above: the cue is
            // stable, so keep it ahead of any trailing grounded-facts block.
            request = request.withSystemPrompt(
                    org.atmosphere.ai.facts.FactResolver.FactBundle.appendStableText(
                            request.systemPrompt(), confidenceCueText));
        }

        // Build execution context from the (potentially guardrail-modified) request
        // so that guardrail modifications to systemPrompt/model AND to the tool
        // list are honored. Pulling tools from the request (not re-reading the
        // registry) means a guardrail that narrows the tool set via
        // {@code AiRequest#withTools} actually takes effect — without this,
        // guardrails could only block the whole request, not drop specific
        // sensitive tools.
        // Phase 0 HITL gap fix: derive a strategy from the pipeline's registry
        // and pass it into the 15-arg constructor so runtime bridges honor
        // @RequiresApproval on this execution path (Mode Parity Invariant #7).
        var tools = request.tools() != null
                ? request.tools()
                : List.<org.atmosphere.ai.tool.ToolDefinition>of();
        var strategy = ApprovalStrategy.virtualThread(approvalRegistry, caller.approvalOwner());
        var context = new AgentExecutionContext(
                request.message(), request.systemPrompt(), request.model(),
                null, clientId, null, clientId,
                List.copyOf(tools), null, memory,
                contextProviders, request.metadata(), history,
                effectiveResponseType, strategy);

        if (Boolean.TRUE.equals(request.metadata().get(AiEventForwardingListener.METADATA_KEY))) {
            context = context.withListeners(List.of(new AiEventForwardingListener(target)));
        }

        // Session tape mode parity (Invariant #7): record the input prompt as an
        // `input` step BEFORE the cache gate, so both cache-miss and cache-hit
        // turns produce the same self-contained (prompt → completion) tape. The
        // tape is the session the cancel wrapper wraps (both installed at method
        // entry); no-op when not installed.
        if (cancelSession.wrapped() instanceof org.atmosphere.ai.tape.TapeRecordingSession tape) {
            tape.recordInput(request.systemPrompt(), history, request.message());
        }

        // Durable model-turn memo (Mode Parity with AiStreamingSession): the
        // turn takes its ordinal in the run here, before the response cache
        // answers it or not, so the same turns count on a first drive and on a
        // resume. Null off the durable path (the session carries no scope).
        var modelTurn = org.atmosphere.ai.resume.ModelTurnMemo.begin(session,
                request.model() != null ? request.model() : model, request.message());
        // The memory layer writes the turn's exchange once per run, so a
        // resume that drives the turn again does not write it a second time.
        composed.bindTurn(modelTurn);

        // Pipeline-level response cache: when the request opts in via
        // CacheHint and a ResponseCache is installed, check for a prior
        // identical response first. On hit, replay through the session
        // without touching the runtime. On miss, wrap the target session
        // so send() calls are captured for storage on complete().
        //
        // Caching is skipped in any of these cases because CachingStreamingSession
        // only captures text via send() and usage() — tool calls, tool results,
        // structured-output field events, sendMetadata calls, and intermediate
        // lifecycle events are NOT replayable. Serving a cached text-only
        // response for any of these flows would silently drop the non-text
        // frames and could produce wrong answers:
        //   1. context.tools() non-empty — a tool round-trip was intended
        //   2. pipeline has a non-empty toolRegistry — latent tool capability
        //      even on requests where this call's context.tools() happens to
        //      be empty (future request might add tools and share the key)
        //   3. responseType non-null — structured output emits StructuredField
        //      events via StructuredOutputCapturingSession, not plain text
        //   4. contextProviders non-empty — RAG augments the prompt with
        //      retrieved docs at runtime, so identical user messages may map
        //      to different retrieved contexts and thus different answers
        //   5. guardrails non-empty — guardrails may mutate the request at
        //      runtime; a cached response would bypass subsequent filtering
        var cache = responseCache;
        var cacheHint = org.atmosphere.ai.llm.CacheHint.from(context);
        var hasTools = context.tools() != null && !context.tools().isEmpty();
        var registryHasTools = toolRegistry != null && !toolRegistry.allTools().isEmpty();
        var hasStructured = effectiveResponseType != null && effectiveResponseType != Void.class;
        var hasRag = contextProviders != null && !contextProviders.isEmpty();
        var hasGuardrails = !guardrails.isEmpty() || !effectivePolicies.isEmpty();
        var cacheSafe = !hasTools && !registryHasTools && !hasStructured && !hasRag && !hasGuardrails;
        StreamingSession effectiveTarget = target;
        if (cache != null && cacheHint.enabled() && cacheSafe) {
            // A SemanticResponseCache matches near-duplicate prompts by embedding
            // similarity, so it keys on the RAW message rather than the exact
            // CacheKey hash. Exact caches (the default) key on the hash.
            var key = cache instanceof org.atmosphere.ai.cache.SemanticResponseCache
                    ? message
                    : org.atmosphere.ai.cache.CacheKey.compute(context);
            var hit = cache.get(key);
            if (hit.isPresent()) {
                logger.debug("Pipeline response-cache HIT: key={}", key);
                var cached = hit.get();
                var cacheTurn = newTurnEvent(clientId, request.model(), true);
                cacheTurn.begin();
                // Fire lifecycle listeners so observers registered on the
                // context see a clean start/completion pair even on the hit
                // path — matches the cache-miss path where
                // AbstractAgentRuntime.execute fires these internally. Without
                // this, onStart/onCompletion fire on ~50% of traffic and
                // audit/metrics observers go blind on cache hits.
                AbstractAgentRuntime.fireStart(context);
                try {
                    // Gap #7a — framework-level wire signal for a cache hit.
                    // Emitted BEFORE send() so clients see the cache
                    // attribution alongside the replayed text; matches the
                    // naming convention of ai.tokens.input / ai.tokens.output
                    // so observers (specs, metrics, audit) read a single
                    // canonical key instead of sample-level shims.
                    target.sendMetadata(CACHE_HIT_METADATA_KEY, Boolean.TRUE);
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
            logger.debug("Pipeline response-cache MISS: key={}", key);
            // Also emit the false wire signal on miss so specs can
            // disambiguate "cache was consulted but missed" from "cache was
            // skipped entirely" (gate short-circuited by tools/RAG/structured).
            target.sendMetadata(CACHE_HIT_METADATA_KEY, Boolean.FALSE);
            effectiveTarget = new org.atmosphere.ai.cache.CachingStreamingSession(
                    target, key, responseCacheTtl, cache::put);
        } else if (cache != null && cacheHint.enabled() && logger.isDebugEnabled()) {
            logger.debug("Pipeline response-cache SKIP: hasTools={} registryHasTools={} "
                            + "hasStructured={} hasRag={} hasGuardrails={}",
                    hasTools, registryHasTools, hasStructured, hasRag, hasGuardrails);
        }

        // Thread the effective governance policy chain through the tool-execution
        // injectables so ToolExecutionHelper runs per-tool-call admission on this
        // resource-free dispatch path (channel bridges, A2A, AG-UI, coordinator-
        // local). The pipeline has no AtmosphereResource to read policies off, so
        // without this the MS-schema tool_name deny rules that fire on the
        // @AiEndpoint path would be silently skipped here (Mode Parity #7,
        // Security #6). Mutually exclusive with the resource branch in
        // ToolExecutionHelper — no double admission.
        if (!effectivePolicies.isEmpty()) {
            effectiveTarget = new GovernancePolicyInjectingSession(
                    effectiveTarget,
                    new org.atmosphere.ai.governance.GovernancePolicyChain(effectivePolicies));
        }

        // Thread the endpoint's registration-time injectables (AgentFleet,
        // AgentState, AgentPlanStore, AgentFileSystemProvider, ...) through
        // the tool-execution scope on this resource-free path, exactly as
        // AiEndpointHandler publishes them on the web path — the same
        // registered tools must resolve their framework parameters on every
        // invocation mode (Mode Parity #7). Dispatch-time entries win on
        // key conflict. The stable clientId (channel client / AG-UI thread)
        // rides along as the ConversationScope: collector sessions mint a
        // fresh sessionId per message, so without it plans and workspace
        // files would silently reset every turn (Invariants #7/#3).
        if (!toolInjectables.isEmpty()) {
            var scoped = new java.util.LinkedHashMap<Class<?>, Object>(toolInjectables);
            if (clientId != null && !clientId.isBlank()) {
                scoped.putIfAbsent(org.atmosphere.ai.tool.ToolScopes.ConversationScope.class,
                        new org.atmosphere.ai.tool.ToolScopes.ConversationScope(clientId));
            }
            // Who the turn is for: the principal a question the built-in
            // ask_human tool asks belongs to, the one tryResolveApproval
            // authorizes its answer against.
            if (caller != null) {
                scoped.putIfAbsent(PipelineCaller.class, caller);
            }
            effectiveTarget = new ToolInjectablesSession(effectiveTarget, scoped);
        }

        // Per-stage input breakdown — only emitted on the path that actually
        // dispatches to the runtime (the cache-hit branch returned above).
        // Cache misses through CachingStreamingSession DO reach the runtime,
        // so the breakdown is correctly attributed there.
        InputAssemblyTelemetry.emit(metrics, request.model(),
                baseSystemPrompt, structuredSchemaText, confidenceCueText,
                tools, history, request.message());

        // A model turn the run committed before a crash is written on the
        // turn's decorated session from the journal, as the response-cache hit
        // is: the guardrails and output decorators see the recorded raw text,
        // and the runtime is not called.
        var recordedTurn = modelTurn != null
                ? modelTurn.replay() : java.util.Optional.<org.atmosphere.ai.resume.ModelTurnFrames.Turn>empty();
        if (recordedTurn.isPresent()) {
            replayModelTurn(modelTurn, recordedTurn.get(), context, target, clientId, request.model());
            return;
        }
        // The session the cache commit below inspects is the one before the
        // durable recorder wraps it.
        var cacheCommitTarget = effectiveTarget;
        if (modelTurn != null) {
            effectiveTarget = modelTurn.record(effectiveTarget);
        }
        var turnClean = false;

        var turnEvent = newTurnEvent(clientId, request.model(), false);
        turnEvent.begin();
        try {
            // executeWithHandle parity with AiStreamingSession: runtimes that
            // override get a real cancel handle, default-impl runtimes return a
            // pre-completed handle so whenDone().join() is a no-op. This
            // matches Mode Parity (Invariant #7) — the pipeline path now
            // exposes the same cancel seam @AiEndpoint uses, even though the
            // pipeline has no AtmosphereResource and therefore no transport
            // disconnect to drive cancel. Direct callers can now hold the
            // handle externally if they want it.
            // Self-healing structured-output reprompt loop. When the request
            // declares a response type AND opts in via AiStructuredRetry, a
            // schema/parse failure re-invokes the runtime with the validation
            // error as feedback (bounded, fail-closed) instead of silently
            // emitting nothing. Disabled by default → identical single-shot
            // behavior. Lives at the runtime seam because the structured
            // capturing session can't re-invoke the runtime itself.
            var structuredRetry = hasStructured ? AiStructuredRetry.from(baseMetadata) : null;
            // Provider-native structured output: when the request declares a
            // response type and the resolved runtime advertises
            // NATIVE_STRUCTURED_OUTPUT, thread the generated JSON Schema into the
            // provider's native schema field so non-conforming output cannot be
            // emitted by the model — rather than relying solely on the
            // prompt-injection + parse path above. Governed by the tri-state
            // NativeStructuredOutputMode (AUTO default, with graceful fall-back).
            var nativeMode = AiEnvironment.of(runtime).resolveNativeStructuredOutputMode();
            var nativeEligible = hasStructured
                    && nativeMode != NativeStructuredOutputMode.DISABLED
                    && runtime.capabilities().contains(AiCapability.NATIVE_STRUCTURED_OUTPUT);
            ExecutionHandle handle;
            if (structuredRetry != null && structuredRetry.enabled()) {
                // Opt-in reprompt loop. Apply native enforcement on each attempt
                // when eligible by stamping the apply flag; the loop's schema-parse
                // retries remain the safety net (a hard provider rejection
                // propagates here rather than falling back — the AUTO graceful
                // fall-back lives on the default, non-reprompt path below).
                var retryContext = nativeEligible
                        ? NativeStructuredOutput.withApply(context,
                                NativeStructuredOutput.schemaFor(effectiveResponseType))
                        : context;
                handle = StructuredOutputRetry.executeWithHandle(runtime, retryContext, effectiveTarget,
                        StructuredOutputParser.resolve(), effectiveResponseType,
                        structuredRetry.maxRetries());
            } else if (nativeEligible) {
                handle = NativeStructuredDispatch.executeWithHandle(
                        runtime, context, effectiveTarget, nativeMode);
            } else {
                handle = runtime.executeWithHandle(context, effectiveTarget);
            }
            // Bind the budget's cancel hook to the runtime handle so a
            // wall-clock or token trip cancels the in-flight runtime call
            // instead of leaving the provider hung after the error frame.
            if (budgetSession != null) {
                budgetSession.setOnTrip(handle::cancel);
            }
            try {
                awaitRun(handle, cancelSession);
                // A runtime that ends a cancelled call without any terminal
                // frame still leaves the run ended, as cancelled.
                cancelSession.endCancelled();
            } catch (java.util.concurrent.CompletionException ce) {
                cancelSession.endCancelled();
                // Runtime completed exceptionally — the captured target's
                // hasErrored() check below skips the commit. The original
                // error was already routed to session.error() by the runtime.
                if (logger.isTraceEnabled()) {
                    var cause = ce.getCause();
                    logger.trace("Pipeline execution completed exceptionally: {}",
                            cause != null ? cause.getMessage() : ce.getMessage());
                }
            }
            // Commit the captured response only after the runtime has
            // terminated AND the session was not marked errored during the
            // stream. A cancel-shaped session.complete() (from a runtime
            // bridge's caller-initiated cancel path) is NOT a valid commit
            // signal because the captured text is guaranteed partial. The
            // cache captor no longer auto-persists on complete() — the
            // pipeline decides here, post-execute, when to persist.
            if (cacheCommitTarget instanceof org.atmosphere.ai.cache.CachingStreamingSession captor
                    && !effectiveTarget.hasErrored()) {
                captor.commit();
            }
            turnEvent.status = effectiveTarget.hasErrored() ? "error" : "success";
            // The durable record of the turn, like the cache entry, is kept only
            // for a turn that ended cleanly: not errored, not cancelled (a
            // cancelled turn's session reports itself errored).
            turnClean = !effectiveTarget.hasErrored();
        } catch (Exception e) {
            turnEvent.status = "error";
            turnEvent.errorType = e.getClass().getSimpleName();
            // A runtime that threw has usually ended the session already
            // (AbstractAgentRuntime does), through the metrics layer, which
            // counted that end: the failure is counted here only when the
            // session is still open, as the caller then ends it under that layer.
            if (!effectiveTarget.isClosed()) {
                metrics.recordError(model != null ? model : "unknown", "stream_error");
            }
            throw e;
        } finally {
            turnEvent.commit();
            if (modelTurn != null) {
                modelTurn.settle(turnClean);
            }
        }
    }

    /**
     * Write a model turn the run committed on the turn's decorated session,
     * with the lifecycle a live turn reports, and no runtime call. A decorator
     * failing the replay fails the turn as a runtime failure would.
     */
    private void replayModelTurn(org.atmosphere.ai.resume.ModelTurnMemo memo,
                                 org.atmosphere.ai.resume.ModelTurnFrames.Turn turn,
                                 AgentExecutionContext context, StreamingSession target,
                                 String clientId, String requestModel) {
        var turnEvent = newTurnEvent(clientId, requestModel, false);
        turnEvent.begin();
        AbstractAgentRuntime.fireStart(context);
        try {
            org.atmosphere.ai.resume.ModelTurnFrames.replay(turn, target);
            AbstractAgentRuntime.fireCompletion(context);
            turnEvent.status = target.hasErrored() ? "error" : "success";
        } catch (RuntimeException e) {
            turnEvent.status = "error";
            turnEvent.errorType = e.getClass().getSimpleName();
            metrics.recordError(model != null ? model : "unknown", "stream_error");
            AbstractAgentRuntime.fireError(context, e);
            throw e;
        } finally {
            turnEvent.commit();
            memo.settle(true);
        }
    }

    /**
     * Wait for the runtime to finish. The pipeline's cancel signal is an
     * interrupt of the dispatching thread (a cancelled batch item, an AG-UI run
     * whose request went away): one that arrives while the call is in flight —
     * or arrived before its handle was published — cancels the call, which then
     * ends with the cancelled terminal of {@link RunCancelledException.Reason#CALLER}.
     * The interrupt status is restored on return.
     *
     * @throws java.util.concurrent.CompletionException when the runtime failed
     */
    private static void awaitRun(ExecutionHandle handle, PipelineCancelSession session) {
        var done = handle.whenDone();
        var interrupted = Thread.interrupted();
        if (interrupted && !done.isDone()) {
            session.cancel(RunCancelledException.Reason.CALLER);
            handle.cancel();
        }
        try {
            while (true) {
                try {
                    done.get();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                    if (!done.isDone()) {
                        session.cancel(RunCancelledException.Reason.CALLER);
                        handle.cancel();
                    }
                } catch (java.util.concurrent.ExecutionException e) {
                    throw new java.util.concurrent.CompletionException(e.getCause());
                } catch (java.util.concurrent.CancellationException e) {
                    // The handle's future itself was cancelled: the run is over.
                    return;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private org.atmosphere.ai.jfr.AgentTurnEvent newTurnEvent(String clientId,
                                                              String requestModel,
                                                              boolean cacheHit) {
        var event = new org.atmosphere.ai.jfr.AgentTurnEvent();
        event.runtime = runtime != null ? runtime.name() : "unknown";
        event.model = requestModel != null ? requestModel : (model != null ? model : "unknown");
        event.clientId = clientId;
        event.cacheHit = cacheHit;
        return event;
    }

    /**
     * Pull caller-supplied history out of the request metadata (see
     * {@link #REQUEST_HISTORY_METADATA_KEY}). Non-{@code ChatMessage}
     * entries are ignored rather than propagated to the provider.
     */
    private static List<org.atmosphere.ai.llm.ChatMessage> consumeSuppliedHistory(
            Map<String, Object> metadata) {
        var supplied = metadata.remove(REQUEST_HISTORY_METADATA_KEY);
        if (!(supplied instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        var history = new java.util.ArrayList<org.atmosphere.ai.llm.ChatMessage>(list.size());
        for (var entry : list) {
            if (entry instanceof org.atmosphere.ai.llm.ChatMessage message) {
                history.add(message);
            }
        }
        return List.copyOf(history);
    }

    /**
     * End the turn with a scope breach's redirect text, sent verbatim, the
     * counterpart of {@code AiStreamingSession}'s: it ends like a denied turn,
     * before the model, but completes, and nothing reaches the memory.
     */
    private static void sendScopeRedirect(StreamingSession session, String redirect) {
        logger.debug("Scope breach: sending the redirect verbatim");
        session.send(redirect);
        session.complete();
    }

    private static List<AiGuardrail> mergeForPostResponse(List<AiGuardrail> guardrails,
                                                         List<GovernancePolicy> policies) {
        if (policies.isEmpty()) {
            return guardrails;
        }
        var merged = new ArrayList<AiGuardrail>(guardrails.size() + policies.size());
        merged.addAll(guardrails);
        for (var policy : policies) {
            merged.add(new PolicyAsGuardrail(policy));
        }
        return List.copyOf(merged);
    }
}
