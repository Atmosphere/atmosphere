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
package org.atmosphere.spring.boot;

import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEnvironment;
import org.atmosphere.ai.AiGuardrail;
import org.atmosphere.ai.RagRetrieval;
import org.atmosphere.ai.code.CodeSandboxConfig;
import org.atmosphere.ai.facts.FactResolver;
import org.atmosphere.ai.filter.PiiRedactionFilter;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.memory.MemorySafetyConfig;
import org.atmosphere.ai.governance.rag.RagSafetyConfig;
import org.atmosphere.ai.guardrails.OutputLengthZScoreGuardrail;
import org.atmosphere.ai.guardrails.PiiRedactionGuardrail;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;

/**
 * Auto-configuration for the Atmosphere AI module.
 * Activates when {@code atmosphere-ai} is on the classpath and
 * {@code atmosphere.ai.enabled=true} (default).
 *
 * <p>Configures the LLM settings from Spring properties (with environment variable
 * fallback) and registers a default AI chat endpoint when no user-defined
 * {@code @AiEndpoint} is present.</p>
 */
@AutoConfiguration(after = AtmosphereAutoConfiguration.class)
@ConditionalOnClass(AiConfig.class)
@ConditionalOnBean(AtmosphereFramework.class)
@ConditionalOnProperty(name = "atmosphere.ai.enabled", matchIfMissing = true)
@EnableConfigurationProperties(AtmosphereProperties.class)
public class AtmosphereAiAutoConfiguration {

    private static final Logger logger = LoggerFactory.getLogger(AtmosphereAiAutoConfiguration.class);

    // Framework init-param keys read by the core harness preset installer in
    // modules/ai. Bridged as string literals so this starter keeps compiling
    // against atmosphere-ai versions that predate the preset classes.
    static final String HARNESS_ENABLED_PARAM = "org.atmosphere.ai.harness.enabled";
    static final String HARNESS_EXCLUDE_PATHS_PARAM = "org.atmosphere.ai.harness.exclude-paths";
    static final String COMPACTION_PARAM = "org.atmosphere.ai.compaction";
    static final String PROMPT_CACHE_DEFAULT_PARAM = "org.atmosphere.ai.prompt-cache.default";

    /** The name of the context's {@link AiEnvironment} singleton. */
    static final String AI_ENVIRONMENT_BEAN = "atmosphereAiEnvironment";

    /**
     * Creates this application's {@link AiEnvironment} from the
     * {@code atmosphere.ai.*} knobs of the Spring {@code Environment}
     * ({@link AiConfig#knobProperties()}: generation parameters, planning,
     * filesystem, runtime, ...), so a value set in {@code application.yml} or
     * {@code application.properties} is honoured by this application, and by
     * no other application in the JVM. A JVM system property or the knob's
     * {@code LLM_*} environment variable still wins over it
     * ({@link AiEnvironment#knob(String)}). Nothing is written to the JVM system
     * properties; closing the context closes the environment.
     *
     * <p>A {@code BeanFactoryPostProcessor}, declared {@code static}: it creates
     * the environment before any singleton is created, so the application's own
     * beans, which are created before the auto-configuration's, already see its
     * knobs through the static API (an {@code LlmSettings} bean built with
     * {@code AiConfig.configure}, a bean resolving the {@code AgentRuntime}).</p>
     */
    @Bean
    @ConditionalOnMissingBean(AiKnobBridge.class)
    public static AiKnobBridge atmosphereAiKnobBridge(org.springframework.core.env.Environment environment) {
        return new AiKnobBridge(environment);
    }

    /**
     * Creates the context's {@link AiEnvironment} from a Spring
     * {@code Environment} when the bean factory is post-processed, before any
     * singleton exists, and registers it as the
     * {@value AtmosphereAiAutoConfiguration#AI_ENVIRONMENT_BEAN} singleton. {@code destroy()} closes it, and only it (Ownership,
     * Correctness Invariant #1).
     */
    static final class AiKnobBridge implements
            org.springframework.beans.factory.config.BeanFactoryPostProcessor,
            org.springframework.core.PriorityOrdered,
            org.springframework.beans.factory.DisposableBean {

        private final org.springframework.core.env.Environment environment;
        private volatile AiEnvironment aiEnvironment;

        AiKnobBridge(org.springframework.core.env.Environment environment) {
            this.environment = environment;
        }

        @Override
        public void postProcessBeanFactory(
                org.springframework.beans.factory.config.ConfigurableListableBeanFactory beanFactory) {
            if (aiEnvironment == null) {
                aiEnvironment = AiEnvironment.create(key -> value(environment, key));
                if (!beanFactory.containsSingleton(AI_ENVIRONMENT_BEAN)) {
                    beanFactory.registerSingleton(AI_ENVIRONMENT_BEAN, aiEnvironment);
                }
            }
        }

        /**
         * The context's environment.
         *
         * @throws IllegalStateException before the bean factory was post-processed
         */
        AiEnvironment aiEnvironment() {
            var created = aiEnvironment;
            if (created == null) {
                throw new IllegalStateException("The AI environment is created when the bean factory "
                        + "is post-processed");
            }
            return created;
        }

        @Override
        public int getOrder() {
            return org.springframework.core.Ordered.HIGHEST_PRECEDENCE;
        }

        /**
         * The property as a string. A YAML list ({@code stop: [END, STOP]}) has
         * no value under its own key, so it is bound and joined with commas,
         * the separator the {@code LLM_*} form of a list knob uses.
         */
        private static String value(org.springframework.core.env.Environment environment, String key) {
            var value = environment.getProperty(key);
            if (value != null) {
                return value;
            }
            return org.springframework.boot.context.properties.bind.Binder.get(environment)
                    .bind(key, org.springframework.boot.context.properties.bind.Bindable.listOf(String.class))
                    .map(list -> String.join(",", list))
                    .orElse(null);
        }

        @Override
        public void destroy() {
            var current = aiEnvironment;
            if (current != null) {
                current.close();
            }
        }
    }

    /**
     * The context's {@link AiEnvironment}, attached to its
     * {@link AtmosphereFramework} so the {@code @AiEndpoint}, {@code @Agent} and
     * {@code @Coordinator} processors, which run when the web server starts,
     * use it. Attaching fails when the framework already has an environment
     * (one created before this context's: two for one application).
     *
     * @param environment the attached environment
     */
    record AiEnvironmentAttachment(AiEnvironment environment) {
    }

    /**
     * Attaches the context's {@link AiEnvironment} to its framework, then makes
     * the application's {@code LlmSettings} bean the environment's own settings
     * (the starter's {@code atmosphereAiSettings}, or the application's own;
     * with several, the {@code @Primary} one, and none is an error).
     */
    @Bean
    AiEnvironmentAttachment atmosphereAiEnvironmentAttachment(AtmosphereFramework framework,
            AiKnobBridge aiKnobBridge,
            org.springframework.beans.factory.ObjectProvider<AiConfig.LlmSettings> settingsProvider,
            org.springframework.beans.factory.ListableBeanFactory beanFactory) {
        var aiEnvironment = aiKnobBridge.aiEnvironment();
        aiEnvironment.attachTo(framework.getAtmosphereConfig());
        var settings = settingsProvider.getIfUnique();
        if (settings == null) {
            var names = beanFactory.getBeanNamesForType(AiConfig.LlmSettings.class);
            if (names.length > 1) {
                throw new IllegalStateException("Several AiConfig.LlmSettings beans " + java.util.List.of(names)
                        + " and none is @Primary: mark the one this application's AI endpoints use "
                        + "with @Primary");
            }
        } else if (!aiEnvironment.hasOwnSettings() || aiEnvironment.settings() != settings) {
            // A bean that is the process default's settings (AiConfig.get()
            // at creation) is adopted too, so another context configuring the
            // process default later does not change this one's.
            aiEnvironment.adopt(settings);
        }
        return new AiEnvironmentAttachment(aiEnvironment);
    }

    /**
     * The application's {@link org.atmosphere.ai.invoke.AgentDirectory}: the
     * {@code @Agent}s Java code in this application can call in-process, by
     * name. It is the framework's own directory, which the agent processor fills
     * when the server starts and the framework's shutdown empties, so the bean
     * has no destroy method of its own (Correctness Invariant #1).
     */
    @Bean
    org.atmosphere.ai.invoke.AgentDirectory atmosphereAgentDirectory(AtmosphereFramework framework) {
        return org.atmosphere.ai.invoke.AgentDirectory.of(framework.getAtmosphereConfig());
    }

    /**
     * Resolves the {@code AgentRuntime} once every singleton, the LLM settings
     * included, exists, when {@code atmosphere.ai.runtime} names one: a name
     * that matches no available runtime fails startup with the requested and
     * the available names (Correctness Invariant #5), instead of failing the
     * first request or running another runtime. Then names the generation
     * knobs the LLM settings in use do not apply, when they were built before
     * the knobs were installed ({@link AiConfig#reportKnobsNotInEffect()}).
     */
    @Bean
    org.springframework.beans.factory.SmartInitializingSingleton atmosphereAiRuntimeSelection(
            AtmosphereFramework framework, AiEnvironmentAttachment attachment) {
        return () -> {
            var aiEnvironment = attachment.environment();
            var attached = AiEnvironment.find(framework.getAtmosphereConfig()).orElse(null);
            if (attached != aiEnvironment) {
                throw new IllegalStateException("The Atmosphere framework uses the AI environment "
                        + attached + ", not this application's " + aiEnvironment);
            }
            aiEnvironment.knob(AiConfig.RUNTIME_PROPERTY).ifPresent(requested ->
                    logger.info("AgentRuntime '{}' selected by {}={}",
                            aiEnvironment.runtimes().resolve().name(),
                            AiConfig.RUNTIME_PROPERTY, requested));
            aiEnvironment.reportKnobsNotInEffect();
        };
    }

    @Bean
    @ConditionalOnMissingBean(AiConfig.LlmSettings.class)
    public AiConfig.LlmSettings atmosphereAiSettings(AtmosphereProperties properties,
            // The settings are built with the environment's knobs. The bridge,
            // a BeanFactoryPostProcessor, creates it before any bean exists.
            AiKnobBridge aiKnobBridge) {
        var aiProps = properties.getAi();
        var apiKey = resolveApiKey(aiProps);
        var model = resolveModel(aiProps);
        var baseUrl = resolveBaseUrl(aiProps);
        var mode = resolveMode(aiProps);
        if (apiKey == null && !"local".equalsIgnoreCase(mode)) {
            if (aiProps.isFailFast()) {
                throw new IllegalStateException(
                        "Atmosphere AI is configured to fail-fast but no API key was found. "
                                + "Set atmosphere.ai.api-key / LLM_API_KEY / OPENAI_API_KEY / "
                                + "GEMINI_API_KEY, or set atmosphere.ai.fail-fast=false to boot "
                                + "without credentials (dev mode only).");
            }
            logger.warn("No AI API key configured. Set atmosphere.ai.api-key, "
                    + "LLM_API_KEY, OPENAI_API_KEY, or GEMINI_API_KEY environment variable "
                    + "(set atmosphere.ai.fail-fast=true to refuse startup on missing keys)");
        }
        // This application's settings; configuring them drops the
        // environment's cached runtime resolution, so DemoAgentRuntime (whose
        // availability depends on the settings) is evaluated against them.
        var settings = aiKnobBridge.aiEnvironment().configure(mode, model, apiKey, baseUrl);
        logger.info("Atmosphere AI configured: mode={}, model={}", mode, model);
        return settings;
    }

    private String resolveMode(AtmosphereProperties.AiProperties aiProps) {
        if (aiProps.getMode() != null && !aiProps.getMode().isBlank()) {
            return aiProps.getMode();
        }
        var envMode = env("LLM_MODE");
        return envMode != null ? envMode : AiConfig.DEFAULT_MODE;
    }

    private String resolveModel(AtmosphereProperties.AiProperties aiProps) {
        if (aiProps.getModel() != null && !aiProps.getModel().isBlank()) {
            return aiProps.getModel();
        }
        var envModel = env("LLM_MODEL");
        return envModel != null ? envModel : AiConfig.DEFAULT_MODEL;
    }

    private String resolveBaseUrl(AtmosphereProperties.AiProperties aiProps) {
        if (aiProps.getBaseUrl() != null && !aiProps.getBaseUrl().isBlank()) {
            return aiProps.getBaseUrl();
        }
        return env("LLM_BASE_URL");
    }

