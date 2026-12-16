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

import org.atmosphere.ai.AiCapability;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiConversationMemory;
import org.atmosphere.ai.AiGuardrail;
import org.atmosphere.ai.AiInterceptor;
import org.atmosphere.ai.AiMetrics;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.CompactionConfig;
import org.atmosphere.ai.ContextProvider;
import org.atmosphere.ai.ConversationPersistence;
import org.atmosphere.ai.DefaultModelRouter;
import org.atmosphere.ai.InMemoryConversationMemory;
import org.atmosphere.ai.ModelRouter;
import org.atmosphere.ai.ModelTier;
import org.atmosphere.ai.PersistentConversationMemory;
import org.atmosphere.ai.PromptLoader;
import org.atmosphere.ai.RagRetrieval;
import org.atmosphere.ai.RoutingAiSupport;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.governance.GovernancePolicies;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.PolicyAsGuardrail;
import org.atmosphere.ai.governance.memory.MemorySafetyConfig;
import org.atmosphere.ai.llm.PromptCacheDefaults;
import org.atmosphere.ai.memory.LongTermMemories;
import org.atmosphere.ai.preset.Harness;
import org.atmosphere.ai.preset.HarnessPreset;
import org.atmosphere.ai.governance.rag.RagSafetyConfig;
import org.atmosphere.ai.governance.scope.ScopePolicyBuilder;
import org.atmosphere.ai.tool.DefaultToolRegistry;
import org.atmosphere.ai.tool.ToolRegistry;
import org.atmosphere.annotation.AnnotationUtil;
import org.atmosphere.annotation.Processor;
import org.atmosphere.config.AtmosphereAnnotation;
import org.atmosphere.config.managed.AnnotatedLifecycle;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.cpr.BroadcastFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Annotation processor for {@link AiEndpoint}. Scans the annotated class for a
 * {@link Prompt} method, validates the signature, and registers an
 * {@link AiEndpointHandler} at the configured path. Field injection and lifecycle
 * discovery are handled by {@link AnnotatedLifecycle}.
 */
@AtmosphereAnnotation(AiEndpoint.class)
public class AiEndpointProcessor implements Processor<Object> {

    private static final Logger logger = LoggerFactory.getLogger(AiEndpointProcessor.class);

    /**
     * Framework property-bag key holding the number of {@link ContextProvider}s
     * the {@code @AiEndpoint}s of this application actually wired (an
     * {@link Integer}, absent when none did). Published at endpoint
     * registration so a startup report can say whether retrieval applies
     * anywhere instead of guessing from the beans it can see.
     */
    public static final String WIRED_CONTEXT_PROVIDERS_PROPERTY =
            "org.atmosphere.ai.rag.wired-context-providers";

    // Handler decorators discovered once from the classpath. The set is stable
    // at runtime (a ServiceLoader over a fixed classpath), so resolve lazily and
    // cache — every @AiEndpoint registration reuses the same immutable list.
    private static volatile java.util.List<AiHandlerDecorator> handlerDecorators;

    private static java.util.List<AiHandlerDecorator> handlerDecorators() {
        var cached = handlerDecorators;
        if (cached != null) {
            return cached;
        }
        var found = new java.util.ArrayList<AiHandlerDecorator>();
        try {
            for (var d : ServiceLoader.load(AiHandlerDecorator.class)) {
                found.add(d);
            }
        } catch (java.util.ServiceConfigurationError e) {
            logger.debug("AiHandlerDecorator discovery error: {}", e.getMessage());
        }
        cached = java.util.List.copyOf(found);
        handlerDecorators = cached;
        return cached;
    }

    /**
     * Apply every discovered {@link AiHandlerDecorator} to a freshly built AI
     * endpoint handler before it is registered. Returns the handler unchanged
     * when no decorators are on the classpath.
     */
    private static org.atmosphere.cpr.AtmosphereHandler applyDecorators(
            org.atmosphere.cpr.AtmosphereHandler handler, Object target,
            AtmosphereFramework framework, String path) {
        var decorated = handler;
        for (var decorator : handlerDecorators()) {
            try {
                var next = decorator.decorate(decorated,
                        new AiHandlerDecorator.Context(target, target.getClass(), framework, path));
                if (next != null) {
                    decorated = next;
                }
            } catch (RuntimeException e) {
                logger.warn("AiHandlerDecorator {} failed for endpoint {} — registering undecorated: {}",
                        decorator.getClass().getName(), path, e.toString());
            }
        }
        return decorated;
    }

    @Override
    public void handle(AtmosphereFramework framework, Class<Object> annotatedClass) {
        // A handler holds the shared session sweeper and grace timer from its
        // construction; one built here but never registered is destroyed below,
        // since nothing else would ever let go of its holds.
        AiEndpointHandler unregistered = null;
        try {
            var annotation = annotatedClass.getAnnotation(AiEndpoint.class);
            if (annotation == null) {
                return;
            }

            // Resolve + install the long-term-memory injection-safety policy (OWASP
            // Agentic A03) once per framework, before any LongTermMemoryInterceptor
            // is constructed below, so operator overrides (atmosphere.ai.memory.safety.*
            // bridged into init-params by Spring / Quarkus) take effect and the
            // runtime-state is published for the console (Invariant #5). Framework-
            // agnostic — the same call serves the @AiEndpoint path on every runtime.
            installMemorySafetyOnce(framework);

            // Resolve + install the durable governance-feedback path (opt-in, off by
            // default) once per framework, framework-agnostic so Quarkus / bare-JVM get the
            // same wiring the Spring auto-config provides. One-shot marker inside the
            // installer makes whichever runtime wires first win (no double sink).
            org.atmosphere.ai.governance.memory.GovernanceMemoryInstaller.install(framework);

            // Harness preset: one-shot install per framework (same marker
            // pattern as installMemorySafetyOnce). Parses the tri-state
            // enabled / exclude-paths init-params and publishes the
            // per-primitive runtime-state map for the console (Invariant #5).
            var preset = HarnessPreset.install(framework);

            var promptMethod = findPromptMethod(annotatedClass);
            if (promptMethod == null) {
                logger.error("@AiEndpoint class {} has no @Prompt method", annotatedClass.getName());
                return;
            }

            validatePromptSignature(promptMethod);

            var instance = framework.newClassInstance(Object.class, annotatedClass);

            // Inject @Inject-annotated fields (Broadcaster, AtmosphereConfig, etc.)
            AnnotatedLifecycle.injectFields(framework, instance);

            var systemPrompt = resolveSystemPrompt(annotation);
            var fallbackStrategy = parseFallbackStrategy(annotation.fallbackStrategy());
            // The AI configuration of this application, not of the JVM: its
            // knobs, settings and runtime instances.
            var aiEnvironment = org.atmosphere.ai.AiEnvironment.of(
                    framework != null ? framework.getAtmosphereConfig() : null);
            var settings = aiEnvironment.settingsOrEnvironment();
            // Let the tool-output injection screen read its mode from init-params
            // like every other governance knob; sysprop and env still win.
            org.atmosphere.ai.tool.ToolOutputSafetyScreen.install(
                    framework != null ? framework.getAtmosphereConfig() : null);
            var runtime = resolveRuntimeWithRouting(aiEnvironment, fallbackStrategy, settings,
                    annotation.requires());
            // Resolved here rather than at its point of use further down because
            // conversation memory is built before that point and needs it: a
            // token-window compaction budget must be sized to the model this
            // endpoint actually talks to, not to the application-wide default.
            var resolvedEndpointModel = ModelTier.resolve(
                    annotation.model(),
                    settings != null ? settings.baseUrl() : null,
                    settings != null ? settings.model() : null);
            var endpointModel = (resolvedEndpointModel == null || resolvedEndpointModel.isEmpty())
                    ? null : resolvedEndpointModel;
            var interceptors = instantiateInterceptors(annotation.interceptors(), framework);
            // Resolve the endpoint's harness features once: the annotation's
            // harness() (bare by default), upgraded to ALL by the app-wide
            // true flag, beaten by exclude-paths and the kill switch.
            var features = preset.featuresFor(
                    annotation.path(), annotation.harness(), false);
            // Harness MEMORY: shared attach point appends a framework-built
            // long-term-memory interceptor AFTER the user's interceptors (FIFO/
            // LIFO ordering preserved); a user-declared LongTermMemoryInterceptor
            // is authoritative and suppresses it. The same helper runs on the
            // @Agent / @Coordinator paths (Mode Parity).
            interceptors = LongTermMemories.withPresetLongTermMemory(
                    interceptors, preset, features.contains(Harness.MEMORY),
                    annotation.path(), framework);
            // Publish memory injection-safety as runtime truth only when this
            // endpoint actually wires long-term memory — symmetric to ragSafety,
            // which publishes only once a ContextProvider is wrapped. Advertising
            // the screen on an endpoint with no memory store would be exactly the
            // configured-intent overstatement Invariant #5 forbids. The tier is
            // that of the screen the interceptor holds, which a user-declared
            // one resolved for its own extraction runtime's application.
            MemorySafetyConfig.installedDefault().publishActive(framework, interceptors);
            AiConversationMemory memory = null;
            if (annotation.conversationMemory()) {
                memory = resolveMemory(annotation.maxHistoryMessages(), framework, endpointModel);
                if (features.contains(Harness.MEMORY)) {
                    // The annotation attached memory on a path the harness
                    // also resolved MEMORY for — publish the attach-time
                    // truth; the install-time seed stays INACTIVE(no-endpoint)
                    // until an endpoint genuinely attaches (Invariant #5).
                    preset.updateRuntimeState(HarnessPreset.PRIMITIVE_CONVERSATION_MEMORY, "ACTIVE");
                }
            } else if (features.contains(Harness.MEMORY)) {
                // Harness MEMORY gate: annotation true always wins above;
                // false is flipped on here (maxHistoryMessages still honors
                // the annotation). One INFO per flipped endpoint, and the
                // console runtime-state is upgraded to ACTIVE so it reflects
                // what the endpoint actually got — not the global switch, which
                // may be off when the annotation's harness() opted this
                // endpoint in (Runtime Truth — Invariant #5).
                memory = resolveMemory(annotation.maxHistoryMessages(), framework, endpointModel);
                preset.updateRuntimeState(HarnessPreset.PRIMITIVE_CONVERSATION_MEMORY, "ACTIVE");
                logger.info("Harness enabled conversation memory for {} "
                        + "(max {} messages)", annotation.path(), annotation.maxHistoryMessages());
            }

            // Register tools from @AiEndpoint(tools = {...})
            var toolRegistry = registerTools(annotation, framework);

            // Instantiate guardrails and context providers
            var guardrails = instantiateGuardrails(annotation.guardrails(), framework);
            // Declarative governance policies are merged into the guardrail
            // list through PolicyAsGuardrail so the handler's existing wiring
            // keeps working while the GovernancePolicy SPI picks up Spring /
            // Quarkus / ServiceLoader sources through POLICIES_PROPERTY.
            var policies = instantiatePolicies(framework);
            // @AgentScope on the endpoint class becomes an auto-installed
            // ScopePolicy. Sample-hygiene CI lint (separate commit) rejects
            // samples that neither declare @AgentScope nor opt out via
            // unrestricted = true.
            var scopeAnnotation = annotatedClass.getAnnotation(AgentScope.class);
            if (scopeAnnotation != null) {
                var scopePolicy = ScopePolicyBuilder.build(aiEnvironment,
                        scopeAnnotation, annotatedClass, annotation.path()).orElse(null);
                if (scopePolicy != null) {
                    var extended = new ArrayList<GovernancePolicy>(policies.size() + 1);
                    extended.add(scopePolicy);      // scope runs first — cheapest rejection
                    extended.addAll(policies);
                    policies = List.copyOf(extended);
                }
            }
            // Snapshot the raw guardrail list before the policy merge below —
            // the OpenAI serving pipeline takes guardrails and policies as
            // separate constructor arguments, and passing the merged list
            // would evaluate every policy twice on that path.
            var endpointGuardrails = guardrails;
            if (!policies.isEmpty()) {
                var merged = new ArrayList<AiGuardrail>(guardrails.size() + policies.size());
                merged.addAll(guardrails);
                for (var policy : policies) {
                    merged.add(new PolicyAsGuardrail(policy));
                }
                guardrails = List.copyOf(merged);
            }
            var contextProviders = instantiateContextProviders(
                    annotation.contextProviders(), annotation.autoDiscoverContextProviders(),
                    framework, annotation.path());

            var metrics = resolveMetrics();
            var broadcastFilters = instantiateBroadcastFilters(annotation.filters(), framework);

            // Validate required capabilities
            validateCapabilities(annotation.requires(), runtime, annotation.path());

            // Per-endpoint model override. The declared value may optionally be a
            // provider-neutral tier alias ("fast"/"frontier"/"reasoning");
            // ModelTier.resolve maps it to a concrete model for the active
            // provider (detected from the runtime-resolved base URL). Any other
            // value — including raw model ids and the empty string — passes
            // through unchanged, so existing endpoints are unaffected.

            // Shared lifecycle scanning — same infrastructure as @ManagedService
            var lifecycle = AnnotatedLifecycle.scan(annotatedClass);

            var responseType = annotation.responseAs() == Void.class
                    ? null : annotation.responseAs();
            var injectables = new java.util.LinkedHashMap<Class<?>, Object>();
            if (responseType != null) {
                injectables.put(Class.class, responseType);
            }
            // An @AiTool method may declare the application's AgentDirectory
            // to call its agents in-process.
            agentDirectory(framework).ifPresent(directory ->
                    injectables.put(org.atmosphere.ai.invoke.AgentDirectory.class, directory));
            // A @Prompt method may declare a HumanDesk to ask a human a typed
            // question; it receives the desk of its turn, asking through this
            // application's pending questions.
            if (framework.getAtmosphereConfig() != null) {
                injectables.put(org.atmosphere.ai.human.HumanDesk.class,
                        org.atmosphere.ai.human.HumanDesk.of(framework.getAtmosphereConfig()));
            }
            // Harness PLANNING / FILESYSTEM: attach the plan store + file
            // provider and register the built-in tool floors (or defer to a
            // native runtime surface) before the handler snapshots the
            // injectables. The @AiEndpoint path has no
            // buildFoundationPrimitives, so the workspace subtree is derived
            // from the endpoint path name.
            registerPresetPlanning(toolRegistry, preset,
                    features.contains(Harness.PLANNING), runtime, injectables, annotation.path());
            registerPresetFilesystem(toolRegistry, preset,
                    features.contains(Harness.FILESYSTEM), runtime, injectables, annotation.path());
            var handler = new AiEndpointHandler(instance, promptMethod,
                    annotation.timeout(), systemPrompt, annotation.path(),
                    runtime, interceptors, memory, lifecycle,
                    toolRegistry, guardrails, contextProviders, metrics,
                    broadcastFilters, endpointModel, injectables);
            unregistered = handler;

            // RAG over-fetch + rerank: resolved once per endpoint from the
            // org.atmosphere.ai.rag.* init-params (mirrors CompactionConfig).
            // Gated on a declared ContextProvider — no RAG surface, no
            // reranker (Runtime Truth, Invariant #5). The LlmReranker scores
            // through this endpoint's resolved runtime, not a re-resolve.
            if (!contextProviders.isEmpty()) {
                var ragRetrieval = RagRetrieval.resolve(
                        framework.getAtmosphereConfig(), () -> runtime);
                if (ragRetrieval.rerankerActive()) {
                    handler.setRagRetrieval(ragRetrieval);
                    logger.info("AI endpoint {} — LLM reranker active: over-fetch x{} "
                                    + "then rerank down to top-{}", annotation.path(),
                            ragRetrieval.overfetch(), RagRetrieval.DEFAULT_TOP_K);
                }
            }

            // Endpoint-scoped prompt cache policy: the annotation wins, then
            // the org.atmosphere.ai.prompt-cache.default init-param, then the
            // harness CACHE feature's CONSERVATIVE default. This only seeds
            // the CacheHint — wire emission stays gated by the tri-state
            // prompt-cache-key mode and its default-deny host allow-list.
            var cachePolicy = PromptCacheDefaults.effective(
                    annotation.promptCache(), framework.getAtmosphereConfig(),
                    features.contains(Harness.CACHE));
            // Endpoint-level response cache from atmosphere.ai.cache.* — the same
            // seam CoordinatorProcessor installs onto its pipeline. Off unless
            // configured, and a no-op when no EmbeddingRuntime backs a semantic
            // cache, so an unconfigured endpoint behaves exactly as before.
            // Without this the flag was pipeline-only and silently inert here
            // (Correctness Invariant #7).
            org.atmosphere.ai.cache.ResponseCacheConfig.install(
                    handler, framework.getAtmosphereConfig());
            if (cachePolicy != org.atmosphere.ai.llm.CacheHint.CachePolicy.NONE) {
                handler.setCachePolicy(cachePolicy);
                // Upgrade the console runtime-state to the policy this endpoint
                // actually seeds (Runtime Truth) — the global seed may read
                // "none" when the annotation's harness() opted this endpoint in.
                preset.updateRuntimeState(HarnessPreset.PRIMITIVE_PROMPT_CACHE_DEFAULT,
                        cachePolicy.name().toLowerCase(java.util.Locale.ROOT));
            }
            // Endpoint-scoped retry policy. maxRetries = -1 sentinel means
            // "inherit client default" — do not thread anything.
            var retry = annotation.retry();
            if (retry.maxRetries() >= 0) {
                handler.setRetryPolicy(new org.atmosphere.ai.RetryPolicy(
                        retry.maxRetries(),
                        java.time.Duration.ofMillis(retry.initialDelayMs()),
                        java.time.Duration.ofMillis(retry.maxDelayMs()),
                        retry.backoffMultiplier(),
                        org.atmosphere.ai.RetryPolicy.DEFAULT.retryableErrors()));
            }
            // Endpoint-scoped self-healing structured-output reprompt budget.
            if (annotation.structuredOutputRetries() > 0) {
                handler.setStructuredOutputRetries(annotation.structuredOutputRetries());
            }
            // Endpoint-scoped dynamic tool-catalog cap.
            if (annotation.maxToolsPerRequest() > 0) {
                handler.setMaxToolsPerRequest(annotation.maxToolsPerRequest());
            }
            // Endpoint-scoped reply fan-out: when broadcastReply is true, the
            // single reply streams to every subscriber on the per-path
            // broadcaster (the room) rather than only the originating client.
            if (annotation.broadcastReply()) {
                handler.setBroadcastReply(true);
            }
            // Endpoint-scoped intent routing: resolved once here; a provider that
            // cannot be built fails the registration rather than serving the
            // endpoint without the routing it declared.
            var intentRouting = instantiateIntentRouting(annotation.intentRouting(), framework);
            if (intentRouting != null) {
                handler.setIntentRouting(intentRouting);
                logger.info("AI endpoint {} — intent routing over {} routes", annotation.path(),
                        intentRouting.routes().size());
            }

            // Per-endpoint stream cache: set the framework's cache class name
            // before the broadcaster is created so the new broadcaster picks up
            // the requested cache (matches @ManagedService precedent). Skipped
            // when the annotation keeps the default DefaultBroadcasterCache.
            applyStreamCache(annotation.streamCache(), annotation.path(), framework);

            List<AtmosphereInterceptor> frameworkInterceptors = new LinkedList<>();
            AnnotationUtil.defaultManagedServiceInterceptors(framework, frameworkInterceptors);
            // Per-endpoint heartbeat override: if @AiEndpoint.heartbeatSeconds is
            // non-zero, reconfigure the HeartbeatInterceptor instance attached to
            // *this* endpoint without touching the framework default. Closes the
            // long-tool-approval gap where CloudFront / Cloudflare / NGINX close
            // idle streams after ~60 s while a parked virtual thread is waiting
            // out a @RequiresApproval that takes minutes to resolve.
            applyHeartbeatOverride(annotation.heartbeatSeconds(), annotation.path(),
                    framework, frameworkInterceptors);
            // Scoped to this endpoint's mapping: a prompt posted right after a
            // long-polling protocol handshake waits for the first poll.
            frameworkInterceptors.add(handler.protocolHandshakeRecorder());
            // Apply handler decorators (e.g. slash-command routing from
            // atmosphere-agent) AFTER all endpoint-scoped config is set on the
            // AiEndpointHandler, so a decorator wraps a fully-configured handler.
            // No-op when no decorators are on the classpath.
            var registeredHandler = applyDecorators(handler, instance, framework, annotation.path());
            framework.addAtmosphereHandler(annotation.path(), registeredHandler, frameworkInterceptors);
            unregistered = null;

            // Opt-in OpenAI-compatible serving (atmosphere.ai.openai.enabled):
            // expose this endpoint as a chat-completions "model" through a
            // dedicated AiPipeline built from the exact same pieces as the
            // handler above, so governance, guardrails, memory, tools, and
            // metrics behave identically on both surfaces (Mode Parity #7).
            registerOpenAiServing(framework, annotation.path(), runtime, systemPrompt,
                    endpointModel != null ? endpointModel
                            : (settings != null ? settings.model() : null),
                    memory, toolRegistry, endpointGuardrails, policies, contextProviders,
                    metrics, responseType, injectables, cachePolicy, intentRouting);

            // Opt-in durable batch serving (atmosphere.ai.batch.enabled):
            // the same pieces behind the async submit/poll job surface, so
            // every batch item rides the identical admission chain as an
            // interactive turn on this endpoint (Mode Parity #7).
            registerBatchServing(framework, annotation.path(), runtime, systemPrompt,
                    endpointModel != null ? endpointModel
                            : (settings != null ? settings.model() : null),
                    memory, toolRegistry, endpointGuardrails, policies, contextProviders,
                    metrics, responseType, injectables, cachePolicy, intentRouting);

            // In-process calls: Java code in the same JVM reaches this endpoint by
            // its path through the application's AgentDirectory.
            registerInProcess(framework, annotation.path(), instance, promptMethod, runtime, systemPrompt,
                    endpointModel != null ? endpointModel
                            : (settings != null ? settings.model() : null),
                    memory, toolRegistry, endpointGuardrails, policies, contextProviders,
                    metrics, responseType, injectables, cachePolicy, intentRouting, interceptors);

            logger.info("AI endpoint registered at {} (class: {}, runtime: {}, interceptors: {}, "
                            + "memory: {}, tools: {}, guardrails: {}, contextProviders: {}, "
                            + "filters: {}, fallback: {}, timeout: {}ms, "
                            + "@Ready: {}, @Disconnect: {}, @PathParam: {})",
                    annotation.path(), annotatedClass.getSimpleName(),
                    runtime.name(), interceptors.size(),
                    memory != null ? "on(max=" + memory.maxMessages() + ")" : "off",
                    toolRegistry.allTools().size(),
                    guardrails.size(), contextProviders.size(),
                    broadcastFilters.size(), fallbackStrategy,
                    annotation.timeout(),
                    lifecycle.readyMethod() != null ? lifecycle.readyMethod().getName() : "none",
                    lifecycle.disconnectMethod() != null ? lifecycle.disconnectMethod().getName() : "none",
                    lifecycle.hasPathParams() ? "yes" : "no");

        } catch (org.atmosphere.ai.AgentRuntimeSelectionException e) {
            // atmosphere.ai.runtime names no available runtime: fail the
            // framework's init, as Spring and Quarkus fail their startup,
            // instead of starting without this endpoint.
            throw e;
        } catch (Exception e) {
            logger.error("Failed to register AI endpoint from {}", annotatedClass.getName(), e);
        } finally {
            if (unregistered != null) {
                unregistered.destroy();
            }
        }
    }