    @Bean
    @ConditionalOnMissingBean
    public AtmosphereAiEndpointRegistrar atmosphereAiEndpointRegistrar(
            AtmosphereFramework framework,
            AtmosphereProperties properties,
            org.springframework.beans.factory.ObjectProvider<AiGuardrail> guardrailProvider,
            org.springframework.beans.factory.ObjectProvider<GovernancePolicy> policyProvider,
            org.springframework.beans.factory.ObjectProvider<AiConfig.LlmSettings> settingsProvider,
            // Injected for ordering only: the code-exec sysprop bridge must run
            // before anything that could initialize the framework's endpoint scan.
            CodeExecPropertyBridge codeExecPropertyBridge,
            // Likewise for the atmosphere.ai.* knobs, atmosphere.ai.runtime among
            // them, when the application supplies its own LlmSettings bean.
            AiKnobBridge aiKnobBridge) {
        var guardrails = guardrailProvider.orderedStream().toList();
        // Bridge the bean list into framework properties so user-defined
        // @AiEndpoint classes (which go through AiEndpointProcessor, not
        // this registrar) also pick them up. Without this publish, the
        // registrar applied guardrails to the default endpoint only and
        // @AiEndpoint paths were starved.
        if (!guardrails.isEmpty()) {
            framework.getAtmosphereConfig().properties()
                    .put(AiGuardrail.GUARDRAILS_PROPERTY, guardrails);
            logger.info("Bridged {} Spring AiGuardrail bean(s) into framework properties: {}",
                    guardrails.size(),
                    guardrails.stream().map(g -> g.getClass().getSimpleName()).toList());
        }
        var policies = policyProvider.orderedStream().toList();
        if (!policies.isEmpty()) {
            var props = framework.getAtmosphereConfig().properties();
            var existing = props.get(GovernancePolicy.POLICIES_PROPERTY);
            if (existing instanceof java.util.List<?> published && !published.isEmpty()) {
                // An application already published a composed policy chain —
                // ordering, phase scoping, Timed/Counting wrappers, YAML rule
                // layers that are not Spring beans. Bridge only the beans the
                // chain does not already carry (matched by policy name, which
                // every decorator delegates): a blind put() would replace the
                // composition with the raw bean list and silently drop the
                // non-bean layers (exactly how the ms-governance sample lost
                // its MS-schema YAML rules).
                var publishedNames = published.stream()
                        .filter(GovernancePolicy.class::isInstance)
                        .map(p -> ((GovernancePolicy) p).name())
                        .collect(java.util.stream.Collectors.toSet());
                var missing = policies.stream()
                        .filter(p -> !publishedNames.contains(p.name()))
                        .toList();
                if (missing.isEmpty()) {
                    logger.info("GovernancePolicy chain already published ({} policies) — "
                            + "all {} Spring bean(s) present, nothing to bridge",
                            published.size(), policies.size());
                } else {
                    var merged = new java.util.ArrayList<Object>(published);
                    merged.addAll(missing);
                    props.put(GovernancePolicy.POLICIES_PROPERTY, java.util.List.copyOf(merged));
                    logger.info("Appended {} Spring GovernancePolicy bean(s) to the published "
                            + "chain ({} total): {}", missing.size(), merged.size(),
                            missing.stream().map(GovernancePolicy::name).toList());
                }
            } else {
                props.put(GovernancePolicy.POLICIES_PROPERTY, policies);
                logger.info("Bridged {} Spring GovernancePolicy bean(s) into framework properties: {}",
                        policies.size(),
                        policies.stream().map(GovernancePolicy::name).toList());
            }
        }
        // Bridge the RAG injection-safety policy into framework init-params so
        // AiEndpointProcessor wraps every @AiEndpoint ContextProvider. On by
        // default and fail-closed; disable with atmosphere.ai.rag.safety.enabled=false.
        var rag = properties.getAi().getRag().getSafety();
        framework.addInitParameter(RagSafetyConfig.ENABLED_KEY, String.valueOf(rag.isEnabled()));
        framework.addInitParameter(RagSafetyConfig.FAIL_OPEN_KEY, String.valueOf(rag.isFailOpen()));
        if (rag.getTier() != null) {
            framework.addInitParameter(RagSafetyConfig.TIER_KEY, rag.getTier());
        }
        if (rag.getOnBreach() != null) {
            framework.addInitParameter(RagSafetyConfig.ON_BREACH_KEY, rag.getOnBreach());
        }
        logger.info("RAG injection-safety: enabled={}, tier={}, onBreach={}, failOpen={}",
                rag.isEnabled(), rag.getTier(), rag.getOnBreach(), rag.isFailOpen());
        // Bridge the RAG over-fetch + rerank retrieval policy so
        // AiEndpointProcessor resolves it per endpoint (off by default —
        // atmosphere.ai.rag.reranker=llm opts in).
        var retrieval = properties.getAi().getRag();
        if (retrieval.getReranker() != null) {
            framework.addInitParameter(RagRetrieval.RERANKER_KEY, retrieval.getReranker());
        }
        framework.addInitParameter(RagRetrieval.OVERFETCH_KEY,
                String.valueOf(retrieval.getOverfetch()));
        framework.addInitParameter(RagRetrieval.RERANKER_TIMEOUT_MS_KEY,
                String.valueOf(retrieval.getRerankerTimeoutMs()));
        // Bridge the long-term-memory injection-safety policy (OWASP Agentic A03)
        // into framework init-params, then resolve + install it as the framework
        // default so LongTermMemoryInterceptor screens every extracted fact before
        // it is persisted. On by default and fail-closed; disable with
        // atmosphere.ai.memory.safety.enabled=false.
        var mem = properties.getAi().getMemory().getSafety();
        framework.addInitParameter(MemorySafetyConfig.ENABLED_KEY, String.valueOf(mem.isEnabled()));
        framework.addInitParameter(MemorySafetyConfig.FAIL_OPEN_KEY, String.valueOf(mem.isFailOpen()));
        if (mem.getTier() != null) {
            framework.addInitParameter(MemorySafetyConfig.TIER_KEY, mem.getTier());
        }
        if (mem.getOnBreach() != null) {
            framework.addInitParameter(MemorySafetyConfig.ON_BREACH_KEY, mem.getOnBreach());
        }
        // AiEndpointProcessor resolves + installs + publishes this once per
        // framework (before any LongTermMemoryInterceptor is built), so the
        // bridge only needs to seed the init-params above.
        logger.info("Memory injection-safety: enabled={}, tier={}, onBreach={}, failOpen={}",
                mem.isEnabled(), mem.getTier(), mem.getOnBreach(), mem.isFailOpen());
        // Bridge the OpenAI-compatible serving endpoint config into framework
        // init-params so the annotation processors (AgentProcessor /
        // AiEndpointProcessor) register the /atmosphere/v1/chat/completions
        // handler for every agent pipeline they build. Off by default — the
        // params are only bridged when the operator explicitly opts in
        // (Correctness Invariant #6: no new inbound surface ships silently).
        var openai = properties.getAi().getOpenai();
        if (openai.isEnabled()) {
            framework.addInitParameter(
                    org.atmosphere.ai.openai.OpenAiServing.ENABLED_PARAM, "true");
            if (openai.getDefaultAgent() != null && !openai.getDefaultAgent().isBlank()) {
                framework.addInitParameter(
                        org.atmosphere.ai.openai.OpenAiServing.DEFAULT_AGENT_PARAM,
                        openai.getDefaultAgent());
            }
            if (openai.getApiKey() != null && !openai.getApiKey().isBlank()) {
                framework.addInitParameter(
                        org.atmosphere.ai.openai.OpenAiServing.API_KEY_PARAM,
                        openai.getApiKey());
            }
            for (var mapping : openai.getModels().entrySet()) {
                framework.addInitParameter(
                        org.atmosphere.ai.openai.OpenAiServing.MODELS_PARAM_PREFIX
                                + mapping.getKey(),
                        mapping.getValue());
            }
            logger.info("OpenAI-compatible serving enabled at {} (models: {}, defaultAgent: {}, "
                            + "endpoint api-key: {})",
                    org.atmosphere.ai.openai.OpenAiServing.CHAT_COMPLETIONS_PATH,
                    openai.getModels().isEmpty() ? "registered agent names"
                            : openai.getModels().keySet(),
                    openai.getDefaultAgent() != null ? openai.getDefaultAgent() : "none",
                    openai.getApiKey() != null && !openai.getApiKey().isBlank()
                            ? "configured" : "NOT configured");
        }
        // Bridge the agent-as-artifact workspace location into a framework
        // init-param so AgentProcessor / CoordinatorProcessor load it and apply
        // its extension files. Unset by default — no workspace is loaded.
        var workspace = properties.getWorkspace();
        if (workspace != null && !workspace.isBlank()) {
            framework.addInitParameter(
                    org.atmosphere.ai.workspace.WorkspaceExtensions.WORKSPACE_PROPERTY, workspace);
            logger.info("Agent-as-artifact workspace configured: {}", workspace);
        }
        // Bridge the harness preset into framework init-params so the core
        // preset installer (modules/ai) resolves the primitives at endpoint
        // scan. The enabled switch is tri-state: only a non-null value is
        // bridged, so an explicit false reaches the runtime as the kill switch
        // while an absent property stays absent (annotation defaults apply).
        // Exclude-paths, compaction and the prompt-cache default bridge
        // whenever set — they matter under the unset default too, where
        // @Agent endpoints carry the full harness.
        var harness = properties.getAi().getHarness();
        if (harness.getEnabled() != null) {
            framework.addInitParameter(HARNESS_ENABLED_PARAM, String.valueOf(harness.getEnabled()));
        }
        var excludePaths = harness.getExcludePaths();
        if (excludePaths != null && !excludePaths.isEmpty()) {
            framework.addInitParameter(HARNESS_EXCLUDE_PATHS_PARAM,
                    String.join(",", excludePaths));
        }
        if (harness.getCompaction() != null && !harness.getCompaction().isBlank()) {
            framework.addInitParameter(COMPACTION_PARAM, harness.getCompaction());
        }
        if (harness.getPromptCacheDefault() != null
                && !harness.getPromptCacheDefault().isBlank()) {
            framework.addInitParameter(PROMPT_CACHE_DEFAULT_PARAM,
                    harness.getPromptCacheDefault());
        }
        if (Boolean.TRUE.equals(harness.getEnabled())) {
            // Force LLM settings resolution before naming the runtime so the log
            // reflects the configured client, not a stale pre-configure cache —
            // with no API key DemoAgentRuntime masks every primitive with canned
            // replies, and this line is where that must become visible.
            settingsProvider.getIfAvailable();
            String runtimeName;
            try {
                runtimeName = aiKnobBridge.aiEnvironment().runtimes().resolve().name();
            } catch (LinkageError | RuntimeException e) {
                logger.debug("Could not resolve the AgentRuntime for the harness preset log", e);
                runtimeName = "unknown";
            }
            logger.info("Harness enabled app-wide (AgentRuntime={}): excludePaths={}, "
                    + "compaction={}, promptCacheDefault={}, durable runs implied unless "
                    + "atmosphere.durable-runs.enabled is set explicitly",
                    runtimeName,
                    excludePaths == null ? java.util.List.of() : excludePaths,
                    harness.getCompaction(), harness.getPromptCacheDefault());
        } else if (Boolean.FALSE.equals(harness.getEnabled())) {
            logger.info("Harness kill switch active (atmosphere.ai.harness.enabled=false) — "
                    + "harness primitives disabled everywhere, beating annotations");
        }
        return new AtmosphereAiEndpointRegistrar(framework, properties, guardrails);
    }

    /**
     * Bridges the {@code atmosphere.ai.code.*} Spring properties to the
     * {@code org.atmosphere.ai.code.*} JVM system properties
     * {@link CodeSandboxConfig} reads, making the sysprop-only code-exec keys
     * reachable from {@code application.yml}. Bean creation happens while
     * singletons are instantiated — before the servlet container's deferred
     * load-on-startup initializes the Atmosphere servlet, whose endpoint scan
     * consults the once-per-JVM {@code CodeExecSupport.shared()} gate — and the
     * {@code atmosphereAiEndpointRegistrar} bean depends on this bridge so the
     * ordering is explicit in the bean graph.
     *
     * <p>A system property the operator already set on the JVM is never
     * overridden (the JVM wins), and on shutdown only the properties this
     * bridge itself set are cleared (Ownership, Correctness Invariant #1).
     * This bridge does NOT enable code execution by itself and the harness
     * preset never sets {@code atmosphere.ai.code.enabled} — executing
     * model-generated code stays an explicit opt-in (Correctness
     * Invariant #6).</p>
     */
    @Bean
    @ConditionalOnMissingBean(CodeExecPropertyBridge.class)
    public CodeExecPropertyBridge atmosphereCodeExecPropertyBridge(AtmosphereProperties properties) {
        var bridge = CodeExecPropertyBridge.install(properties.getAi().getCode());
        if (!bridge.ownedKeys().isEmpty()) {
            logger.info("Bridged {} atmosphere.ai.code.* propert{} to system properties: {}",
                    bridge.ownedKeys().size(), bridge.ownedKeys().size() == 1 ? "y" : "ies",
                    bridge.ownedKeys());
        }
        if (!bridge.skippedKeys().isEmpty()) {
            logger.info("JVM system propert{} already set — not overridden (JVM wins): {}",
                    bridge.skippedKeys().size() == 1 ? "y" : "ies", bridge.skippedKeys());
        }
        return bridge;
    }