    /**
     * Register this endpoint with the opt-in OpenAI-compatible serving surface
     * ({@code atmosphere.ai.openai.enabled}, off by default). The serving name
     * is the endpoint path's last segment (e.g. {@code /atmosphere/ai-chat}
     * serves as model {@code ai-chat}); operators alias or restrict names via
     * the {@code atmosphere.ai.openai.models.*} mapping. No-op when serving is
     * disabled — the pipeline is not even built.
     */
    private void registerOpenAiServing(AtmosphereFramework framework, String path,
            AgentRuntime runtime, String systemPrompt, String model,
            AiConversationMemory memory, ToolRegistry toolRegistry,
            List<AiGuardrail> guardrails, List<GovernancePolicy> policies,
            List<ContextProvider> contextProviders, AiMetrics metrics,
            Class<?> responseType, java.util.Map<Class<?>, Object> injectables,
            org.atmosphere.ai.llm.CacheHint.CachePolicy cachePolicy,
            org.atmosphere.ai.intent.IntentRouting intentRouting) {
        if (!org.atmosphere.ai.openai.OpenAiServingRegistrar.enabled(framework)) {
            return;
        }
        var name = openAiServingName(path);
        var pipeline = surfacePipeline(runtime, systemPrompt, model, memory, toolRegistry,
                guardrails, policies, contextProviders, metrics, responseType, injectables,
                cachePolicy, intentRouting);
        if (org.atmosphere.ai.openai.OpenAiServingRegistrar.registerAgent(
                framework, name, pipeline, memory)) {
            logger.info("@AiEndpoint {} exposed as OpenAI-compatible model '{}'", path, name);
        }
    }

    /**
     * Register this endpoint with the opt-in batch job surface
     * ({@code atmosphere.ai.batch.enabled}, off by default). The serving name
     * is the endpoint path's last segment, matching the OpenAI-compatible
     * surface. No-op when batch serving is disabled — the pipeline is not
     * even built. Batch items are independent requests: they dispatch under
     * unique per-item conversation keys that the executor clears afterwards.
     */
    private void registerBatchServing(AtmosphereFramework framework, String path,
            AgentRuntime runtime, String systemPrompt, String model,
            AiConversationMemory memory, ToolRegistry toolRegistry,
            List<AiGuardrail> guardrails, List<GovernancePolicy> policies,
            List<ContextProvider> contextProviders, AiMetrics metrics,
            Class<?> responseType, java.util.Map<Class<?>, Object> injectables,
            org.atmosphere.ai.llm.CacheHint.CachePolicy cachePolicy,
            org.atmosphere.ai.intent.IntentRouting intentRouting) {
        if (!org.atmosphere.ai.batch.BatchServingRegistrar.enabled(framework)) {
            return;
        }
        var name = openAiServingName(path);
        var pipeline = surfacePipeline(runtime, systemPrompt, model, memory, toolRegistry,
                guardrails, policies, contextProviders, metrics, responseType, injectables,
                cachePolicy, intentRouting);
        if (org.atmosphere.ai.batch.BatchServingRegistrar.registerAgent(
                framework, name, pipeline, memory)) {
            logger.info("@AiEndpoint {} exposed as batch agent '{}'", path, name);
        }
    }

    /**
     * Register this endpoint in its application's
     * {@link org.atmosphere.ai.invoke.AgentDirectory} under its path, over a
     * pipeline built from the same pieces as the OpenAI-compatible and batch
     * surfaces. An in-process caller answers approvals through its cursor, so
     * a CONFIRM-tier intent choice may park. The endpoint's
     * {@link AiInterceptor}s need an {@code AtmosphereResource} and do not run
     * there; the agent reports them as skipped layers.
     */
    private void registerInProcess(AtmosphereFramework framework, String path, Object instance,
            java.lang.reflect.Method promptMethod, AgentRuntime runtime, String systemPrompt, String model,
            AiConversationMemory memory, ToolRegistry toolRegistry,
            List<AiGuardrail> guardrails, List<GovernancePolicy> policies,
            List<ContextProvider> contextProviders, AiMetrics metrics,
            Class<?> responseType, java.util.Map<Class<?>, Object> injectables,
            org.atmosphere.ai.llm.CacheHint.CachePolicy cachePolicy,
            org.atmosphere.ai.intent.IntentRouting intentRouting,
            List<AiInterceptor> interceptors) {
        var directory = agentDirectory(framework);
        if (directory.isEmpty()) {
            return;
        }
        var pipeline = servingPipeline(runtime, systemPrompt, model, memory, toolRegistry,
                guardrails, policies, contextProviders, metrics, responseType, injectables,
                cachePolicy, intentRouting);
        pipeline.setIntentConfirmationAvailable(true);
        var skipped = interceptors.stream().map(i -> i.getClass().getName()).toList();
        var registered = directory.get().register(
                org.atmosphere.ai.invoke.InProcessAgent.forPrompt(path, pipeline,
                        PromptMethodInvoker.forMethod(instance, promptMethod), injectables, responseType, skipped));
        if (registered && !skipped.isEmpty()) {
            logger.warn("@AiEndpoint {}: in-process calls do not run its AiInterceptors {}", path, skipped);
        }
    }