    /**
     * Records which {@code org.atmosphere.ai.code.*} system properties the
     * bridge set (owned) and which it left untouched because the operator had
     * already set them on the JVM (skipped). {@code destroy()} clears only the
     * owned keys so context restarts don't leak bridged config and never
     * clobber operator-set JVM properties.
     */
    static final class CodeExecPropertyBridge
            implements org.springframework.beans.factory.DisposableBean {

        private final java.util.List<String> ownedKeys;
        private final java.util.List<String> skippedKeys;

        private CodeExecPropertyBridge(java.util.List<String> ownedKeys,
                java.util.List<String> skippedKeys) {
            this.ownedKeys = ownedKeys;
            this.skippedKeys = skippedKeys;
        }

        static CodeExecPropertyBridge install(AtmosphereProperties.CodeProperties code) {
            var owned = new java.util.ArrayList<String>();
            var skipped = new java.util.ArrayList<String>();
            // enabled is only bridged when true — an absent sysprop already
            // means disabled, and a JVM-set value wins either way.
            bridge(CodeSandboxConfig.ENABLED, code.isEnabled() ? "true" : null, owned, skipped);
            bridge(CodeSandboxConfig.ENGINE, code.getEngine(), owned, skipped);
            bridge(CodeSandboxConfig.IMAGE, code.getImage(), owned, skipped);
            bridge(CodeSandboxConfig.NETWORK, code.getNetwork(), owned, skipped);
            bridge(CodeSandboxConfig.MEMORY, code.getMemory(), owned, skipped);
            bridge(CodeSandboxConfig.CPUS,
                    code.getCpus() == null ? null : String.valueOf(code.getCpus()), owned, skipped);
            bridge(CodeSandboxConfig.PIDS_LIMIT,
                    code.getPidsLimit() == null ? null : String.valueOf(code.getPidsLimit()),
                    owned, skipped);
            bridge(CodeSandboxConfig.EXEC_TIMEOUT_SECONDS,
                    code.getExecTimeoutSeconds() == null
                            ? null : String.valueOf(code.getExecTimeoutSeconds()),
                    owned, skipped);
            bridge(CodeSandboxConfig.SANDBOX_TTL_SECONDS,
                    code.getSandboxTtlSeconds() == null
                            ? null : String.valueOf(code.getSandboxTtlSeconds()),
                    owned, skipped);
            bridge(CodeSandboxConfig.MAX_OUTPUT_BYTES,
                    code.getMaxOutputBytes() == null
                            ? null : String.valueOf(code.getMaxOutputBytes()),
                    owned, skipped);
            bridge(CodeSandboxConfig.SETUP, code.getSetup(), owned, skipped);
            return new CodeExecPropertyBridge(
                    java.util.List.copyOf(owned), java.util.List.copyOf(skipped));
        }

        private static void bridge(String key, String value,
                java.util.List<String> owned, java.util.List<String> skipped) {
            if (value == null || value.isBlank()) {
                return;
            }
            if (System.getProperty(key) != null) {
                skipped.add(key);
                return;
            }
            System.setProperty(key, value);
            owned.add(key);
        }

        @Override
        public void destroy() {
            ownedKeys.forEach(System::clearProperty);
        }

        /** Exposed so tests can assert which keys this bridge set. */
        java.util.List<String> ownedKeys() {
            return ownedKeys;
        }

        /** Exposed so tests can assert which keys the JVM already owned. */
        java.util.List<String> skippedKeys() {
            return skippedKeys;
        }
    }

    /**
     * Bridges the application's {@link FactResolver} bean (if any) into the
     * framework's properties so {@code AiEndpointHandler} picks it up at
     * turn dispatch. Same template as
     * {@code AtmosphereCoordinatorAutoConfiguration.atmosphereCoordinatorJournalBridge}
     * — framework-scoped, lifecycle owned by Spring, no process-wide static.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnBean(FactResolver.class)
    public FactResolverBridge atmosphereFactResolverBridge(
            AtmosphereFramework framework, FactResolver resolver) {
        framework.getAtmosphereConfig().properties()
                .put(FactResolver.FACT_RESOLVER_PROPERTY, resolver);
        logger.info("Bridged Spring FactResolver bean {} into AiEndpointHandler "
                + "(lifecycle: Spring-owned)", resolver.getClass().getName());
        return new FactResolverBridge(resolver);
    }

    /**
     * Marker bean recording that a Spring-managed FactResolver has been
     * bridged into the framework properties. The bean carries the resolver
     * reference so tests and diagnostics can verify the bridge was wired
     * without poking at framework properties directly.
     */
    public record FactResolverBridge(FactResolver resolver) { }