    /**
     * The application's {@link org.atmosphere.ai.invoke.AgentDirectory}; empty
     * for a framework with no configuration properties yet, whose endpoints are
     * then not callable in-process rather than not registered at all.
     */
    private static java.util.Optional<org.atmosphere.ai.invoke.AgentDirectory> agentDirectory(
            AtmosphereFramework framework) {
        var config = framework.getAtmosphereConfig();
        if (config == null || config.properties() == null) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(org.atmosphere.ai.invoke.AgentDirectory.of(config));
    }

    /**
     * The pipeline behind an endpoint's OpenAI-compatible and batch surfaces,
     * built from the same pieces as the websocket handler — including its
     * intent routing — so a request is admitted, routed and dispatched the same
     * way on every surface of the endpoint (Mode Parity #7). Package-private
     * for {@code AiEndpointIntentRoutingTest}.
     */
    static org.atmosphere.ai.AiPipeline servingPipeline(AgentRuntime runtime, String systemPrompt,
            String model, AiConversationMemory memory, ToolRegistry toolRegistry,
            List<AiGuardrail> guardrails, List<GovernancePolicy> policies,
            List<ContextProvider> contextProviders, AiMetrics metrics,
            Class<?> responseType, java.util.Map<Class<?>, Object> injectables,
            org.atmosphere.ai.llm.CacheHint.CachePolicy cachePolicy,
            org.atmosphere.ai.intent.IntentRouting intentRouting) {
        var pipeline = new org.atmosphere.ai.AiPipeline(runtime, systemPrompt, model, memory,
                toolRegistry, guardrails, policies, contextProviders, metrics, responseType);
        if (cachePolicy != null
                && cachePolicy != org.atmosphere.ai.llm.CacheHint.CachePolicy.NONE) {
            pipeline.setDefaultCachePolicy(cachePolicy);
        }
        if (injectables != null && !injectables.isEmpty()) {
            pipeline.setToolInjectables(injectables);
        }
        pipeline.setDefaultIntentRouting(intentRouting);
        // Neither the OpenAI-compatible nor the batch surface carries an answer
        // to an approval back to the pipeline, so a CONFIRM-tier intent choice
        // escalates at once instead of parking the request for confirmTimeout.
        pipeline.setIntentConfirmationAvailable(false);
        return pipeline;
    }

    /**
     * The pipeline behind an endpoint's OpenAI-compatible and batch surfaces:
     * {@link #servingPipeline} without the application's {@code HumanDesk}
     * among its tool injectables. No answer to a question reaches these
     * surfaces, so with no desk the {@code ask_human} tool answers at once
     * that nobody can be asked, rather than waiting out its timeout for an
     * answer that cannot come. The in-process surface builds its pipeline with
     * {@link #servingPipeline} and keeps the desk: its caller answers through
     * the turn's cursor. Package-private for {@code AskHumanEndpointTest}.
     */
    static org.atmosphere.ai.AiPipeline surfacePipeline(AgentRuntime runtime, String systemPrompt,
            String model, AiConversationMemory memory, ToolRegistry toolRegistry,
            List<AiGuardrail> guardrails, List<GovernancePolicy> policies,
            List<ContextProvider> contextProviders, AiMetrics metrics,
            Class<?> responseType, java.util.Map<Class<?>, Object> injectables,
            org.atmosphere.ai.llm.CacheHint.CachePolicy cachePolicy,
            org.atmosphere.ai.intent.IntentRouting intentRouting) {
        return servingPipeline(runtime, systemPrompt, model, memory, toolRegistry, guardrails, policies,
                contextProviders, metrics, responseType, org.atmosphere.ai.human.AskHumanTool.withoutDesk(injectables),
                cachePolicy, intentRouting);
    }

    /** Derive the serving name from an endpoint path: its last non-blank segment. */
    static String openAiServingName(String path) {
        if (path == null || path.isBlank()) {
            return "default";
        }
        var trimmed = path.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        var slash = trimmed.lastIndexOf('/');
        var segment = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
        return segment.isBlank() ? trimmed : segment;
    }

    /**
     * Harness PLANNING: attach the plan surface for one endpoint —
     * {@link org.atmosphere.ai.plan.AgentPlanStore} into the injectables and
     * the built-in {@code write_todos} floor into the registry unless the
     * resolved runtime's native plan machinery wins under
     * {@link org.atmosphere.ai.plan.PlanningMode}. The runtime check is
     * registration-time truth: the same resolved {@link AgentRuntime}
     * instance the handler dispatches through declares (or does not declare)
     * {@link AiCapability#PLANNING}. Mirrors
     * {@code CoordinatorProcessor.registerPresetDelegation}'s seam shape.
     *
     * <p>Package-private so {@code AiEndpointProcessorHarnessPresetTest} can
     * pin the gating without driving a full annotation scan.</p>
     */
    void registerPresetPlanning(ToolRegistry toolRegistry, HarnessPreset preset,
                                boolean planningOn, AgentRuntime runtime,
                                java.util.Map<Class<?>, Object> injectables, String path) {
        org.atmosphere.ai.plan.PlanningPreset.register(toolRegistry, preset, planningOn,
                runtime, injectables,
                org.atmosphere.ai.preset.HarnessWorkspace.ownerRoot("endpoints", path),
                org.atmosphere.ai.preset.HarnessWorkspace.sanitize(path));
    }

    /**
     * Harness FILESYSTEM: attach the conversation-scoped file surface for one
     * endpoint — {@link org.atmosphere.ai.fs.AgentFileSystemProvider} into
     * the injectables (scoped per conversation at dispatch by
     * {@code AiEndpointHandler}) and the built-in eight-tool floor into the
     * registry unless the resolved runtime's native file surface wins under
     * {@link org.atmosphere.ai.fs.FilesystemMode}. Same runtime-truth check
     * as {@link #registerPresetPlanning}.
     *
     * <p>Package-private so {@code AiEndpointProcessorHarnessPresetTest} can
     * pin the gating without driving a full annotation scan.</p>
     */
    void registerPresetFilesystem(ToolRegistry toolRegistry, HarnessPreset preset,
                                  boolean filesystemOn, AgentRuntime runtime,
                                  java.util.Map<Class<?>, Object> injectables, String path) {
        org.atmosphere.ai.fs.FilesystemPreset.register(toolRegistry, preset, filesystemOn,
                runtime, injectables,
                org.atmosphere.ai.preset.HarnessWorkspace.ownerRoot("endpoints", path),
                org.atmosphere.ai.preset.HarnessWorkspace.sanitize(path));
    }