    /**
     * Opt-in PII redaction guardrail. Off by default — enable with
     * {@code atmosphere.ai.guardrails.pii.enabled=true}. Redacts emails,
     * phone numbers, credit card numbers, and US SSNs from requests and
     * responses; set {@code atmosphere.ai.guardrails.pii.blocking=true} to
     * block instead of redact.
     */
    @Bean
    @ConditionalOnMissingBean(name = "atmospherePiiGuardrail")
    @ConditionalOnProperty(name = "atmosphere.ai.guardrails.pii.enabled", havingValue = "true")
    public PiiRedactionGuardrail atmospherePiiGuardrail(
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.guardrails.pii.blocking:false}") boolean blocking) {
        var g = new PiiRedactionGuardrail();
        if (blocking) {
            logger.info("PiiRedactionGuardrail registered (blocking mode)");
            return g.blocking();
        }
        logger.info("PiiRedactionGuardrail registered (redacting mode)");
        return g;
    }

    /**
     * Opt-in drift / output-length guardrail. Off by default — enable with
     * {@code atmosphere.ai.guardrails.drift.enabled=true}. Maintains a
     * rolling window of response lengths and blocks outliers beyond
     * {@code atmosphere.ai.guardrails.drift.z-score-threshold} standard
     * deviations.
     */
    @Bean
    @ConditionalOnMissingBean(name = "atmosphereDriftGuardrail")
    @ConditionalOnProperty(name = "atmosphere.ai.guardrails.drift.enabled", havingValue = "true")
    public OutputLengthZScoreGuardrail atmosphereDriftGuardrail(
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.guardrails.drift.window-size:50}") int windowSize,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.guardrails.drift.z-score-threshold:3.0}") double zThreshold,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.guardrails.drift.min-samples:10}") int minSamples) {
        logger.info("OutputLengthZScoreGuardrail registered (window={}, z={}, minSamples={})",
                windowSize, zThreshold, minSamples);
        return new OutputLengthZScoreGuardrail(windowSize, zThreshold, minSamples);
    }

    /**
     * Opt-in per-tenant cost ceiling. Off by default — enable with
     * {@code atmosphere.ai.guardrails.cost.enabled=true} and set a USD
     * ceiling via {@code atmosphere.ai.guardrails.cost.budget-usd}.
     * Enforcement only kicks in when both this bean AND a
     * {@link org.atmosphere.ai.cost.TokenPricing} bean are present — without
     * pricing the framework cannot compute per-turn cost and {@code addCost}
     * would stay at zero, so exposing the guardrail alone would silently
     * publish a dashboard that never triggers.
     */
    @Bean
    @ConditionalOnMissingBean(name = "atmosphereCostCeilingGuardrail")
    @ConditionalOnProperty(name = "atmosphere.ai.guardrails.cost.enabled", havingValue = "true")
    public org.atmosphere.ai.guardrails.CostCeilingGuardrail atmosphereCostCeilingGuardrail(
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.guardrails.cost.budget-usd:0.0}") double budgetUsd) {
        logger.info("CostCeilingGuardrail registered (budgetUsd={})", budgetUsd);
        return new org.atmosphere.ai.guardrails.CostCeilingGuardrail(budgetUsd);
    }

    /**
     * Opt-in content-safety moderation guardrail. Off by default — enable with
     * {@code atmosphere.ai.guardrails.moderation.enabled=true}. Blocks turns
     * whose request and/or response are flagged for hate, harassment, self-harm,
     * sexual, violent, or illicit content.
     *
     * <p>Detector tier is selected by
     * {@code atmosphere.ai.guardrails.moderation.detector}:</p>
     * <ul>
     *   <li>{@code rule} (default) — zero-dependency phrase matching
     *       ({@link org.atmosphere.ai.guardrails.RuleBasedModerationDetector}),
     *       cheap enough for {@link org.atmosphere.ai.guardrails.ModerationGuardrail.Scope#BOTH}.</li>
     *   <li>{@code llm} — one boolean decision per category
     *       ({@link org.atmosphere.ai.guardrails.LlmModerationDetector}) through the
     *       {@code DecisionModel} of this context's {@link AiEnvironment}; pinned to
     *       {@link org.atmosphere.ai.guardrails.ModerationGuardrail.Scope#REQUEST}
     *       so the model is consulted once per turn, not on every streamed chunk.</li>
     * </ul>
     *
     * <p>Fail-closed by default (a detector outage, or a category the LLM
     * detector could not clear, blocks the turn); set
     * {@code atmosphere.ai.guardrails.moderation.fail-open=true} to admit on
     * detector error instead.</p>
     */
    @Bean
    @ConditionalOnMissingBean(name = "atmosphereModerationGuardrail")
    @ConditionalOnProperty(name = "atmosphere.ai.guardrails.moderation.enabled", havingValue = "true")
    public org.atmosphere.ai.guardrails.ModerationGuardrail atmosphereModerationGuardrail(
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.guardrails.moderation.detector:rule}") String detector,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.guardrails.moderation.fail-open:false}") boolean failOpen,
            AiKnobBridge aiKnobBridge) {
        var llm = "llm".equalsIgnoreCase(detector);
        // The LLM detector asks this context's decision model, not whichever
        // application the JVM-wide static API resolves when several run.
        var guardrail = llm
                ? new org.atmosphere.ai.guardrails.ModerationGuardrail(
                        org.atmosphere.ai.guardrails.LlmModerationDetector.forEnvironment(aiKnobBridge.aiEnvironment()))
                        .scope(org.atmosphere.ai.guardrails.ModerationGuardrail.Scope.REQUEST)
                : new org.atmosphere.ai.guardrails.ModerationGuardrail();
        if (failOpen) {
            guardrail = guardrail.failOpen();
        }
        logger.info("ModerationGuardrail registered (detector={}, failClosed={})",
                llm ? "llm" : "rule", !failOpen);
        return guardrail;
    }

    /**
     * Opt-in OAuth on-behalf-of (RFC 8693 token-exchange) credential vault. Off
     * by default — enable with {@code atmosphere.ai.identity.oauth-obo.enabled=true}
     * and configure the {@code token-endpoint} / {@code client-id} /
     * {@code client-secret}. The resulting
     * {@link org.atmosphere.ai.identity.CredentialStore} exchanges each user's
     * stored subject token for a short-lived access token scoped to the
     * downstream tool — applications inject this bean as the {@code CredentialStore}
     * backing their {@code AgentIdentity}.
     *
     * <p>Set {@code master-key} (base64) to back subject-token storage with the
     * AES-GCM encrypted store; without it tokens are held unencrypted in memory
     * (a startup warning fires).</p>
     */
    @Bean
    @ConditionalOnMissingBean(name = "atmosphereOAuthOboCredentialStore")
    @ConditionalOnProperty(name = "atmosphere.ai.identity.oauth-obo.enabled", havingValue = "true")
    public org.atmosphere.ai.identity.OAuthOnBehalfOfCredentialStore atmosphereOAuthOboCredentialStore(
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.identity.oauth-obo.token-endpoint}") String tokenEndpoint,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.identity.oauth-obo.client-id}") String clientId,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.identity.oauth-obo.client-secret:}") String clientSecret,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.identity.oauth-obo.default-scope:}") String scope,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.identity.oauth-obo.default-audience:}") String audience,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.identity.oauth-obo.subject-token-key:oauth.subject_token}") String subjectKey,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.identity.oauth-obo.master-key:}") String masterKeyB64) {
        org.atmosphere.ai.identity.CredentialStore backing;
        if (masterKeyB64 != null && !masterKeyB64.isBlank()) {
            backing = new org.atmosphere.ai.identity.AtmosphereEncryptedCredentialStore(
                    java.util.Base64.getDecoder().decode(masterKeyB64));
        } else {
            logger.warn("atmosphere.ai.identity.oauth-obo.master-key not set — subject tokens "
                    + "are stored UNENCRYPTED in memory; set a base64 master key for production");
            backing = new org.atmosphere.ai.identity.InMemoryCredentialStore();
        }
        var config = org.atmosphere.ai.identity.OAuthOboConfig.builder(
                        java.net.URI.create(tokenEndpoint), clientId, clientSecret)
                .defaultScope(scope == null || scope.isBlank() ? null : scope)
                .defaultAudience(audience == null || audience.isBlank() ? null : audience)
                .subjectTokenKey(subjectKey)
                .build();
        logger.info("OAuthOnBehalfOfCredentialStore registered (endpoint={}, encryptedBacking={})",
                tokenEndpoint, masterKeyB64 != null && !masterKeyB64.isBlank());
        return new org.atmosphere.ai.identity.OAuthOnBehalfOfCredentialStore(backing, config);
    }

    /**
     * Opt-in production gateway profile. Off by default — the framework keeps
     * the permissive dev gateway (1M calls/hour) until an operator sets
     * {@code atmosphere.ai.gateway.profile=production}, which installs the
     * {@link org.atmosphere.ai.gateway.GatewayProfiles#production()} limits
     * into the process-wide {@code AiGatewayHolder}: a per-principal request
     * ceiling plus a separate, tighter ceiling for the shared
     * {@link org.atmosphere.ai.gateway.AiGateway#ANONYMOUS_USER} bucket every
     * unauthenticated caller collapses into.
     *
     * <p>Each dimension is overridable —
     * {@code atmosphere.ai.gateway.max-requests-per-window},
     * {@code .window-seconds}, {@code .anonymous-max-requests} — and a
     * {@code CredentialResolver} / {@code GatewayTraceExporter} bean is
     * composed in when present, so the profile is a starting point rather
     * than a ceiling on configurability.</p>
     */
    @Bean
    @ConditionalOnMissingBean(GatewayProfileInstaller.class)
    @ConditionalOnProperty(name = "atmosphere.ai.gateway.profile",
            havingValue = org.atmosphere.ai.gateway.GatewayProfiles.PRODUCTION)
    public GatewayProfileInstaller atmosphereGatewayProfileInstaller(
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.gateway.max-requests-per-window:0}") int maxRequests,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.gateway.window-seconds:0}") int windowSeconds,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.gateway.anonymous-max-requests:0}") int anonymousMaxRequests,
            org.springframework.beans.factory.ObjectProvider<
                    org.atmosphere.ai.gateway.AiGateway.CredentialResolver> resolverProvider,
            org.springframework.beans.factory.ObjectProvider<
                    org.atmosphere.ai.gateway.AiGateway.GatewayTraceExporter> exporterProvider) {
        var resolver = resolverProvider.getIfAvailable(
                org.atmosphere.ai.gateway.AiGateway.CredentialResolver::noop);
        var exporter = exporterProvider.getIfAvailable(
                org.atmosphere.ai.gateway.AiGateway.GatewayTraceExporter::noop);
        var gateway = org.atmosphere.ai.gateway.GatewayProfiles.production(
                maxRequests,
                windowSeconds > 0 ? java.time.Duration.ofSeconds(windowSeconds) : null,
                anonymousMaxRequests, resolver, exporter);
        return new GatewayProfileInstaller(gateway);
    }

    /**
     * Installs the configured {@link org.atmosphere.ai.gateway.AiGateway} into
     * the process-wide {@code AiGatewayHolder} on startup and restores the
     * permissive default on shutdown, so a context restart never leaves a
     * stale gateway behind (Ownership, Correctness Invariant #1 — the
     * installer resets only because it is what installed).
     */
    static final class GatewayProfileInstaller
            implements org.springframework.beans.factory.SmartInitializingSingleton,
                       org.springframework.beans.factory.DisposableBean {

        private final org.atmosphere.ai.gateway.AiGateway gateway;

        GatewayProfileInstaller(org.atmosphere.ai.gateway.AiGateway gateway) {
            this.gateway = gateway;
        }

        @Override
        public void afterSingletonsInstantiated() {
            org.atmosphere.ai.gateway.AiGatewayHolder.install(gateway);
            logger.info("AiGateway production profile installed "
                            + "({} requests / {}s per principal, {} for the shared "
                            + "anonymous bucket)",
                    gateway.rateLimiter().maxRequests(),
                    gateway.rateLimiter().window().toSeconds(),
                    gateway.anonymousRateLimiter().maxRequests());
        }

        @Override
        public void destroy() {
            org.atmosphere.ai.gateway.AiGatewayHolder.reset();
        }

        /** Exposed so tests can assert the exact gateway that was installed. */
        org.atmosphere.ai.gateway.AiGateway gateway() {
            return gateway;
        }
    }

    /**
     * Publishes a {@link org.atmosphere.ai.cost.CostAccountant} into the
     * process-wide holder the {@code AiStreamingSession} decorator chain
     * reads. Priority:
     *
     * <ol>
     *   <li>A user-supplied {@link org.atmosphere.ai.cost.CostAccountant}
     *       bean (custom attribution — ledger, Micrometer, third-party
     *       billing).</li>
     *   <li>A built-in {@link org.atmosphere.ai.cost.CostCeilingAccountant}
     *       composed from the
     *       {@link org.atmosphere.ai.guardrails.CostCeilingGuardrail} +
     *       {@link org.atmosphere.ai.cost.TokenPricing} beans — this is
     *       the production consumer that closes the
     *       {@code addCost} integration loop.</li>
     * </ol>
     *
     * <p>Without at least one of these paths the holder stays at its
     * no-op default and {@code CostAccountingSession} never wraps the
     * outgoing session — zero runtime overhead for deployments that do
     * not track cost.</p>
     *
     * <p>{@link org.springframework.beans.factory.DisposableBean}
     * restores the no-op on shutdown so the holder does not carry stale
     * state across hot-redeploy and test-context restarts.</p>
     */
    @Bean
    @ConditionalOnMissingBean(CostAccountantInstaller.class)
    public CostAccountantInstaller atmosphereCostAccountantInstaller(
            org.springframework.beans.factory.ObjectProvider<org.atmosphere.ai.cost.CostAccountant>
                    userAccountant,
            org.springframework.beans.factory.ObjectProvider<org.atmosphere.ai.guardrails.CostCeilingGuardrail>
                    guardrailProvider,
            org.springframework.beans.factory.ObjectProvider<org.atmosphere.ai.cost.TokenPricing>
                    pricingProvider) {
        var pricing = pricingProvider.getIfAvailable();
        var user = userAccountant.getIfAvailable();
        if (user != null) {
            return new CostAccountantInstaller(user, pricing, "user-bean");
        }
        var guardrail = guardrailProvider.getIfAvailable();
        if (guardrail != null && pricing != null) {
            return new CostAccountantInstaller(
                    new org.atmosphere.ai.cost.CostCeilingAccountant(guardrail, pricing),
                    pricing, "CostCeilingAccountant(guardrail+pricing)");
        }
        // No accountant to wire — the installer still publishes a bare
        // TokenPricing bean (if present) so the atmosphere.ai.cost meter is
        // fed even without enforcement (observability without a ceiling).
        return new CostAccountantInstaller(
                org.atmosphere.ai.cost.CostAccountant.NOOP, pricing,
                "NOOP (no CostAccountant, guardrail, or pricing bean)");
    }

    /**
     * Installs a {@link org.atmosphere.ai.cost.CostAccountant} into the
     * process-wide {@link org.atmosphere.ai.cost.CostAccountantHolder} — and
     * the application's {@link org.atmosphere.ai.cost.TokenPricing} into
     * {@link org.atmosphere.ai.cost.TokenPricingHolder}, which feeds the
     * {@code atmosphere.ai.cost} meter at the shared metrics seam — on
     * startup, restoring the no-ops on shutdown so the dispatch decorator
     * chain stays consistent across context restarts.
     */
    static final class CostAccountantInstaller
            implements org.springframework.beans.factory.SmartInitializingSingleton,
                       org.springframework.beans.factory.DisposableBean {

        private final org.atmosphere.ai.cost.CostAccountant accountant;
        private final org.atmosphere.ai.cost.TokenPricing pricing;
        private final String source;

        CostAccountantInstaller(org.atmosphere.ai.cost.CostAccountant accountant,
                                org.atmosphere.ai.cost.TokenPricing pricing, String source) {
            this.accountant = accountant;
            this.pricing = pricing;
            this.source = source;
        }

        @Override
        public void afterSingletonsInstantiated() {
            if (accountant != org.atmosphere.ai.cost.CostAccountant.NOOP) {
                org.atmosphere.ai.cost.CostAccountantHolder.install(accountant);
                logger.info("CostAccountant installed ({}): {}",
                        source, accountant.getClass().getSimpleName());
            } else {
                logger.debug("CostAccountantInstaller: {} — holder stays at NOOP", source);
            }
            if (pricing != null) {
                org.atmosphere.ai.cost.TokenPricingHolder.install(pricing);
                logger.info("TokenPricing installed — the atmosphere.ai.cost meter is live");
            }
        }

        @Override
        public void destroy() {
            org.atmosphere.ai.cost.CostAccountantHolder.reset();
            org.atmosphere.ai.cost.TokenPricingHolder.reset();
        }

        /** Exposed so tests can assert which path fired. */
        String source() {
            return source;
        }

        /** Exposed so tests can assert the resolved accountant. */
        org.atmosphere.ai.cost.CostAccountant accountant() {
            return accountant;
        }
    }

    /**
     * Opt-in crash-durable run resume. Off by default — enable with
     * {@code atmosphere.ai.resume.durable.enabled=true}. Installs a
     * {@link org.atmosphere.ai.resume.RunJournal}-backed
     * {@code RunRegistry} on the application ({@code RunRegistries}) so in-flight agent runs and their replay
     * buffers are persisted; on startup the registry rehydrates any runs the
     * journal still holds so a reconnecting client can replay what a run
     * produced before a crash or rolling redeploy.
     *
     * <p>The journal is resolved as: a user-supplied
     * {@link org.atmosphere.ai.resume.RunJournal} bean, else the bundled
     * crash-durable SQLite journal when the optional {@code atmosphere-checkpoint}
     * module is present, else the in-memory journal with a NOT-crash-durable
     * warning (Correctness Invariant #5 — never advertise crash-durability that
     * the runtime cannot honour). A journal this installer created is closed on
     * shutdown (Ownership, Correctness Invariant #1).</p>
     */
    @Bean
    @ConditionalOnMissingBean(RunRegistryInstaller.class)
    @ConditionalOnProperty(name = "atmosphere.ai.resume.durable.enabled", havingValue = "true")
    public RunRegistryInstaller atmosphereRunRegistryInstaller(
            AtmosphereProperties properties,
            org.springframework.beans.factory.ObjectProvider<org.atmosphere.ai.resume.RunJournal>
                    journalProvider,
            AtmosphereFramework framework,
            org.springframework.beans.factory.ObjectProvider<DurableRunSpineInstaller> spineInstaller) {
        return new RunRegistryInstaller(properties.getAi().getResume(), journalProvider, framework,
                spineInstaller);
    }

    /**
     * Builds a {@link org.atmosphere.ai.resume.RunJournal}-backed
     * {@code RunRegistry}, rehydrates persisted runs, and installs it on the
     * application ({@code RunRegistries}) on startup; removes it on shutdown, so
     * another application's runs are never in it and a redeploy or test-context
     * restart does not carry stale state. A journal this
     * installer created (the bundled SQLite/in-memory fallback) is closed on
     * shutdown; a user-supplied journal bean is left alone (Invariant #1).
     */
    static final class RunRegistryInstaller
            implements org.springframework.beans.factory.SmartInitializingSingleton,
                       org.springframework.beans.factory.DisposableBean {

        private final AtmosphereProperties.ResumeProperties config;
        private final org.springframework.beans.factory.ObjectProvider<
                org.atmosphere.ai.resume.RunJournal> journalProvider;
        // Non-null only when this installer created the journal — so destroy()
        // closes a journal we own but never a user-supplied bean (Invariant #1).
        private org.atmosphere.ai.resume.RunJournal ownedJournal;
        // The application the registry is installed on, and the registry this
        // installer put there: shutdown removes that one only.
        private final AtmosphereFramework framework;
        private org.atmosphere.ai.resume.RunRegistry installedRegistry;
        // The application's durable-run spine installer, when durable runs are
        // on: installed before the registry rehydrates, so a run its park holds
        // is told apart from one that did not survive the restart.
        private final org.springframework.beans.factory.ObjectProvider<DurableRunSpineInstaller> spineInstaller;

        RunRegistryInstaller(AtmosphereProperties.ResumeProperties config,
                             org.springframework.beans.factory.ObjectProvider<
                                     org.atmosphere.ai.resume.RunJournal> journalProvider,
                             AtmosphereFramework framework,
                             org.springframework.beans.factory.ObjectProvider<DurableRunSpineInstaller>
                                     spineInstaller) {
            this.config = config;
            this.journalProvider = journalProvider;
            this.framework = framework;
            this.spineInstaller = spineInstaller;
        }

        @Override
        public void afterSingletonsInstantiated() {
            var userJournal = journalProvider.getIfAvailable();
            org.atmosphere.ai.resume.RunJournal journal;
            if (userJournal != null) {
                journal = userJournal;
            } else {
                journal = resolveBundledJournal();
                ownedJournal = journal;
            }
            var registry = new org.atmosphere.ai.resume.RunRegistry(
                    java.time.Clock.systemUTC(),
                    org.atmosphere.ai.resume.RunRegistry.DEFAULT_TTL,
                    journal);
            // A run parked on a human's question is not rebuilt as one that
            // ended with the restart: its park timer or the reconcile pass
            // drives it on. That needs the application's spine installed first.
            spineInstaller.ifAvailable(DurableRunSpineInstaller::install);
            var durableRuns = org.atmosphere.ai.resume.DurableRuns.of(framework.getAtmosphereConfig());
            var rehydrated = registry.rehydrate(durableRuns::parkedInJournal);
            org.atmosphere.ai.resume.RunRegistries.install(framework.getAtmosphereConfig(), registry);
            installedRegistry = registry;
            if (journal.durable()) {
                logger.info("Crash-durable run resume enabled (journal={}, rehydrated={} run(s))",
                        journal.getClass().getSimpleName(), rehydrated);
            } else {
                logger.warn("Run resume journaling enabled but journal {} is in-memory — "
                                + "NOT crash-durable. Supply a durable RunJournal bean (or add the "
                                + "atmosphere-checkpoint dependency) for crash survival. "
                                + "(rehydrated={} run(s))",
                        journal.getClass().getSimpleName(), rehydrated);
            }
        }

        private org.atmosphere.ai.resume.RunJournal resolveBundledJournal() {
            var maxRuns = config.getMaxRuns();
            var maxEvents = config.getMaxEventsPerRun();
            var wantsSqlite = "sqlite".equalsIgnoreCase(config.getJournal());
            var sqlitePresent = org.springframework.util.ClassUtils.isPresent(
                    "org.atmosphere.checkpoint.SqliteRunJournal", getClass().getClassLoader());
            if (wantsSqlite && sqlitePresent) {
                var path = config.getPath().replace(
                        "${java.io.tmpdir}", System.getProperty("java.io.tmpdir"));
                try {
                    return SqliteRunJournalFactory.create(path, maxRuns, maxEvents);
                } catch (RuntimeException e) {
                    logger.error("Failed to open the SQLite run journal at {} — falling back to the "
                            + "in-memory journal (NOT crash-durable)", path, e);
                    return new org.atmosphere.ai.resume.InMemoryRunJournal(maxRuns, maxEvents);
                }
            }
            if (wantsSqlite) {
                logger.warn("atmosphere.ai.resume.journal=sqlite but the atmosphere-checkpoint module is "
                        + "not on the classpath — using the in-memory journal (NOT crash-durable). Add the "
                        + "atmosphere-checkpoint dependency for crash survival.");
            }
            return new org.atmosphere.ai.resume.InMemoryRunJournal(maxRuns, maxEvents);
        }

        @Override
        public void destroy() {
            if (installedRegistry != null) {
                org.atmosphere.ai.resume.RunRegistries.uninstall(framework.getAtmosphereConfig(), installedRegistry);
            }
            if (ownedJournal instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception e) {
                    logger.debug("Error closing the run-resume journal on shutdown", e);
                }
            }
        }

        /** Exposed so tests can assert the resolved journal. */
        org.atmosphere.ai.resume.RunJournal journal() {
            return ownedJournal != null ? ownedJournal : journalProvider.getIfAvailable();
        }
    }

    /**
     * Mounts the framework's voice-mode endpoint
     * ({@link org.atmosphere.ai.voice.VoiceEndpointHandler}) when
     * {@code atmosphere.ai.voice.enabled=true} — the production driver of
     * the speech-to-speech loop (registre#25). The provider is resolved per
     * connect through the {@code RealtimeVoiceProvider} ServiceLoader SPI;
     * without a registered provider the loopback echoes audio, which makes
     * the missing provider obvious rather than silent. Off by default —
     * opening realtime provider sessions is the operator's explicit opt-in
     * (Correctness Invariant #6).
     */
    @Bean
    @ConditionalOnProperty(name = "atmosphere.ai.voice.enabled", havingValue = "true")
    public org.springframework.context.SmartLifecycle atmosphereVoiceEndpointLifecycle(
            org.atmosphere.cpr.AtmosphereFramework framework,
            org.springframework.core.env.Environment env) {
        var path = env.getProperty("atmosphere.ai.voice.path", "/atmosphere/voice");
        var voiceConfig = new org.atmosphere.ai.voice.VoiceSessionConfig(
                env.getProperty("atmosphere.ai.voice.model", ""),
                env.getProperty("atmosphere.ai.voice.voice", ""),
                env.getProperty("atmosphere.ai.voice.system-prompt", ""),
                env.getProperty("atmosphere.ai.voice.input-mime", ""),
                env.getProperty("atmosphere.ai.voice.output-mime", ""));
        return new org.springframework.context.SmartLifecycle() {
            private volatile boolean running;
            private org.atmosphere.ai.voice.VoiceEndpointHandler handler;

            @Override
            public void start() {
                if (running) {
                    return;
                }
                handler = new org.atmosphere.ai.voice.VoiceEndpointHandler(voiceConfig);
                java.util.List<org.atmosphere.cpr.AtmosphereInterceptor> interceptors =
                        new java.util.LinkedList<>();
                org.atmosphere.annotation.AnnotationUtil
                        .defaultManagedServiceInterceptors(framework, interceptors);
                framework.addAtmosphereHandler(path, handler, interceptors);
                running = true;
                logger.info("Voice endpoint mounted at {} (provider resolved per connect)", path);
            }

            @Override
            public void stop() {
                running = false;
                framework.removeAtmosphereHandler(path);
                if (handler != null) {
                    handler.destroy();
                }
            }

            @Override
            public boolean isRunning() {
                return running;
            }

            @Override
            public int getPhase() {
                return Integer.MAX_VALUE - 2;
            }
        };
    }

    /**
     * Installs the durable-execution spine on startup when
     * {@code atmosphere.durable-runs.enabled=true}, or when the property is
     * unset and the harness preset
     * ({@code atmosphere.ai.harness.enabled=true}) implies it — see
     * {@link OnDurableRunsEnabled}. Off by default — turning it on is the
     * operator's explicit opt-in (Correctness Invariant #6). The journal is
     * resolved as: a user-supplied {@link org.atmosphere.ai.resume.EffectJournal}
     * bean, else, with {@code atmosphere.durable-runs.journal=postgres}, the
     * PostgreSQL journal of {@code atmosphere-checkpoint-postgres} over the
     * application's {@code DataSource} bean, shared by every node of the
     * application (a missing module or {@code DataSource}, or a journal that
     * fails to open, fails startup), else the bundled crash-durable SQLite store
     * when the optional {@code atmosphere-checkpoint} module is present, else the
     * in-memory journal with a NOT-crash-durable warning (Correctness Invariant
     * #5). The bundled SQLite and PostgreSQL journals encrypt their payloads with
     * a user {@code CheckpointCipher} bean, else with
     * {@code atmosphere.durable-runs.encryption-key}, else store them in clear
     * with a startup WARN; a malformed key, or several cipher beans without a
     * primary, fail startup. The spine is
     * uninstalled and a journal this installer created is closed on shutdown
     * (Ownership, Correctness Invariant #1).
     */
    @Bean
    @ConditionalOnMissingBean(DurableRunSpineInstaller.class)
    @org.springframework.context.annotation.Conditional(OnDurableRunsEnabled.class)
    public DurableRunSpineInstaller atmosphereDurableRunSpineInstaller(
            AtmosphereProperties properties,
            org.springframework.beans.factory.ObjectProvider<org.atmosphere.ai.resume.EffectJournal>
                    journalProvider,
            AtmosphereFramework framework,
            org.springframework.beans.factory.BeanFactory beanFactory) {
        // The bound on the runs parked on a human's question; the engine's
        // default (256) when unset, 0 turns parking off for new questions.
        var maxParkedRuns = properties.getAi().getHuman().getMaxParkedRuns();
        if (maxParkedRuns != null) {
            framework.addInitParameter(org.atmosphere.ai.resume.ParkedRuns.MAX_PARKED_RUNS_PROPERTY,
                    String.valueOf(maxParkedRuns));
        }
        return new DurableRunSpineInstaller(properties.getDurableRuns(), journalProvider, framework,
                beanFactory);
    }

    /**
     * Durable-runs gate honouring the harness implication: matches on an
     * explicit {@code atmosphere.durable-runs.enabled=true}; when that property
     * is unset, {@code atmosphere.ai.harness.enabled=true} implies it. An
     * explicit {@code false} always wins, so the operator opt-out survives the
     * preset (same semantics as {@code @ConditionalOnProperty} plus the
     * implication). The unset harness default and the {@code false} kill
     * switch imply nothing.
     */
    static final class OnDurableRunsEnabled
            extends org.springframework.boot.autoconfigure.condition.SpringBootCondition {

        @Override
        public org.springframework.boot.autoconfigure.condition.ConditionOutcome getMatchOutcome(
                org.springframework.context.annotation.ConditionContext context,
                org.springframework.core.type.AnnotatedTypeMetadata metadata) {
            var env = context.getEnvironment();
            var explicit = env.getProperty("atmosphere.durable-runs.enabled");
            if (explicit != null) {
                return "true".equalsIgnoreCase(explicit)
                        ? org.springframework.boot.autoconfigure.condition.ConditionOutcome
                                .match("atmosphere.durable-runs.enabled=true")
                        : org.springframework.boot.autoconfigure.condition.ConditionOutcome
                                .noMatch("atmosphere.durable-runs.enabled=" + explicit);
            }
            if ("true".equalsIgnoreCase(env.getProperty("atmosphere.ai.harness.enabled"))) {
                return org.springframework.boot.autoconfigure.condition.ConditionOutcome.match(
                        "atmosphere.ai.harness.enabled=true implies durable runs "
                                + "(atmosphere.durable-runs.enabled unset)");
            }
            return org.springframework.boot.autoconfigure.condition.ConditionOutcome.noMatch(
                    "neither atmosphere.durable-runs.enabled nor the harness preset is set");
        }
    }

    /** Builds the journal, installs the spine, and tears both down symmetrically. */
    static final class DurableRunSpineInstaller
            implements org.springframework.beans.factory.SmartInitializingSingleton,
                       org.springframework.beans.factory.DisposableBean,
                       org.springframework.beans.factory.BeanNameAware {

        /** The values of {@code atmosphere.durable-runs.journal}, compared ignoring case. */
        static final java.util.Set<String> JOURNALS = java.util.Set.of("sqlite", "postgres", "memory");

        // This installer's bean name: the DataSource of journal=postgres is made
        // to outlive it, so destroy() still reaches the database.
        private String beanName;

        private final AtmosphereProperties.DurableRunsProperties config;
        private final org.springframework.beans.factory.ObjectProvider<
                org.atmosphere.ai.resume.EffectJournal> journalProvider;
        // Non-null only when this installer created the journal — so destroy()
        // closes a journal we own but never a user-supplied bean (Invariant #1).
        private org.atmosphere.ai.resume.EffectJournal ownedJournal;
        // Set when the bundled SQLite or PostgreSQL journal opened: the path the
        // durable timers' SQLite store is put beside (<path>.timers), for the
        // approval-expiry backstop (registre#26) and the park timers.
        private String timersBasePath;
        // The timer service + store the expiry factory created; closed on
        // shutdown (Invariant #1).
        private DurableApprovalExpiryFactory.Handle expiryHandle;
        // The park timers this installer installed on the application's
        // durable runs: uninstalled on shutdown before their service closes.
        private org.atmosphere.ai.resume.ParkTimers installedParkTimers;
        // install() runs once, whichever of this bean and the run registry's
        // installer reaches it first.
        private final java.util.concurrent.atomic.AtomicBoolean installed =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean destroyed =
                new java.util.concurrent.atomic.AtomicBoolean();
        // The application the spine is installed on, and the spine this
        // installer put there: shutdown removes that one only.
        private final AtmosphereFramework framework;
        private org.atmosphere.ai.resume.DurableRunSpine installedSpine;
        // Where the bundled journal's factory looks up a user CheckpointCipher
        // bean; typed as BeanFactory so this class never names a checkpoint type.
        private final org.springframework.beans.factory.BeanFactory beanFactory;

        DurableRunSpineInstaller(AtmosphereProperties.DurableRunsProperties config,
                                 org.springframework.beans.factory.ObjectProvider<
                                         org.atmosphere.ai.resume.EffectJournal> journalProvider,
                                 AtmosphereFramework framework,
                                 org.springframework.beans.factory.BeanFactory beanFactory) {
            this.config = config;
            this.journalProvider = journalProvider;
            this.framework = framework;
            this.beanFactory = beanFactory;
        }

        @Override
        public void setBeanName(String name) {
            this.beanName = name;
        }

        @Override
        public void afterSingletonsInstantiated() {
            install();
        }

        /**
         * Builds the journal and installs the spine, and the park timers beside
         * the bundled SQLite journal, on the application; once, whoever calls it
         * first (the run registry's installer needs the spine before it rehydrates).
         */
        void install() {
            if (!installed.compareAndSet(false, true)) {
                return;
            }
            var userJournal = journalProvider.getIfAvailable();
            org.atmosphere.ai.resume.EffectJournal journal;
            if (userJournal != null) {
                journal = userJournal;
                if (hasEncryptionKey()) {
                    logger.warn("atmosphere.durable-runs.encryption-key is set but the application supplies "
                            + "its own EffectJournal bean, which this key does not configure");
                }
            } else {
                journal = resolveBundledJournal();
                ownedJournal = journal;
            }
            var spineConfig = new org.atmosphere.ai.resume.DurableRunConfig(
                    true, config.getLeaseTtl(), config.isRetainOnSuccess());
            var owner = "atmosphere-" + java.util.UUID.randomUUID();
            if (timersBasePath != null) {
                // Restart-surviving approval expiry (registre#26): durable
                // timers beside the crash-durable journal auto-fail approvals
                // whose deadline passed while the process was down. The same
                // timers wake the runs parked on a human's question.
                try {
                    expiryHandle = DurableApprovalExpiryFactory.start(timersBasePath, journal);
                    logger.info("Durable approval-expiry backstop armed (timers={}.timers)",
                            timersBasePath);
                } catch (RuntimeException e) {
                    logger.warn("Durable timers could not start ({}); approvals expire only via the live "
                            + "await deadline and no run parks on a human's question", e.toString());
                }
            }
            // The spine, and the approval expiry its runs arm, belong to this
            // application only (Invariant #1).
            installedSpine = new org.atmosphere.ai.resume.DurableRunSpine(journal, spineConfig, owner,
                    expiryHandle != null ? expiryHandle.expiry() : null);
            var durableRuns = org.atmosphere.ai.resume.DurableRuns.of(framework.getAtmosphereConfig());
            durableRuns.install(installedSpine);
            if (expiryHandle != null) {
                // Only beside the bundled SQLite or PostgreSQL journal, whose
                // timers started: a run whose question outlives its turn parks
                // instead of holding a thread (atmosphere.ai.human.max-parked-runs=0
                // turns it off).
                durableRuns.installParkTimers(expiryHandle.parkTimers());
                installedParkTimers = expiryHandle.parkTimers();
                logger.info("Durable runs park on a human's question that outlives its turn "
                        + "(timers={}.timers; atmosphere.ai.human.max-parked-runs bounds them, 0 turns "
                        + "parking off)", timersBasePath);
            }
            if (journal.durable()) {
                logger.info("Durable agent runs enabled (journal={}, crash-durable, retainOnSuccess={})",
                        journal.name(), config.isRetainOnSuccess());
            } else {
                logger.warn("Durable agent runs enabled but journal '{}' is in-memory — NOT crash-durable. "
                        + "Add the atmosphere-checkpoint dependency (journal=sqlite) for crash survival "
                        + "(Correctness Invariant #5).", journal.name());
            }
        }

        private org.atmosphere.ai.resume.EffectJournal resolveBundledJournal() {
            var maxRuns = config.getMaxRuns();
            var maxEffects = config.getMaxEffectsPerRun();
            var journalName = config.getJournal();
            if (journalName == null || !JOURNALS.contains(journalName.toLowerCase(java.util.Locale.ROOT))) {
                // A mistyped backend must not run the application on the
                // in-memory journal, which survives nothing.
                throw new IllegalStateException("atmosphere.durable-runs.journal=" + journalName
                        + " is not a journal backend: use sqlite, postgres or memory");
            }
            if ("postgres".equalsIgnoreCase(journalName)) {
                return resolvePostgresJournal(maxRuns, maxEffects);
            }
            var wantsSqlite = "sqlite".equalsIgnoreCase(config.getJournal());
            var sqlitePresent = org.springframework.util.ClassUtils.isPresent(
                    "org.atmosphere.checkpoint.SqliteEffectJournal", getClass().getClassLoader());
            if (wantsSqlite && sqlitePresent) {
                var path = config.getPath().replace(
                        "${java.io.tmpdir}", System.getProperty("java.io.tmpdir"));
                // A malformed key, an ambiguous or failing CheckpointCipher bean
                // fail startup here, outside the fallback below: they must never
                // degrade to an in-memory or plaintext journal.
                requireWellFormedEncryptionKey();
                var cipher = SqliteEffectJournalFactory.resolveCipher(config.getEncryptionKey(), beanFactory);
                try {
                    var journal = SqliteEffectJournalFactory.create(path, maxRuns, maxEffects, cipher);
                    timersBasePath = path;
                    return journal;
                } catch (RuntimeException e) {
                    if (SqliteEffectJournalFactory.isCipherRequired(e)) {
                        // The file holds encrypted payloads and no cipher is
                        // configured: falling back would drop its recorded runs.
                        throw e;
                    }
                    logger.error("Failed to open the SQLite effect journal at {} — falling back to the "
                            + "in-memory journal (NOT crash-durable)", path, e);
                    return new org.atmosphere.ai.resume.InMemoryEffectJournal(maxRuns, maxEffects);
                }
            }
            if (wantsSqlite) {
                logger.warn("atmosphere.durable-runs.journal=sqlite but the atmosphere-checkpoint module is "
                        + "not on the classpath — using the in-memory journal (NOT crash-durable). Add the "
                        + "atmosphere-checkpoint dependency for crash survival.");
            }
            if (hasEncryptionKey()) {
                logger.warn("atmosphere.durable-runs.encryption-key is set but the journal is in-memory; "
                        + "the key applies to the bundled SQLite and PostgreSQL journals only");
            }
            return new org.atmosphere.ai.resume.InMemoryEffectJournal(maxRuns, maxEffects);
        }

        /**
         * The PostgreSQL journal over the application's {@code DataSource}
         * bean, encrypted as the SQLite journal is. Never falls back: a node of
         * a cluster quietly keeping its runs in memory, or in a file of its
         * own, would break the runs the other nodes share, so a missing module
         * or {@code DataSource}, or a journal that fails to open, fails startup.
         * The journal does not own the {@code DataSource} and never closes it;
         * the durable timers of this node live beside
         * {@code atmosphere.durable-runs.path}.
         */
        private org.atmosphere.ai.resume.EffectJournal resolvePostgresJournal(int maxRuns, int maxEffects) {
            var classLoader = getClass().getClassLoader();
            if (!org.springframework.util.ClassUtils.isPresent(
                    "org.atmosphere.checkpoint.postgres.PostgresEffectJournal", classLoader)) {
                throw new IllegalStateException("atmosphere.durable-runs.journal=postgres but the "
                        + "atmosphere-checkpoint-postgres module is not on the classpath: add it, with a JDBC "
                        + "driver and a DataSource, or choose journal=sqlite");
            }
            var dataSource = beanFactory != null
                    ? beanFactory.getBeanProvider(javax.sql.DataSource.class).getIfAvailable()
                    : null;
            if (dataSource == null) {
                throw new IllegalStateException("atmosphere.durable-runs.journal=postgres but the application "
                        + "has no DataSource bean: configure one (spring.datasource.*) for the database the nodes "
                        + "share");
            }
            outlivedBy(dataSource);
            requireWellFormedEncryptionKey();
            var cipher = SqliteEffectJournalFactory.resolveCipher(config.getEncryptionKey(), beanFactory);
            var journal = PostgresEffectJournalFactory.create(dataSource, maxRuns, maxEffects, cipher);
            timersBasePath = config.getPath().replace(
                    "${java.io.tmpdir}", System.getProperty("java.io.tmpdir"));
            return journal;
        }

        /**
         * Makes the {@code DataSource} bean the journal uses outlive this
         * installer: Spring destroys this installer, which withdraws the
         * node's presence and lets its drives' leases go through the journal,
         * before it closes the pool. The installer reads the {@code DataSource}
         * at run time, not as a constructor argument, so without this a pool
         * created after it (a lazy one) would be destroyed first.
         */
        private void outlivedBy(javax.sql.DataSource dataSource) {
            if (beanName == null || !(beanFactory
                    instanceof org.springframework.beans.factory.config.ConfigurableListableBeanFactory factory)) {
                return;
            }
            // Only singletons already created: looking a bean up by name would
            // create a lazy or prototype DataSource, a pool nobody closes.
            for (var name : factory.getBeanNamesForType(javax.sql.DataSource.class, false, false)) {
                if (factory.containsSingleton(name) && factory.getSingleton(name) == dataSource) {
                    factory.registerDependentBean(name, beanName);
                }
            }
        }

        private boolean hasEncryptionKey() {
            var key = config.getEncryptionKey();
            return key != null && !key.isBlank();
        }

        /**
         * Rejects a key that is not base64 of 32 bytes. The message never
         * carries the value.
         */
        private void requireWellFormedEncryptionKey() {
            if (!hasEncryptionKey()) {
                return;
            }
            byte[] decoded;
            try {
                decoded = java.util.Base64.getDecoder().decode(config.getEncryptionKey().trim());
            } catch (IllegalArgumentException e) {
                // The decoder's message quotes the offending character of the
                // key, so it is not attached as the cause.
                throw new IllegalStateException(
                        "atmosphere.durable-runs.encryption-key is not valid base64");
            }
            if (decoded.length != 32) {
                throw new IllegalStateException("atmosphere.durable-runs.encryption-key must decode to "
                        + "32 bytes (an AES-256 key); it decodes to " + decoded.length);
            }
        }

        @Override
        public void destroy() {
            // Once: a second call must not close the spine or the timers again.
            if (!destroyed.compareAndSet(false, true)) {
                return;
            }
            if (installedParkTimers != null) {
                // Before the spine and the timer service go: no fire is routed
                // to this application from now on, and nothing parks.
                org.atmosphere.ai.resume.DurableRuns.of(framework.getAtmosphereConfig())
                        .uninstallParkTimers(installedParkTimers);
                installedParkTimers = null;
            }
            if (installedSpine != null) {
                org.atmosphere.ai.resume.DurableRuns.of(framework.getAtmosphereConfig()).uninstall(installedSpine);
                // A drive still blocked stops renewing its lease before the journal closes.
                installedSpine.close();
            }
            if (expiryHandle != null) {
                try {
                    expiryHandle.close();
                } catch (Exception e) {
                    logger.debug("Error closing the approval-expiry backstop on shutdown", e);
                }
            }
            if (ownedJournal instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception e) {
                    logger.debug("Error closing the durable-run effect journal on shutdown", e);
                }
            }
        }

        /** Exposed so tests can assert the resolved journal. */
        org.atmosphere.ai.resume.EffectJournal resolvedJournal() {
            return ownedJournal != null ? ownedJournal : journalProvider.getIfAvailable();
        }
    }

    /**
     * Installs the session tape on startup when
     * {@code atmosphere.ai.tape.enabled=true}. Off by default — persisting
     * every session-boundary event is the operator's explicit opt-in
     * (Correctness Invariant #6). The store is resolved as: a user-supplied
     * {@link org.atmosphere.ai.tape.TapeStore} bean, else the bundled
     * crash-durable SQLite store when the optional {@code atmosphere-checkpoint}
     * module is present, else the in-memory store with a NOT-crash-durable
     * warning (Correctness Invariant #5). The recorder is uninstalled and a
     * store this installer created is closed on shutdown (Ownership,
     * Correctness Invariant #1).
     */
    @Bean
    @ConditionalOnMissingBean(TapeInstaller.class)
    @ConditionalOnProperty(name = "atmosphere.ai.tape.enabled", havingValue = "true")
    public TapeInstaller atmosphereTapeInstaller(
            AtmosphereProperties properties,
            org.springframework.beans.factory.ObjectProvider<org.atmosphere.ai.tape.TapeStore>
                    storeProvider,
            org.springframework.beans.factory.ObjectProvider<org.atmosphere.ai.tape.TapeRedactor>
                    redactorProvider) {
        return new TapeInstaller(properties.getAi().getTape(), storeProvider, redactorProvider);
    }

    /** Builds the tape store, installs the recorder, and tears both down symmetrically. */
    static final class TapeInstaller
            implements org.springframework.beans.factory.SmartInitializingSingleton,
                       org.springframework.beans.factory.DisposableBean {

        private final AtmosphereProperties.TapeProperties config;
        private final org.springframework.beans.factory.ObjectProvider<
                org.atmosphere.ai.tape.TapeStore> storeProvider;
        private final org.springframework.beans.factory.ObjectProvider<
                org.atmosphere.ai.tape.TapeRedactor> redactorProvider;
        // Non-null only when this installer created the store — so destroy()
        // closes a store we own but never a user-supplied bean (Invariant #1).
        private org.atmosphere.ai.tape.TapeStore ownedStore;
        // Non-null only when this installer's install won the holder — a refused
        // double-install must not uninstall the other owner's recorder.
        private org.atmosphere.ai.tape.TapeRecorder recorder;

        TapeInstaller(AtmosphereProperties.TapeProperties config,
                      org.springframework.beans.factory.ObjectProvider<
                              org.atmosphere.ai.tape.TapeStore> storeProvider,
                      org.springframework.beans.factory.ObjectProvider<
                              org.atmosphere.ai.tape.TapeRedactor> redactorProvider) {
            this.config = config;
            this.storeProvider = storeProvider;
            this.redactorProvider = redactorProvider;
        }

        @Override
        public void afterSingletonsInstantiated() {
            var userStore = storeProvider.getIfAvailable();
            org.atmosphere.ai.tape.TapeStore store;
            boolean created;
            if (userStore != null) {
                store = userStore;
                created = false;
            } else {
                store = resolveBundledStore();
                created = true;
            }
            // A TapeRedactor bean opts in to capture-time masking of step
            // payloads (tool args/results, the input prompt) before they are
            // persisted; absent, the tape records verbatim as before.
            var recorderConfig = new org.atmosphere.ai.tape.TapeRecorder.Config(
                    config.getQueueCapacity(), config.getMaxTextChars(),
                    config.getIdleTimeout(), config.getTextFlushInterval(),
                    redactorProvider.getIfAvailable());
            var installed = org.atmosphere.ai.tape.TapeSupport.install(store, recorderConfig);
            if (installed.store() != store) {
                // TapeSupport refused a double-install (the @SpringBootTest
                // context-caching scenario) and returned the earlier recorder.
                // This installer owns neither that recorder nor its store, so
                // destroy() must leave both alone; the store created for the
                // refused install would leak otherwise — close it now
                // (Terminal Path Completeness, Invariant #2).
                if (created) {
                    closeQuietly(store);
                }
                return;
            }
            this.recorder = installed;
            if (created) {
                this.ownedStore = store;
            }
            if (store.durable()) {
                logger.info("Session tape enabled (store={}, crash-durable, maxRuns={}, "
                        + "maxStepsPerRun={})", store.name(), store.maxRuns(), store.maxStepsPerRun());
            } else {
                logger.warn("Session tape enabled but store '{}' is in-memory — NOT crash-durable. "
                        + "Add the atmosphere-checkpoint dependency (store=sqlite) for crash survival "
                        + "(Correctness Invariant #5).", store.name());
            }
        }

        private org.atmosphere.ai.tape.TapeStore resolveBundledStore() {
            var maxRuns = config.getMaxRuns();
            var maxSteps = config.getMaxStepsPerRun();
            var wantsSqlite = "sqlite".equalsIgnoreCase(config.getStore());
            var sqlitePresent = org.springframework.util.ClassUtils.isPresent(
                    "org.atmosphere.checkpoint.SqliteTapeStore", getClass().getClassLoader());
            if (wantsSqlite && sqlitePresent) {
                var path = config.getPath().replace(
                        "${java.io.tmpdir}", System.getProperty("java.io.tmpdir"));
                try {
                    return SqliteTapeStoreFactory.create(path, maxRuns, maxSteps);
                } catch (RuntimeException e) {
                    logger.error("Failed to open the SQLite tape store at {} — falling back to the "
                            + "in-memory store (NOT crash-durable)", path, e);
                    return new org.atmosphere.ai.tape.InMemoryTapeStore(maxRuns, maxSteps);
                }
            }
            if (wantsSqlite) {
                logger.warn("atmosphere.ai.tape.store=sqlite but the atmosphere-checkpoint module is "
                        + "not on the classpath — using the in-memory store (NOT crash-durable). Add "
                        + "the atmosphere-checkpoint dependency for crash survival.");
            }
            return new org.atmosphere.ai.tape.InMemoryTapeStore(maxRuns, maxSteps);
        }

        @Override
        public void destroy() {
            if (recorder != null) {
                org.atmosphere.ai.tape.TapeSupport.uninstall(recorder);
            }
            if (ownedStore != null) {
                closeQuietly(ownedStore);
            }
        }

        private static void closeQuietly(org.atmosphere.ai.tape.TapeStore store) {
            try {
                store.close();
            } catch (Exception e) {
                logger.debug("Error closing the session-tape store on shutdown", e);
            }
        }

        /** Exposed so tests can assert the resolved store. */
        org.atmosphere.ai.tape.TapeStore resolvedStore() {
            return ownedStore != null ? ownedStore : storeProvider.getIfAvailable();
        }
    }

    /**
     * Opt-in content-based model routing. Off by default — enable with
     * {@code atmosphere.ai.routing.enabled=true}. Wraps the framework-resolved
     * {@link org.atmosphere.ai.llm.LlmClient} in a
     * {@link org.atmosphere.ai.routing.RoutingLlmClient} and installs it via
     * {@link AiConfig#installClient}, so it becomes the client every
     * {@code AgentRuntime} dispatch reads on the request critical path.
     *
     * <p>Each configured content rule routes requests whose latest user
     * message contains any of the rule's keywords (case-insensitive substring
     * match) to the rule's model. A rule reuses the resolved client by default;
     * when {@code base-url}/{@code api-key} are set it targets a dedicated
     * OpenAI-compatible endpoint instead. Requests matching no rule fall
     * through to the resolved client and the configured default model.</p>
     *
     * <p>Depends on the {@link AiConfig.LlmSettings} bean so it installs the
     * router after {@link AiConfig#configure} has resolved the base client.
     * Returns a marker bean carrying the installed router so tests and
     * diagnostics can assert the wiring; {@code DisposableBean} reinstalls the
     * un-wrapped resolved client on shutdown so the process-wide singleton does
     * not carry the router across context restarts.</p>
     *
     * <p>SCOPE: all four {@code RoutingRule} families are config-driven. Rules
     * compose into the router in the documented order
     * <strong>content → model → cost → latency</strong> (most-specific intent
     * first); {@link org.atmosphere.ai.routing.RoutingLlmClient} then evaluates
     * them first-match-wins in that order. See
     * {@code modules/ai/README.md} (§ Routing).</p>
     */
    @Bean
    @ConditionalOnMissingBean(RoutingClientInstaller.class)
    @ConditionalOnProperty(name = "atmosphere.ai.routing.enabled", havingValue = "true")
    public RoutingClientInstaller atmosphereRoutingClientInstaller(
            AiConfig.LlmSettings baseSettings, AtmosphereProperties properties,
            AiEnvironmentAttachment attachment) {
        var routing = properties.getAi().getRouting();
        var defaultModel = (routing.getDefaultModel() != null && !routing.getDefaultModel().isBlank())
                ? routing.getDefaultModel()
                : baseSettings.model();
        var builder = org.atmosphere.ai.routing.RoutingLlmClient.builder(
                baseSettings.client(), defaultModel);
        var aiEnvironment = attachment.environment();
        // Every client a rule or option builds for its own endpoint is owned
        // here: the installer shuts each down on destroy, and a failure before
        // the router is installed shuts down those built so far (Invariants #1
        // and #2).
        var ruleClients = new java.util.ArrayList<org.atmosphere.ai.llm.OpenAiCompatibleClient>();
        // Reused by ModelOptionProperties#toModelOption so cost/latency option
        // clients honor base-url/api-key (or their absence) identically to
        // content/model rules.
        java.util.function.BiFunction<String, String, org.atmosphere.ai.llm.LlmClient> resolver =
                (baseUrl, apiKey) -> resolveRuleTarget(baseUrl, apiKey, baseSettings, aiEnvironment, ruleClients);
        int ruleCount = 0;
        org.atmosphere.ai.routing.RoutingLlmClient router;
        try {
            // 1. content rules — most specific (matches on the user message body).
            for (var rule : routing.getContentRules()) {
                if (rule.getModel() == null || rule.getModel().isBlank()
                        || rule.getKeywords() == null || rule.getKeywords().isEmpty()) {
                    logger.warn("Skipping content routing rule with no model or no keywords: model={}, keywords={}",
                            rule.getModel(), rule.getKeywords());
                    continue;
                }
                var keywords = java.util.List.copyOf(rule.getKeywords());
                var target = resolveRuleTarget(rule.getBaseUrl(), rule.getApiKey(), baseSettings, aiEnvironment,
                        ruleClients);
                builder.route(org.atmosphere.ai.routing.RoutingLlmClient.RoutingRule.contentBased(
                        msg -> keywordsMatchCaseInsensitive(msg, keywords),
                        target, rule.getModel()));
                ruleCount++;
            }

            // 2. model rules — literal case-insensitive equals on request.model().
            for (var rule : routing.getModelRules()) {
                if (rule.getModelPattern() == null || rule.getModelPattern().isBlank()) {
                    logger.warn("Skipping model routing rule with blank model-pattern");
                    continue;
                }
                var pattern = rule.getModelPattern();
                var target = resolveRuleTarget(rule.getBaseUrl(), rule.getApiKey(), baseSettings, aiEnvironment,
                        ruleClients);
                builder.route(org.atmosphere.ai.routing.RoutingLlmClient.RoutingRule.modelBased(
                        m -> m != null && m.equalsIgnoreCase(pattern), target));
                ruleCount++;
            }

            // 3. cost rules — highest-capability model within the cost budget.
            for (var rule : routing.getCostRules()) {
                if (rule.getMaxCost() == null || rule.getModels() == null || rule.getModels().isEmpty()) {
                    logger.warn("Skipping cost routing rule with null max-cost or empty models: maxCost={}",
                            rule.getMaxCost());
                    continue;
                }
                var options = rule.getModels().stream()
                        .map(o -> o.toModelOption(resolver))
                        .toList();
                builder.route(org.atmosphere.ai.routing.RoutingLlmClient.RoutingRule.costBased(
                        rule.getMaxCost(), options));
                ruleCount++;
            }

            // 4. latency rules — highest-capability model within the latency budget.
            for (var rule : routing.getLatencyRules()) {
                if (rule.getMaxLatencyMs() == null || rule.getModels() == null || rule.getModels().isEmpty()) {
                    logger.warn("Skipping latency routing rule with null max-latency-ms or empty models: maxLatencyMs={}",
                            rule.getMaxLatencyMs());
                    continue;
                }
                var options = rule.getModels().stream()
                        .map(o -> o.toModelOption(resolver))
                        .toList();
                builder.route(org.atmosphere.ai.routing.RoutingLlmClient.RoutingRule.latencyBased(
                        rule.getMaxLatencyMs(), options));
                ruleCount++;
            }

            router = builder.build();
            aiEnvironment.installClient(router);
        } catch (RuntimeException e) {
            shutdownAll(ruleClients);
            throw e;
        }
        logger.info("Atmosphere AI routing enabled: wrapped resolved client in RoutingLlmClient with "
                + "{} rule(s) [content={}, model={}, cost={}, latency={}], defaultModel={}",
                ruleCount, routing.getContentRules().size(), routing.getModelRules().size(),
                routing.getCostRules().size(), routing.getLatencyRules().size(), defaultModel);
        return new RoutingClientInstaller(aiEnvironment, router, baseSettings.client(), ruleCount,
                java.util.List.copyOf(ruleClients));
    }

    /**
     * Resolve the target {@link org.atmosphere.ai.llm.LlmClient} for a routing
     * rule (or cost/latency model option). When {@code ruleBaseUrl} and/or
     * {@code ruleApiKey} are set it gets a dedicated
     * {@link org.atmosphere.ai.llm.OpenAiCompatibleClient} (falling back to the
     * resolved base URL / key for the component the rule omits); otherwise it
     * reuses the framework-resolved client so the rule only changes the model
     * name. A dedicated client takes the prompt-cache-key and logprobs modes of
     * the context's application, as the resolved client did, rather than the
     * modes the static API reads while it is built, and is added to
     * {@code built}, whose owner shuts it down.
     */
    private static org.atmosphere.ai.llm.LlmClient resolveRuleTarget(
            String ruleBaseUrl, String ruleApiKey, AiConfig.LlmSettings baseSettings,
            AiEnvironment aiEnvironment, java.util.List<org.atmosphere.ai.llm.OpenAiCompatibleClient> built) {
        var hasBaseUrl = ruleBaseUrl != null && !ruleBaseUrl.isBlank();
        var hasApiKey = ruleApiKey != null && !ruleApiKey.isBlank();
        if (!hasBaseUrl && !hasApiKey) {
            return baseSettings.client();
        }
        var clientBuilder = org.atmosphere.ai.llm.OpenAiCompatibleClient.builder()
                .baseUrl(hasBaseUrl ? ruleBaseUrl : baseSettings.baseUrl())
                .promptCacheKeyMode(aiEnvironment.resolvePromptCacheKeyMode())
                .logprobsMode(aiEnvironment.resolveLogprobsMode())
                // The application's cleartext opt-in, as the resolved client has it.
                .allowCleartextApiKey(aiEnvironment.resolveAllowCleartextApiKey());
        var key = hasApiKey ? ruleApiKey : baseSettings.apiKey();
        if (key != null && !key.isBlank()) {
            clientBuilder.apiKey(key);
        }
        var client = clientBuilder.build();
        built.add(client);
        return client;
    }

    /** Shut down the HTTP client of each rule client the routing installer built. */
    private static void shutdownAll(java.util.List<org.atmosphere.ai.llm.OpenAiCompatibleClient> clients) {
        for (var client : clients) {
            client.shutdown();
        }
    }

    /**
     * Case-insensitive substring match: {@code true} if {@code message}
     * contains any of {@code keywords}. A {@code null}/empty message matches
     * nothing.
     */
    private static boolean keywordsMatchCaseInsensitive(String message, java.util.List<String> keywords) {
        if (message == null || message.isEmpty()) {
            return false;
        }
        var lower = message.toLowerCase(java.util.Locale.ROOT);
        for (var kw : keywords) {
            if (kw != null && !kw.isEmpty()
                    && lower.contains(kw.toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Marker bean recording the installed {@link org.atmosphere.ai.routing.RoutingLlmClient}
     * and the un-wrapped resolved client it decorates. Restores the resolved
     * client into the application's {@link AiEnvironment} on shutdown
     * (Correctness Invariant #1 — every install has a symmetric uninstall), and
     * shuts down the clients it built for rules with their own endpoint, which
     * nothing else owns: the environment shuts down only the client it built.
     */
    static final class RoutingClientInstaller
            implements org.springframework.beans.factory.DisposableBean {

        private final AiEnvironment aiEnvironment;
        private final org.atmosphere.ai.routing.RoutingLlmClient router;
        private final org.atmosphere.ai.llm.LlmClient resolvedClient;
        private final int ruleCount;
        private final java.util.List<org.atmosphere.ai.llm.OpenAiCompatibleClient> ruleClients;

        RoutingClientInstaller(AiEnvironment aiEnvironment,
                org.atmosphere.ai.routing.RoutingLlmClient router,
                org.atmosphere.ai.llm.LlmClient resolvedClient, int ruleCount,
                java.util.List<org.atmosphere.ai.llm.OpenAiCompatibleClient> ruleClients) {
            this.aiEnvironment = aiEnvironment;
            this.router = router;
            this.resolvedClient = resolvedClient;
            this.ruleCount = ruleCount;
            this.ruleClients = ruleClients;
        }

        @Override
        public void destroy() {
            // Only restore if our router is still the installed client — a
            // later install (another decorator) takes precedence and must not
            // be clobbered on our shutdown. The rule clients are ours whatever
            // the environment's state, so they are shut down on every path.
            try {
                if (aiEnvironment.isClosed()) {
                    return;
                }
                var current = aiEnvironment.settings();
                if (current != null && current.client() == router) {
                    aiEnvironment.installClient(resolvedClient);
                    logger.info("Restored un-wrapped resolved client on routing installer shutdown");
                }
            } finally {
                shutdownAll(ruleClients);
            }
        }

        /** Exposed so tests can assert the installed router. */
        org.atmosphere.ai.routing.RoutingLlmClient router() {
            return router;
        }

        /** Exposed so tests can assert the rule count. */
        int ruleCount() {
            return ruleCount;
        }

        /** Exposed so tests can assert the clients built for rules with their own endpoint. */
        java.util.List<org.atmosphere.ai.llm.OpenAiCompatibleClient> ruleClients() {
            return ruleClients;
        }
    }

    @Bean
    ApplicationListener<WebServerInitializedEvent> atmosphereAiConsoleLog() {
        return event -> {
            int port = event.getWebServer().getPort();
            logger.info("Atmosphere AI console available at http://localhost:{}/atmosphere/console/", port);
        };
    }

    private String resolveApiKey(AtmosphereProperties.AiProperties aiProps) {
        if (aiProps.getApiKey() != null && !aiProps.getApiKey().isBlank()) {
            return aiProps.getApiKey();
        }
        // Fall back to environment variables
        var envKey = env("LLM_API_KEY");
        if (envKey != null) {
            return envKey;
        }
        envKey = env("OPENAI_API_KEY");
        if (envKey != null) {
            return envKey;
        }
        envKey = env("GEMINI_API_KEY");
        if (envKey != null) {
            return envKey;
        }
        return null;
    }

    private static String env(String key) {
        var val = System.getenv(key);
        return (val != null && !val.isBlank()) ? val : null;
    }

    /**
     * Stream-level PII scrubber — the response-path complement to the
     * guardrail. Unlike the guardrail (which can only early-terminate
     * after tokens have flushed), this filter rewrites each text frame
     * in-flight inside the broadcaster chain before any byte reaches
     * the client. Atmosphere owns the broadcaster; no other AI
     * framework can do per-token redaction without controlling the
     * transport.
     *
     * <p>Registered under the same property as the guardrail
     * ({@code atmosphere.ai.guardrails.pii.enabled=true}) so operators
     * opt into the full PII story with one flag. Default replacement
     * text is {@code [REDACTED]}; override via
     * {@code atmosphere.ai.guardrails.pii.replacement}.</p>
     */
    @Bean
    @ConditionalOnMissingBean(name = "atmospherePiiStreamFilter")
    @ConditionalOnProperty(name = "atmosphere.ai.guardrails.pii.enabled", havingValue = "true")
    public PiiRedactionFilter atmospherePiiStreamFilter(
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.guardrails.pii.replacement:[REDACTED]}") String replacement) {
        logger.info("PiiRedactionFilter registered (BroadcasterFilter, replacement={})",
                replacement);
        return new PiiRedactionFilter(replacement);
    }

    /**
     * Installs every {@link org.atmosphere.ai.filter.AiStreamBroadcastFilter}
     * bean (PII, or user-defined) on every broadcaster created by the
     * framework — present and future. Subscribes to
     * {@link BroadcasterListener#onPostCreate} so late-attached
     * broadcasters also pick up the filter without the app re-binding.
     *
     * <p>This is the response-path delivery of the guardrail promise —
     * rewriting tokens in-flight, not terminating after the fact.</p>
     *
     * <p>Implements {@link org.springframework.beans.factory.DisposableBean}
     * so Spring calls {@code destroy()} on context shutdown and the listener
     * is removed from the factory (Correctness Invariant #1 — every
     * registration has an explicit uninstall). Without this, test
     * harnesses and embedded redeploys accumulate stale installer
     * listeners on the same factory.</p>
     */
    @Bean
    @ConditionalOnBean(org.atmosphere.ai.filter.AiStreamBroadcastFilter.class)
    public AiStreamFilterInstaller atmosphereAiStreamFilterInstaller(
            AtmosphereFramework framework,
            java.util.List<org.atmosphere.ai.filter.AiStreamBroadcastFilter> filters) {
        return new AiStreamFilterInstaller(framework, filters);
    }

    /**
     * Installs AI stream filters and keeps a handle on both the factory and
     * the listener so the registration can be undone on shutdown.
     */
    static final class AiStreamFilterInstaller
            implements org.springframework.beans.factory.SmartInitializingSingleton,
                       org.springframework.beans.factory.DisposableBean {

        private final AtmosphereFramework framework;
        private final java.util.List<org.atmosphere.ai.filter.AiStreamBroadcastFilter> filters;
        private volatile org.atmosphere.cpr.BroadcasterFactory factoryRef;
        private volatile BroadcasterListener listenerRef;

        AiStreamFilterInstaller(AtmosphereFramework framework,
                java.util.List<org.atmosphere.ai.filter.AiStreamBroadcastFilter> filters) {
            this.framework = framework;
            this.filters = filters;
        }

        @Override
        public void afterSingletonsInstantiated() {
            framework.getAtmosphereConfig().startupHook(f -> {
                var factory = f.getBroadcasterFactory();
                if (factory == null) {
                    logger.warn("BroadcasterFactory not available — cannot install "
                            + "{} stream filter(s) on AI broadcasters", filters.size());
                    return;
                }
                factory.lookupAll().forEach(b -> applyFilters(b, filters));
                var listener = new BroadcasterListener() {
                    @Override public void onPostCreate(Broadcaster b) { applyFilters(b, filters); }
                    @Override public void onComplete(Broadcaster b) { }
                    @Override public void onPreDestroy(Broadcaster b) { }
                    @Override public void onAddAtmosphereResource(Broadcaster b,
                            org.atmosphere.cpr.AtmosphereResource r) { }
                    @Override public void onRemoveAtmosphereResource(Broadcaster b,
                            org.atmosphere.cpr.AtmosphereResource r) { }
                    @Override public void onMessage(Broadcaster b,
                            org.atmosphere.cpr.Deliver d) { }
                };
                factory.addBroadcasterListener(listener);
                this.factoryRef = factory;
                this.listenerRef = listener;
                logger.info("Installed {} AiStreamBroadcastFilter(s) on every broadcaster "
                        + "(present + future)", filters.size());
            });
        }

        @Override
        public void destroy() {
            var factory = factoryRef;
            var listener = listenerRef;
            if (factory != null && listener != null) {
                factory.removeBroadcasterListener(listener);
                logger.info("Removed AiStreamBroadcastFilter installer listener from factory");
            }
            factoryRef = null;
            listenerRef = null;
        }
    }

    private static void applyFilters(Broadcaster b,
            java.util.List<org.atmosphere.ai.filter.AiStreamBroadcastFilter> filters) {
        for (var f : filters) {
            if (!b.getBroadcasterConfig().filters().contains(f)) {
                b.getBroadcasterConfig().addFilter(f);
            }
        }
    }

    /**
     * Bridges the application's {@link org.atmosphere.ai.memory.LongTermMemory}
     * bean (if any) into the framework property bag so the harness preset's
     * store resolution ({@code LongTermMemories.resolve}) prefers it over
     * ServiceLoader providers and the in-memory fallback. Mirrors the
     * {@code CoordinationJournal} bridge: the bean-graph dependency on both the
     * framework and the store guarantees the property write happens before the
     * embedded servlet container starts and triggers annotation scanning.
     * Lifecycle stays Spring-owned — the framework never closes the store.
     */
    @Bean
    @ConditionalOnBean(org.atmosphere.ai.memory.LongTermMemory.class)
    @ConditionalOnMissingBean(LongTermMemoryBridge.class)
    public LongTermMemoryBridge atmosphereLongTermMemoryBridge(
            AtmosphereFramework framework, org.atmosphere.ai.memory.LongTermMemory store) {
        framework.getAtmosphereConfig().properties()
                .put(org.atmosphere.ai.memory.LongTermMemories.STORE_PROPERTY, store);
        logger.info("Bridged Spring LongTermMemory bean {} into the harness "
                + "preset store resolution (lifecycle: Spring-owned)",
                store.getClass().getName());
        return new LongTermMemoryBridge(store);
    }

    /**
     * Marker bean recording that a Spring-managed long-term-memory store has
     * been bridged into the preset's resolution chain.
     *
     * @param store the Spring-managed store that was bridged
     */
    public record LongTermMemoryBridge(org.atmosphere.ai.memory.LongTermMemory store) {
    }

    /**
     * Wires the <em>durable</em> governance-feedback path when
     * {@code atmosphere.ai.governance.memory.enabled=true} (opt-in; off by default). Persists
     * deny/prefer decisions to the application's {@link org.atmosphere.ai.memory.LongTermMemory}
     * — provenance-tagged via {@code GovernanceMemorySink} — and publishes a
     * {@code GovernanceProvenanceMemory} the {@code GovernanceFeedbackInterceptor} recalls
     * across sessions and restarts. Off keeps the always-on ephemeral (ring-buffer-only) loop.
     *
     * <p>Delegates to the shared, one-shot {@code GovernanceMemoryInstaller} — the same wiring
     * the framework-agnostic {@code AiEndpointProcessor} uses on Quarkus / bare-JVM (Correctness
     * Invariant #7, mode parity). Uses the application's {@code LongTermMemory} bean when present,
     * else the resolved fallback store (logged so a non-persistent fallback is visible —
     * Invariant #5). Self-sufficient: the installer installs the decision log if nothing else
     * has. Lifecycle stays Spring-owned: the sink never closes the store (Invariant #1).</p>
     */
    @Bean
    @ConditionalOnProperty(prefix = "atmosphere.ai.governance.memory", name = "enabled",
            havingValue = "true")
    public GovernanceMemoryWiring atmosphereGovernanceMemoryWiring(
            AtmosphereFramework framework,
            AtmosphereProperties properties,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.ai.governance.decision-log.capacity:500}") int decisionLogCapacity,
            org.springframework.beans.factory.ObjectProvider<
                    org.atmosphere.ai.memory.LongTermMemory> storeProvider) {
        var props = properties.getAi().getGovernance().getMemory();
        var cfg = new org.atmosphere.ai.governance.memory.GovernanceMemoryConfig(
                props.isEnabled(),
                props.getTtlSeconds() > 0 ? java.time.Duration.ofSeconds(props.getTtlSeconds()) : null,
                props.getConfidence(), props.getMinConfidence());
        var store = storeProvider.getIfAvailable();
        if (store == null) {
            store = org.atmosphere.ai.memory.LongTermMemories.resolve(framework);
            logger.info("atmosphere.ai.governance.memory.enabled=true with no LongTermMemory bean "
                    + "— using resolved fallback store {} (not durable across restart unless a "
                    + "persistent provider is on the classpath)", store.getClass().getName());
        }
        var active = org.atmosphere.ai.governance.memory.GovernanceMemoryInstaller.install(
                framework, cfg, store, decisionLogCapacity);
        return new GovernanceMemoryWiring(active);
    }

    /**
     * Marker bean recording whether durable governance recall was activated (the sink +
     * provenance store were installed for this framework).
     *
     * @param active true when the durable path is live
     */
    public record GovernanceMemoryWiring(boolean active) {
    }

    /**
     * Turns per-turn lineage on: installs a {@link org.atmosphere.ai.lineage.LineageRecorder}
     * into the process-wide {@link org.atmosphere.ai.lineage.LineageRecorderHolder}
     * so {@code DispatchDecorators} records one
     * {@link org.atmosphere.ai.lineage.LineageEntry} per turn on both dispatch
     * paths, carrying the {@code ai.agent.*} fingerprint of the agent
     * configuration that ran it. A user {@code LineageRecorder} bean wins
     * (a persistent sink); otherwise a bounded
     * {@link org.atmosphere.ai.lineage.InMemoryLineageRecorder} of
     * {@code atmosphere.ai.lineage.capacity} entries (default
     * {@value org.atmosphere.ai.lineage.InMemoryLineageRecorder#DEFAULT_CAPACITY})
     * that blanks prompt and tool-result text unless
     * {@code atmosphere.ai.lineage.capture-content=true}. Disable with
     * {@code atmosphere.ai.lineage.enabled=false}.
     */
    @Bean
    @ConditionalOnMissingBean(LineageRecorderInstaller.class)
    @ConditionalOnProperty(name = "atmosphere.ai.lineage.enabled", matchIfMissing = true)
    public LineageRecorderInstaller atmosphereLineageRecorderInstaller(
            org.springframework.beans.factory.ObjectProvider<org.atmosphere.ai.lineage.LineageRecorder>
                    userRecorder,
            org.springframework.core.env.Environment env) {
        var user = userRecorder.getIfAvailable();
        if (user != null) {
            return new LineageRecorderInstaller(user, "user-bean");
        }
        var capacity = env.getProperty("atmosphere.ai.lineage.capacity", Integer.class,
                org.atmosphere.ai.lineage.InMemoryLineageRecorder.DEFAULT_CAPACITY);
        var captureContent = env.getProperty("atmosphere.ai.lineage.capture-content",
                Boolean.class, false);
        return new LineageRecorderInstaller(
                new org.atmosphere.ai.lineage.InMemoryLineageRecorder(capacity, captureContent),
                "in-memory");
    }

    /**
     * Installs the lineage recorder at startup, only when none is installed
     * yet, and takes it back out on shutdown only when it is still the
     * installed one (Ownership, Correctness Invariant #1).
     */
    public static final class LineageRecorderInstaller
            implements org.springframework.beans.factory.SmartInitializingSingleton,
                       org.springframework.beans.factory.DisposableBean {

        private final org.atmosphere.ai.lineage.LineageRecorder recorder;
        private final String source;
        private volatile boolean installed;

        LineageRecorderInstaller(org.atmosphere.ai.lineage.LineageRecorder recorder, String source) {
            this.recorder = recorder;
            this.source = source;
        }

        @Override
        public void afterSingletonsInstantiated() {
            installed = org.atmosphere.ai.lineage.LineageRecorderHolder.installIfAbsent(recorder);
            if (!installed) {
                logger.info("Lineage: a recorder is already installed ({}); keeping it",
                        org.atmosphere.ai.lineage.LineageRecorderHolder.get().getClass().getName());
            } else if (recorder instanceof org.atmosphere.ai.lineage.InMemoryLineageRecorder buffer) {
                if (buffer.captureContent()) {
                    logger.warn("Lineage records prompt and tool-result text "
                            + "(atmosphere.ai.lineage.capture-content=true, capacity={})",
                            buffer.capacity());
                } else {
                    logger.info("Lineage on: in-memory, capacity={}, prompt and tool-result "
                            + "text not kept", buffer.capacity());
                }
            } else {
                logger.info("Lineage on ({}): {}", source, recorder.getClass().getName());
            }
        }

        @Override
        public void destroy() {
            if (installed) {
                org.atmosphere.ai.lineage.LineageRecorderHolder.resetIf(recorder);
                installed = false;
            }
        }

        /** Exposed so tests can assert which recorder was chosen. */
        public org.atmosphere.ai.lineage.LineageRecorder recorder() {
            return recorder;
        }

        /** Exposed so tests can assert which path fired. */
        public String source() {
            return source;
        }
    }
}