    private Method findPromptMethod(Class<?> clazz) {
        Method found = null;
        for (var method : clazz.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Prompt.class)) {
                if (found != null) {
                    throw new IllegalArgumentException(
                            "@AiEndpoint class " + clazz.getName()
                                    + " has multiple @Prompt methods: "
                                    + found.getName() + " and " + method.getName()
                                    + ". Exactly one @Prompt method is required.");
                }
                found = method;
            }
        }
        return found;
    }

    /**
     * Resolves the system prompt: resource file takes precedence over inline string.
     * Either value may be a {@code prompt:name[@version]} reference, which resolves
     * through the versioned {@link org.atmosphere.ai.prompt.PromptRegistry}
     * (rollout unit = the endpoint path); plain literals pass through unchanged.
     */
    private String resolveSystemPrompt(AiEndpoint annotation) {
        var resource = annotation.systemPromptResource();
        if (resource != null && !resource.isEmpty()) {
            if (org.atmosphere.ai.prompt.PromptResolver.isManaged(resource)) {
                return org.atmosphere.ai.prompt.PromptResolver
                        .resolveSystemPrompt(resource, annotation.path());
            }
            return PromptLoader.resolve(resource);
        }
        var inline = annotation.systemPrompt();
        if (org.atmosphere.ai.prompt.PromptResolver.isManaged(inline)) {
            return org.atmosphere.ai.prompt.PromptResolver
                    .resolveSystemPrompt(inline, annotation.path());
        }
        return inline;
    }

    /**
     * {@code (String, StreamingSession)}, then optionally an
     * {@code AtmosphereResource} and a {@code HumanDesk} (the desk of the turn),
     * in either order, each at most once.
     */
    private void validatePromptSignature(Method method) {
        var params = method.getParameterTypes();
        if (params.length < 2 || params.length > 4) {
            throw new IllegalArgumentException(
                    "@Prompt method must have 2 to 4 parameters: (String, StreamingSession[, AtmosphereResource]"
                            + "[, HumanDesk]). Found " + params.length);
        }
        if (params[0] != String.class) {
            throw new IllegalArgumentException(
                    "@Prompt method first parameter must be String. Found " + params[0].getName());
        }
        if (!org.atmosphere.ai.StreamingSession.class.isAssignableFrom(params[1])) {
            throw new IllegalArgumentException(
                    "@Prompt method second parameter must be StreamingSession. Found " + params[1].getName());
        }
        var resource = false;
        var desk = false;
        for (var i = 2; i < params.length; i++) {
            if (!resource && org.atmosphere.cpr.AtmosphereResource.class.isAssignableFrom(params[i])) {
                resource = true;
            } else if (!desk && params[i] == org.atmosphere.ai.human.HumanDesk.class) {
                desk = true;
            } else {
                throw new IllegalArgumentException("@Prompt method parameter " + (i + 1)
                        + " must be AtmosphereResource or HumanDesk, each at most once. Found " + params[i].getName());
            }
        }
    }

    private AgentRuntime resolveRuntimeWithRouting(org.atmosphere.ai.AiEnvironment aiEnvironment,
                                                  ModelRouter.FallbackStrategy strategy,
                                                  AiConfig.LlmSettings settings,
                                                  AiCapability[] requiredCapabilities) {
        var allBackends = aiEnvironment.runtimes().resolveAll();
        for (var backend : allBackends) {
            // configure() may throw if a runtime tries to eagerly construct its
            // native client and the underlying CDI / connection pool / TLS layer
            // is not yet ready (Quarkus L4j synthetic ChatModel beans pull in
            // TlsConfigurationRegistry which is not initialised during servlet
            // init). Swallow the exception with a clear log line so endpoint
            // registration completes; the runtime will be re-resolved at request
            // time when the bean graph is fully wired and report isAvailable=false
            // through the normal capability check if it is still misconfigured.
            try {
                backend.configure(settings);
            } catch (RuntimeException e) {
                logger.warn("Backend {} failed eager configure() — endpoint registration "
                                + "will continue and the runtime will be re-resolved at request time. "
                                + "Reason: {}", backend.name(), e.toString());
            }
        }

        if (strategy != ModelRouter.FallbackStrategy.NONE && allBackends.size() > 1) {
            var router = new DefaultModelRouter(strategy);
            var required = Set.of(requiredCapabilities);
            logger.info("Routing enabled: strategy={}, backends={}", strategy,
                    allBackends.stream().map(AgentRuntime::name).toList());
            var routing = new RoutingAiSupport(router, allBackends, required);
            if (aiEnvironment != org.atmosphere.ai.AiEnvironment.processDefault()) {
                // The process default's runtimes keep reading the static API.
                routing.attach(aiEnvironment);
            }
            return routing;
        }

        if (strategy != ModelRouter.FallbackStrategy.NONE && allBackends.size() <= 1) {
            logger.warn(routingUnavailableWarning(strategy, allBackends.size(),
                    aiEnvironment.knob(AiConfig.RUNTIME_PROPERTY)));
        }
        return allBackends.getFirst();
    }

    /**
     * Why a {@code fallbackStrategy} has nothing to route across. A runtime
     * named by {@link AiConfig#RUNTIME_PROPERTY} is the only one resolved,
     * however many runtime JARs the application has, so that is the cause to
     * name then, not a missing JAR.
     */
    static String routingUnavailableWarning(ModelRouter.FallbackStrategy strategy, int backends,
                                            java.util.Optional<String> requestedRuntime) {
        var prefix = "fallbackStrategy=" + strategy + " configured but only " + backends
                + " AgentRuntime backend(s) available. ";
        return requestedRuntime
                .map(name -> prefix + AiConfig.RUNTIME_PROPERTY + "=" + name
                        + " selects that runtime alone; unset " + AiConfig.RUNTIME_PROPERTY
                        + " / " + AiConfig.RUNTIME_ENV
                        + " to route across the AgentRuntime JARs on the classpath.")
                .orElse(prefix + "Add more AgentRuntime JARs to enable routing.");
    }

    private List<AiInterceptor> instantiateInterceptors(Class<? extends AiInterceptor>[] classes,
                                                         AtmosphereFramework framework) {
        var interceptors = new ArrayList<AiInterceptor>();
        for (var clazz : classes) {
            try {
                interceptors.add(framework.newClassInstance(AiInterceptor.class, clazz));
            } catch (Exception e) {
                logger.error("Failed to instantiate AiInterceptor: {}", clazz.getName(), e);
            }
        }
        return List.copyOf(interceptors);
    }

    private ToolRegistry registerTools(AiEndpoint annotation, AtmosphereFramework framework) {
        var registry = new DefaultToolRegistry();
        var excludeSet = Set.of(annotation.excludeTools());
        for (var toolClass : annotation.tools()) {
            if (excludeSet.contains(toolClass)) {
                logger.info("Tool provider {} excluded via excludeTools", toolClass.getName());
                continue;
            }
            try {
                var toolInstance = framework.newClassInstance(Object.class, toolClass);
                registry.register(toolInstance);
            } catch (Exception e) {
                logger.error("Failed to register tool provider: {}", toolClass.getName(), e);
            }
        }
        // Offer the code-as-action tool only when code execution is enabled and a
        // container engine is confirmed present (Correctness Invariant #5). The
        // per-session sandbox is installed at dispatch time by AiEndpointHandler.
        var codeExec = org.atmosphere.ai.code.CodeExecSupport.shared();
        if (codeExec.isEnabled()) {
            registry.register(codeExec.tool());
            logger.info("Code-as-action enabled: registered '{}' tool",
                    org.atmosphere.ai.code.CodeExecTool.TOOL_NAME);
        }
        // Offer the in-process 'eval' tool only when enabled and the Rhino engine
        // is confirmed on the classpath (Correctness Invariant #5). Unlike
        // code_exec it is stateless, so there is no per-session sandbox to install.
        var eval = org.atmosphere.ai.code.EvalSupport.shared();
        if (eval.isEnabled()) {
            registry.register(eval.tool());
            logger.info("In-process eval enabled: registered '{}' tool",
                    org.atmosphere.ai.code.EvalTool.TOOL_NAME);
        }
        // Offer the 'web_search' tool only when a WebSearchEngine is configured
        // (endpoint set) and confirmed at runtime (Correctness Invariant #5).
        // Unconfigured, the tool is not advertised and search fails closed.
        var webSearch = org.atmosphere.ai.websearch.WebSearchSupport.shared();
        if (webSearch.isEnabled()) {
            registry.register(webSearch.tool());
            logger.info("Web search enabled ({}): registered '{}' tool",
                    webSearch.engineName(),
                    org.atmosphere.ai.websearch.WebSearchTool.TOOL_NAME);
        }
        // Offer 'ask_human' when the endpoint declares humanInput and the
        // application has a desk to ask through (Correctness Invariant #5).
        if (annotation.humanInput()) {
            if (framework.getAtmosphereConfig() != null) {
                if (org.atmosphere.ai.human.AskHumanTool.register(registry, "@AiEndpoint " + annotation.path())) {
                    logger.info("Human input enabled: registered '{}' tool",
                            org.atmosphere.ai.human.AskHumanTool.TOOL_NAME);
                }
            } else {
                logger.warn("@AiEndpoint {} declares humanInput, but its framework has no configuration to ask "
                        + "through; '{}' is not registered", annotation.path(),
                        org.atmosphere.ai.human.AskHumanTool.TOOL_NAME);
            }
        }
        return registry;
    }

    /**
     * Build the endpoint's intent routing from {@code @AiEndpoint.intentRouting()}.
     * The {@link org.atmosphere.ai.intent.IntentRoutingProvider} interface itself
     * is the "none" default. Package-private for the processor test.
     *
     * @throws IllegalStateException when the provider cannot be built or throws
     */
    static org.atmosphere.ai.intent.IntentRouting instantiateIntentRouting(
            Class<? extends org.atmosphere.ai.intent.IntentRoutingProvider> clazz,
            AtmosphereFramework framework) {
        if (clazz == null || clazz == org.atmosphere.ai.intent.IntentRoutingProvider.class) {
            return null;
        }
        try {
            var provider = framework.newClassInstance(
                    org.atmosphere.ai.intent.IntentRoutingProvider.class, clazz);
            return provider.intentRouting();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot build the intent routing from "
                    + clazz.getName(), e);
        }
    }

    private List<AiGuardrail> instantiateGuardrails(Class<? extends AiGuardrail>[] classes,
                                                    AtmosphereFramework framework) {
        // Merge three sources so a user-defined @AiEndpoint gets the same
        // guardrail wiring as the default endpoint:
        //   1. annotation-declared guardrails (highest precedence)
        //   2. ServiceLoader-discovered guardrails (SPI wiring for plain
        //      servlet / Quarkus / non-Spring deployments)
        //   3. framework-property bridged guardrails (Spring auto-config
        //      writes its bean list here — see AiGuardrail.GUARDRAILS_PROPERTY)
        // Duplicates by concrete class are de-duped; the annotation-declared
        // instance wins on conflict.
        var merged = new java.util.LinkedHashMap<Class<?>, AiGuardrail>();
        for (var clazz : classes) {
            try {
                var instance = framework.newClassInstance(AiGuardrail.class, clazz);
                merged.putIfAbsent(clazz, instance);
            } catch (Exception e) {
                logger.error("Failed to instantiate AiGuardrail: {}", clazz.getName(), e);
            }
        }
        try {
            for (var g : java.util.ServiceLoader.load(AiGuardrail.class)) {
                if (g != null) {
                    merged.putIfAbsent(g.getClass(), g);
                }
            }
        } catch (java.util.ServiceConfigurationError e) {
            logger.warn("AiGuardrail ServiceLoader lookup failed: {}", e.getMessage());
        }
        var cfg = framework.getAtmosphereConfig();
        if (cfg != null) {
            var bridged = cfg.properties().get(AiGuardrail.GUARDRAILS_PROPERTY);
            if (bridged instanceof List<?> list) {
                for (var g : list) {
                    if (g instanceof AiGuardrail ai) {
                        merged.putIfAbsent(ai.getClass(), ai);
                    }
                }
            }
        }
        return List.copyOf(merged.values());
    }

    /**
     * Merge declarative governance policies from ServiceLoader and the
     * framework-scoped {@link GovernancePolicy#POLICIES_PROPERTY} bag.
     * Delegates to {@link GovernancePolicies#installed(AtmosphereFramework)} so
     * the {@code @AiEndpoint} path and the {@code @Agent} / {@code @Coordinator}
     * pipelines resolve the same installed policy set (Mode Parity).
     */
    private List<GovernancePolicy> instantiatePolicies(AtmosphereFramework framework) {
        return GovernancePolicies.installed(framework);
    }

    /**
     * Resolve and install the framework-wide long-term-memory injection-safety
     * policy exactly once per framework. Guarded by a one-shot marker in the
     * property bag so the install + runtime-state publish (and its single log
     * line) happen on the first {@code @AiEndpoint} processed, not per-endpoint.
     * The memory screen is on out of the box regardless (the
     * {@link org.atmosphere.ai.governance.memory.MemorySafetyConfig#installedDefault()}
     * holder begins fail-closed-on); this call applies any operator override and
     * makes the active state visible to the console.
     */
    private void installMemorySafetyOnce(AtmosphereFramework framework) {
        var cfg = framework.getAtmosphereConfig();
        if (cfg == null) {
            return;
        }
        if (cfg.properties().putIfAbsent("org.atmosphere.ai.memory.safety.bridged", Boolean.TRUE) == null) {
            MemorySafetyConfig.installedFrom(framework);
        }
    }

    private List<ContextProvider> instantiateContextProviders(Class<? extends ContextProvider>[] classes,
                                                              boolean autoDiscover,
                                                              AtmosphereFramework framework,
                                                              String endpointPath) {
        var providers = new ArrayList<ContextProvider>();
        var declaredTypes = new HashSet<String>();
        for (var clazz : classes) {
            try {
                providers.add(framework.newClassInstance(ContextProvider.class, clazz));
                declaredTypes.add(clazz.getName());
            } catch (Exception e) {
                logger.error("Failed to instantiate ContextProvider: {}", clazz.getName(), e);
            }
        }

        // Auto-discover additional ContextProviders via ServiceLoader only when opted in
        if (autoDiscover) {
            try {
                for (var discovered : ServiceLoader.load(ContextProvider.class)) {
                    if (!declaredTypes.contains(discovered.getClass().getName()) && discovered.isAvailable()) {
                        providers.add(discovered);
                        logger.info("Auto-discovered ContextProvider: {}", discovered.getClass().getName());
                    }
                }
            } catch (Exception | java.util.ServiceConfigurationError e) {
                logger.debug("ContextProvider auto-discovery not available: {}", e.getMessage());
            }
        }

        // Screen every retrieved document for indirect prompt injection (OWASP
        // Agentic A04) before it reaches the LLM. Default-on, fail-closed,
        // rule-based; operators relax via atmosphere.ai.rag.safety.* — see
        // RagSafetyConfig. No-op when no provider is declared (no RAG surface).
        var applied = RagSafetyConfig.from(framework.getAtmosphereConfig())
                .apply(List.copyOf(providers), framework, endpointPath);
        recordWiredContextProviders(framework, applied.size());
        return applied;
    }

    /** Adds {@code count} to {@link #WIRED_CONTEXT_PROVIDERS_PROPERTY}; no-op for zero. */
    private static void recordWiredContextProviders(AtmosphereFramework framework, int count) {
        if (count == 0) {
            return;
        }
        var cfg = framework.getAtmosphereConfig();
        if (cfg == null || cfg.properties() == null) {
            return;
        }
        cfg.properties().merge(WIRED_CONTEXT_PROVIDERS_PROPERTY, count,
                (prior, added) -> (prior instanceof Integer n ? n : 0) + (Integer) added);
    }

    private List<BroadcastFilter> instantiateBroadcastFilters(
            Class<? extends BroadcastFilter>[] classes, AtmosphereFramework framework) {
        var filters = new ArrayList<BroadcastFilter>();
        for (var clazz : classes) {
            try {
                filters.add(framework.newClassInstance(BroadcastFilter.class, clazz));
            } catch (Exception e) {
                logger.error("Failed to instantiate BroadcastFilter: {}", clazz.getName(), e);
            }
        }
        return List.copyOf(filters);
    }

    /**
     * Apply the per-endpoint {@link org.atmosphere.cpr.BroadcasterCache} class
     * so streaming AI responses are buffered and replayed to a reconnecting
     * client whose UUID matches the original session. Sets the framework-wide
     * cache class name (mirroring {@code @ManagedService} precedent) before
     * the broadcaster is created so the new broadcaster picks up the
     * requested cache.
     *
     * <p>No-op when the annotation keeps the default
     * {@link org.atmosphere.cache.DefaultBroadcasterCache} so apps that
     * declare {@code @AiEndpoint} without a {@code streamCache} field never
     * mutate framework state.</p>
     */
    private void applyStreamCache(Class<? extends org.atmosphere.cpr.BroadcasterCache> cacheClass,
                                  String path, AtmosphereFramework framework) {
        if (cacheClass == null
                || cacheClass.equals(org.atmosphere.cache.DefaultBroadcasterCache.class)) {
            return;
        }
        framework.setBroadcasterCacheClassName(cacheClass.getName());
        logger.info("AI endpoint {} attached BroadcasterCache: {}",
                path, cacheClass.getName());
    }

    /**
     * Attach a per-endpoint {@link org.atmosphere.interceptor.HeartbeatInterceptor}
     * configured at the requested frequency. The default ManagedService chain
     * does not include the heartbeat interceptor, so we add it explicitly here
     * when the annotation requests one.
     *
     * @param heartbeatSeconds the {@code @AiEndpoint.heartbeatSeconds} value:
     *                         {@code 0} = no per-endpoint heartbeat (default),
     *                         positive = attach interceptor at that frequency,
     *                         negative = explicit no-op (cosmetic, future-proofing)
     * @param path             the endpoint path (logging only)
     * @param framework        the framework, used to instantiate the interceptor
     * @param interceptors     the interceptor list to append to
     */
    private void applyHeartbeatOverride(int heartbeatSeconds, String path,
                                        AtmosphereFramework framework,
                                        List<AtmosphereInterceptor> interceptors) {
        if (heartbeatSeconds == 0) {
            return; // no per-endpoint heartbeat
        }
        if (heartbeatSeconds < 0) {
            logger.info("AI endpoint {} heartbeatSeconds=-1 (no per-endpoint heartbeat)", path);
            return;
        }
        try {
            var instance = framework.newClassInstance(AtmosphereInterceptor.class,
                    org.atmosphere.interceptor.HeartbeatInterceptor.class);
            if (instance instanceof org.atmosphere.interceptor.HeartbeatInterceptor hb) {
                hb.heartbeatFrequencyInSeconds(heartbeatSeconds);
                interceptors.add(hb);
                logger.info("AI endpoint {} attached HeartbeatInterceptor at {} seconds",
                        path, heartbeatSeconds);
            } else {
                logger.warn("AI endpoint {} could not attach HeartbeatInterceptor: "
                                + "framework returned {} instead",
                        path, instance == null ? "null" : instance.getClass().getName());
            }
        } catch (Throwable t) {
            // Best-effort: if the interceptor can't be instantiated (e.g. CDI
            // issues), log loudly and continue — the endpoint still works,
            // it just won't have a per-endpoint heartbeat.
            logger.warn("AI endpoint {} failed to attach HeartbeatInterceptor at {} seconds",
                    path, heartbeatSeconds, t);
        }
    }

    private AiConversationMemory resolveMemory(int maxHistory, AtmosphereFramework framework,
                                               String endpointModel) {
        var cfg = framework != null ? framework.getAtmosphereConfig() : null;
        var persistence = ServiceLoader.load(ConversationPersistence.class).stream()
                .map(ServiceLoader.Provider::get)
                .filter(ConversationPersistence::isAvailable)
                .findFirst();
        if (persistence.isPresent()) {
            logger.info("Auto-detected ConversationPersistence: {}",
                    persistence.get().getClass().getName());
            return new PersistentConversationMemory(persistence.get(), maxHistory,
                    CompactionConfig.resolve(cfg, endpointModel));
        }
        return new InMemoryConversationMemory(maxHistory,
                CompactionConfig.resolve(cfg, endpointModel));
    }

    private AiMetrics resolveMetrics() {
        try {
            var metrics = ServiceLoader.load(AiMetrics.class).findFirst().orElse(AiMetrics.NOOP);
            if (metrics != AiMetrics.NOOP) {
                logger.info("Auto-detected AiMetrics: {}", metrics.getClass().getName());
            }
            return metrics;
        } catch (Exception | NoClassDefFoundError | java.util.ServiceConfigurationError e) {
            // MicrometerAiMetrics is listed in META-INF/services but micrometer-core
            // is not on the classpath, or the provider declaration is broken — fall back to NOOP
            logger.debug("AiMetrics provider not available: {}", e.getMessage());
            return AiMetrics.NOOP;
        }
    }

    private ModelRouter.FallbackStrategy parseFallbackStrategy(String value) {
        try {
            return ModelRouter.FallbackStrategy.valueOf(value);
        } catch (IllegalArgumentException e) {
            logger.warn("Unknown fallbackStrategy '{}', defaulting to NONE", value);
            return ModelRouter.FallbackStrategy.NONE;
        }
    }

    private void validateCapabilities(AiCapability[] required, AgentRuntime runtime, String path) {
        if (required.length == 0) {
            return;
        }
        var supported = runtime.capabilities();
        var missing = Arrays.stream(required)
                .filter(cap -> !supported.contains(cap))
                .collect(Collectors.toSet());
        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                    "@AiEndpoint at " + path + " requires capabilities " + missing
                            + " but backend '" + runtime.name() + "' only provides " + supported
                            + ". Use a different backend or remove the requires declaration.");
        }
        logger.info("Capability check passed for {}: required={}, backend={}",
                path, Arrays.toString(required), runtime.name());
    }
}
