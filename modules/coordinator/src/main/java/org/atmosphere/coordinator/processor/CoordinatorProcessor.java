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
package org.atmosphere.coordinator.processor;

import org.atmosphere.agent.ClasspathDetector;
import org.atmosphere.agent.annotation.Agent;
import org.atmosphere.agent.annotation.ProtocolSurface;
import org.atmosphere.agent.command.CommandRegistry;
import org.atmosphere.agent.command.CommandRouter;
import org.atmosphere.agent.processor.AgentHandler;
import org.atmosphere.agent.skill.ScopePolicyResolver;
import org.atmosphere.agent.skill.SkillFileParser;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiConversationMemory;
import org.atmosphere.ai.AiMetrics;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.CompactionConfig;
import org.atmosphere.ai.ConversationPersistence;
import org.atmosphere.ai.InMemoryConversationMemory;
import org.atmosphere.ai.PersistentConversationMemory;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.AiGuardrail;
import org.atmosphere.ai.governance.PolicyAsGuardrail;
import org.atmosphere.ai.annotation.AiTool;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.governance.GovernancePolicies;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.memory.MemorySafetyConfig;
import org.atmosphere.ai.governance.scope.ScopePolicy;
import org.atmosphere.ai.llm.CacheHint;
import org.atmosphere.ai.llm.PromptCacheDefaults;
import org.atmosphere.ai.memory.LongTermMemories;
import org.atmosphere.ai.preset.Harness;
import org.atmosphere.ai.preset.HarnessPreset;
import org.atmosphere.ai.processor.AiEndpointHandler;
import org.atmosphere.ai.tool.DefaultToolRegistry;
import org.atmosphere.ai.tool.ToolRegistry;
import org.atmosphere.config.managed.AnnotatedLifecycle;
import org.atmosphere.annotation.AnnotationUtil;
import org.atmosphere.annotation.Processor;
import org.atmosphere.config.AtmosphereAnnotation;
import org.atmosphere.coordinator.annotation.AgentRef;
import org.atmosphere.coordinator.annotation.Coordinator;
import org.atmosphere.coordinator.annotation.Fleet;
import org.atmosphere.coordinator.annotation.Orchestration;
import org.atmosphere.coordinator.evaluation.ResultEvaluator;
import org.atmosphere.coordinator.fleet.AgentActivityListener;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.coordinator.fleet.AgentLimits;
import org.atmosphere.coordinator.fleet.AgentProxy;
import org.atmosphere.coordinator.fleet.DefaultAgentFleet;
import org.atmosphere.coordinator.fleet.DefaultAgentProxy;
import org.atmosphere.coordinator.fleet.DefaultCircuitBreaker;
import org.atmosphere.coordinator.fleet.DelegateTaskTool;
import org.atmosphere.coordinator.fleet.SpawnSubagentTool;
import org.atmosphere.coordinator.fleet.GovernanceFleetInterceptor;
import org.atmosphere.coordinator.fleet.ResilientAgentProxy;
import org.atmosphere.coordinator.journal.CoordinationJournal;
import org.atmosphere.coordinator.journal.JournalFormat;
import org.atmosphere.coordinator.journal.JournalingAgentFleet;
import org.atmosphere.coordinator.plan.NamedPlan;
import org.atmosphere.coordinator.plan.Orchestrations;
import org.atmosphere.coordinator.plan.PlanSupport;
import org.atmosphere.coordinator.transport.A2aAgentTransport;
import org.atmosphere.coordinator.transport.AgentTransport;
import org.atmosphere.coordinator.transport.LocalAgentTransport;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereFrameworkListenerAdapter;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.verifier.ast.ConditionalNode;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;
import org.atmosphere.verifier.policy.ControlFlowMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Processes {@link Coordinator} and {@link Fleet} annotations. Composes with
 * {@code AgentProcessor} by calling the same public APIs from the AI module,
 * then adds fleet wiring on top.
 *
 * <p>Processing steps:</p>
 * <ol>
 *   <li>Create instance and inject fields</li>
 *   <li>Parse skill file for system prompt</li>
 *   <li>Scan {@code @Command} methods</li>
 *   <li>Find {@code @Prompt} method</li>
 *   <li>Resolve AI infrastructure (support, memory, tools, metrics)</li>
 *   <li>Parse {@code @Fleet} and resolve each {@code @AgentRef}</li>
 *   <li>Validate fleet (duplicates, cycles)</li>
 *   <li>Create {@link AgentFleet} and inject into handler</li>
 *   <li>Register handler and protocol bridges</li>
 *   <li>Log fleet topology</li>
 * </ol>
 */
@AtmosphereAnnotation(value = Coordinator.class, priority = 100)
public class CoordinatorProcessor implements Processor<Object> {

    private static final Logger logger = LoggerFactory.getLogger(CoordinatorProcessor.class);
    private static final int DEFAULT_MAX_HISTORY = 20;

    /**
     * Property key under which an externally-managed
     * {@link CoordinationJournal} can be stashed on
     * {@code framework.getAtmosphereConfig().properties()}. When present, the
     * processor uses that journal verbatim and does <strong>not</strong> call
     * {@link CoordinationJournal#start() start()} or
     * {@link CoordinationJournal#stop() stop()} — the bridging container
     * (typically Spring Boot's auto-configuration) owns the lifecycle.
     *
     * <p>This is the bridge between Spring-managed {@code @Bean}-style journals
     * and the processor's discovery path. Without this hook, the processor's
     * {@link java.util.ServiceLoader}-only resolution silently misses Spring
     * beans, the journal stays {@link CoordinationJournal#NOOP NOOP}, and
     * {@code AgentCompleted}/{@code AgentFailed} events are swallowed inside
     * {@link DefaultAgentFleet}.</p>
     */
    public static final String COORDINATION_JOURNAL_PROPERTY =
            "org.atmosphere.coordinator.journal";

    /**
     * Framework property holding the application's plan
     * {@link org.atmosphere.verifier.policy.Policy}: what
     * {@code AgentFleet.execute} merges with the coordinator's roster to
     * verify a plan. Absent, a plan is verified against the roster alone, in
     * the linear control-flow mode.
     */
    public static final String PLAN_POLICY_PROPERTY = "org.atmosphere.verifier.policy";

    private final Map<String, Set<String>> dependencyGraph = new ConcurrentHashMap<>();

    /**
     * Journals started by this processor on the {@link java.util.ServiceLoader}
     * path. These are lifecycle-owned by the processor and must be
     * {@link CoordinationJournal#stop() stopped} on framework shutdown so
     * resources (file handles, JDBC connections, background flush threads)
     * don't leak.
     *
     * <p>Externally-managed journals (Spring-bean bridge via
     * {@link #COORDINATION_JOURNAL_PROPERTY}) are intentionally absent from
     * this list — their {@code stop()} is owned by the bridging container
     * (typically Spring's {@code @Bean(destroyMethod="stop")}).</p>
     *
     * <p>Entries are appended from {@link #handle(AtmosphereFramework, Class)}
     * inside a successful ServiceLoader resolution. The list is
     * {@link java.util.concurrent.CopyOnWriteArrayList} because shutdown reads
     * it on the framework-destroy thread while {@code handle()} may still be
     * appending on the annotation-scan thread.</p>
     */
    private final List<OwnedJournal> ownedJournals = new CopyOnWriteArrayList<>();

    /**
     * Ensures the shutdown {@link org.atmosphere.cpr.AtmosphereFrameworkListener}
     * is registered at most once per {@code (processor, framework)} pair.
     * Multiple {@code @Coordinator} classes share one processor instance (the
     * {@code AnnotationHandler} caches processors by class), so without this
     * guard we would register a duplicate listener for every coordinator
     * found in the same scan.
     */
    private final java.util.Set<AtmosphereFramework> shutdownHookInstalledOn =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    /**
     * Live MCP server connections opened from a coordinator's {@code MCP.md}
     * ({@link org.atmosphere.mcp.client.McpServerRegistry} instances, held as
     * {@link AutoCloseable} so this class carries no compile-time MCP-client
     * reference). Closed on framework pre-destroy (Correctness Invariant #1).
     */
    private final List<AutoCloseable> ownedMcpRegistries = new CopyOnWriteArrayList<>();

    private final java.util.Set<AtmosphereFramework> mcpShutdownHookInstalledOn =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    @Override
    public void handle(AtmosphereFramework framework, Class<Object> annotatedClass) {
        try {
            var annotation = annotatedClass.getAnnotation(Coordinator.class);
            if (annotation == null) {
                return;
            }

            var coordinatorName = annotation.name();
            var path = "/atmosphere/agent/" + coordinatorName;
            // The protocol surfaces that also answer with responseAs; the
            // WebSocket path and in-process calls always do. Checked before
            // anything is built.
            var typedSurfaces = typedSurfaces(annotation, coordinatorName);
            // @Orchestration methods: shape and names, checked before anything
            // is built; their plans are verified once the roster is known.
            var orchestrationMethods = orchestrationMethods(annotatedClass, coordinatorName);

            // Harness preset: one-shot install per framework (same marker
            // pattern as the @AiEndpoint path — Mode Parity). Gates the
            // delegate_task tool and the outbound governance wrap below.
            // @Coordinator subsumes @Agent, so it shares the batteries-on
            // default ({Harness.ALL}): a declared fleet wants delegation.
            // harness = {} opts down; the kill switch and exclude-paths
            // beat the annotation.
            var preset = HarnessPreset.install(framework);
            var features = preset.featuresFor(path, annotation.harness(), true);

            // Step 1: Create instance and inject fields
            var instance = framework.newClassInstance(Object.class, annotatedClass);
            AnnotatedLifecycle.injectFields(framework, instance);

            // Step 2: Parse skill file
            var skillFile = loadSkillFile(annotation.skillFile(), coordinatorName);
            var systemPrompt = skillFile != null ? skillFile.systemPrompt() : "";

            // Step 2b: Agent-as-artifact — load the configured workspace and
            // apply RUNTIME.md / PERMISSIONS.md / SKILLS.md before AI infra is
            // resolved. Mirrors AgentProcessor for mode parity (Invariant #7).
            var workspaceDef = org.atmosphere.ai.workspace.WorkspaceExtensions
                    .load(org.atmosphere.ai.workspace.WorkspaceExtensions.resolveLocation(framework))
                    .orElse(null);
            // The AI configuration of this application, not of the JVM.
            var aiEnvironment = org.atmosphere.ai.AiEnvironment.of(
                    framework != null ? framework.getAtmosphereConfig() : null);
            if (workspaceDef != null) {
                org.atmosphere.ai.workspace.WorkspaceExtensions.applyRuntime(aiEnvironment, workspaceDef,
                        coordinatorName);
                systemPrompt = org.atmosphere.ai.workspace.WorkspaceExtensions
                        .augmentSystemPrompt(systemPrompt, workspaceDef);
                org.atmosphere.ai.workspace.WorkspaceExtensions.installPolicies(framework,
                        org.atmosphere.ai.workspace.WorkspaceExtensions.permissionPolicies(workspaceDef));
            }

            // Step 3: Scan @Command methods
            var commandRegistry = new CommandRegistry();
            commandRegistry.scan(annotatedClass);

            // Step 4: Find @Prompt method
            var promptMethod = findPromptMethod(annotatedClass);
            var promptTarget = promptMethod.getDeclaringClass() == SyntheticPrompt.class
                    ? new SyntheticPrompt() : instance;

            // Step 5: Resolve AI infrastructure
            var settings = aiEnvironment.settingsOrEnvironment();
            var runtime = resolveRuntime(aiEnvironment, settings);
            var memory = resolveMemory(DEFAULT_MAX_HISTORY, framework);
            var toolRegistry = registerTools(instance);
            // humanInput: the built-in ask_human tool, asking through the
            // HumanDesk this coordinator's turns receive (published below).
            if (annotation.humanInput()) {
                org.atmosphere.ai.human.AskHumanTool.register(toolRegistry, "@Coordinator " + coordinatorName);
            }

            // MCP.md: connect the coordinator's outbound MCP servers and
            // register their remote tools (mode parity with AgentProcessor).
            // Guarded behind the optional mcp-client module; live connections
            // are closed on framework pre-destroy.
            if (workspaceDef != null && ClasspathDetector.hasMcpClient()) {
                var mcpRefs = org.atmosphere.ai.workspace.WorkspaceExtensions.mcpServerUris(workspaceDef);
                if (!mcpRefs.isEmpty()) {
                    var owned = WorkspaceMcpToolWiring.wire(coordinatorName, mcpRefs, toolRegistry);
                    if (owned != null) {
                        ownedMcpRegistries.add(owned);
                        installMcpShutdownHook(framework);
                    }
                }
            }

            var metrics = resolveMetrics();
            var lifecycle = AnnotatedLifecycle.scan(annotatedClass);

            // Step 6: Parse @Fleet and resolve agents
            var fleetAnnotation = annotatedClass.getAnnotation(Fleet.class);
            if (fleetAnnotation == null) {
                throw new IllegalStateException(
                        "@Coordinator '" + coordinatorName + "' must also have @Fleet");
            }
            var activityListeners = resolveActivityListeners();
            var proxies = resolveFleet(framework, fleetAnnotation, coordinatorName,
                    activityListeners);

            // Step 7: Validate fleet
            detectCircularDependencies(coordinatorName, proxies.keySet());

            // Step 7b: Verify the @Orchestration plans against the roster (an
            // optional agent included) and the application's plan policy, by
            // the verifier chain the fleet runs them with. A refused plan fails
            // the registration before anything is registered.
            var planPolicy = resolvePlanPolicy(framework, coordinatorName);
            var orchestrations = verifyOrchestrations(orchestrationMethods, instance, coordinatorName,
                    proxies.keySet(), PlanSupport.of(coordinatorName, planPolicy, null));

            // Harness DELEGATION — registered only after the @Fleet presence,
            // duplicate-ref and cycle validations above, so the console never
            // reports delegation ACTIVE for a coordinator that failed to
            // register (Invariant #5).
            registerPresetDelegation(toolRegistry, preset,
                    features.contains(Harness.DELEGATION), coordinatorName,
                    GovernancePolicies.installed(framework), aiEnvironment);

            // Step 8: Create AgentFleet and AiEndpointHandler with injectable
            var evaluators = resolveEvaluators(aiEnvironment);
            var journalResolution = resolveJournal(framework);
            var journal = journalResolution.journal();
            // The application's desk: the @Prompt method's HumanDesk parameter
            // and the human gates of the plans the fleet executes ask through it.
            var humanDesk = org.atmosphere.ai.human.HumanDesk.of(framework.getAtmosphereConfig());
            AgentFleet fleet = new DefaultAgentFleet(proxies, evaluators,
                    DefaultAgentFleet.DEFAULT_PARALLEL_TIMEOUT_MS, activityListeners,
                    fleetAnnotation.maxParallel())
                    .withPlanSupport(PlanSupport.of(coordinatorName, planPolicy, humanDesk)
                            .withPlans(orchestrations));
            // Governance wraps INSIDE journaling (journal(intercepting(base)))
            // so a policy denial is recorded in the journaled event stream as
            // the failed dispatch it is — Decision.Deny's documented audit
            // guarantee. The previous order let a denial short-circuit before
            // any journal write, leaving auditors no trace that a policy
            // blocked a dispatch.
            fleet = applyPresetGovernance(fleet,
                    features.contains(Harness.DELEGATION), framework, coordinatorName);
            if (journal != CoordinationJournal.NOOP) {
                // Externally-managed journals (e.g. Spring-wired beans) own
                // their own lifecycle — calling start() here would re-start
                // the underlying CheckpointStore and double-log on boot.
                if (!journalResolution.externallyManaged()) {
                    journal.start();
                    // Track the processor-owned journal + install a one-shot
                    // framework shutdown listener so stop() is called on
                    // framework destroy(). Without this, ServiceLoader-wired
                    // journals with real resources (JDBC, file handles,
                    // background flushers) leak on every non-Spring shutdown.
                    ownedJournals.add(new OwnedJournal(journal));
                    installShutdownHook(framework);
                }
                fleet = new JournalingAgentFleet(fleet, journal, coordinatorName);
            }
            // Publish the finished fleet into the framework property bag so the
            // admin read plane (/api/admin/coordinators, CoordinatorController)
            // reports the live roster (Runtime Truth). String-bridged key — the
            // admin module reads it without a compile-time dep on this processor.
            // Published for the life of the application: its shutdown removes
            // the registry.
            var registeredFleet = fleet;
            org.atmosphere.ai.ApplicationProperties.<Map<String, AgentFleet>>computeIfAbsent(
                            framework.getAtmosphereConfig(), "org.atmosphere.coordinator.fleets",
                            ConcurrentHashMap::new)
                    .ifPresent(fleetRegistry -> fleetRegistry.put(coordinatorName, registeredFleet));
            // In-JVM dispatch is live for this coordinator — publish the
            // in-memory bridge (the SPI file's old comment claimed this
            // registration existed; now it does — registre#22).
            org.atmosphere.ai.bridge.ProtocolBridgeRegistry.install(
                    framework.getAtmosphereConfig(),
                    new org.atmosphere.coordinator.bridge.InMemoryProtocolBridge(framework));
            var responseType = annotation.responseAs() == Void.class
                    ? null : annotation.responseAs();
            var journalHook = resolveJournalHook(framework, annotation, fleet, journal);
            var injectables = new LinkedHashMap<Class<?>, Object>();
            injectables.put(AgentFleet.class, fleet);
            // A @Prompt or @AiTool method may declare the application's
            // AgentDirectory to call its other agents in-process.
            injectables.put(org.atmosphere.ai.invoke.AgentDirectory.class,
                    org.atmosphere.ai.invoke.AgentDirectory.of(framework.getAtmosphereConfig()));
            // A @Prompt method may declare a HumanDesk to ask a human a typed
            // question, through this application's pending questions.
            injectables.put(org.atmosphere.ai.human.HumanDesk.class, humanDesk);
            if (responseType != null) {
                injectables.put(Class.class, responseType);
            }
            if (journalHook != null) {
                injectables.put(org.atmosphere.ai.PostPromptHook.class, journalHook);
            }
            // v0.5 foundation primitives — wire AgentState / AgentIdentity /
            // AgentWorkspace so @Prompt / @AiTool methods on a @Coordinator
            // receive them as typed parameters. Same semantics as
            // AgentProcessor.buildFoundationPrimitives.
            wireFoundationPrimitives(coordinatorName, injectables);
            // Harness PLANNING / FILESYSTEM: attach the plan store + file
            // provider (same workspace subtree as wireFoundationPrimitives)
            // and register the built-in tool floors, unless the resolved
            // runtime's native surface wins under the AUTO mode knobs.
            registerPresetPlanning(toolRegistry, preset,
                    features.contains(Harness.PLANNING), runtime, injectables, coordinatorName);
            registerPresetFilesystem(toolRegistry, preset,
                    features.contains(Harness.FILESYSTEM), runtime, injectables, coordinatorName);
            if (workspaceDef != null) {
                injectables.put(org.atmosphere.ai.workspace.AgentDefinition.class, workspaceDef);
            }
            // A @Coordinator's @AgentScope must confine EVERY invocation path —
            // the web streaming path here and the A2A/AG-UI/channel pipeline in
            // buildPipeline below (Correctness Invariant #7 — Mode Parity).
            // Scope overrides, a multi-leg merge and an invalid @AgentScope or
            // scopeTier are reported once per registration; the web chain and the pipeline below each resolve
            // the scope (same as the @Agent path).
            ScopePolicyResolver.reportScopeOverrides(skillFile, annotatedClass,
                    coordinatorName, annotation.description(), annotation.skillFile());
            var webGuardrails = buildWebGuardrails(framework, annotatedClass, skillFile, path);
            // Harness MEMORY: same long-term-memory attach and prompt-cache
            // default seeding as the @AiEndpoint / @Agent paths (Correctness
            // Invariant #7, Mode Parity) — @Coordinator has no interceptors /
            // promptCache attributes either.
            var aiInterceptors = LongTermMemories.withPresetLongTermMemory(
                    List.of(), preset, features.contains(Harness.MEMORY), path, framework);
            MemorySafetyConfig.installedDefault().publishActive(framework, aiInterceptors);
            if (features.contains(Harness.MEMORY)) {
                // A @Coordinator always resolves conversation memory (Step 5),
                // so the primitive is genuinely ACTIVE here — publish it like
                // AgentProcessor does (Invariants #5 and #7).
                preset.updateRuntimeState(HarnessPreset.PRIMITIVE_CONVERSATION_MEMORY, "ACTIVE");
            }
            var aiHandler = new AiEndpointHandler(
                    promptTarget, promptMethod, 120_000L,
                    systemPrompt, path, runtime, aiInterceptors,
                    memory, lifecycle, toolRegistry,
                    webGuardrails, List.of(), metrics, List.of(), null, injectables);
            var cachePolicy = PromptCacheDefaults.effective(
                    null, framework.getAtmosphereConfig(), features.contains(Harness.CACHE));
            if (cachePolicy != CacheHint.CachePolicy.NONE) {
                aiHandler.setCachePolicy(cachePolicy);
                // Upgrade the console runtime-state to the policy this
                // coordinator actually seeds — mode parity with the
                // AgentProcessor / AiEndpointProcessor paths (Invariant #7).
                preset.updateRuntimeState(HarnessPreset.PRIMITIVE_PROMPT_CACHE_DEFAULT,
                        cachePolicy.name().toLowerCase(Locale.ROOT));
            }

            // Step 9: Register handler
            var commandRouter = new CommandRouter(commandRegistry, instance);
            var handler = new AgentHandler(aiHandler, commandRouter,
                    instance, framework.getAtmosphereConfig());
            handler.setAgentName(coordinatorName);

            List<AtmosphereInterceptor> interceptors = new LinkedList<>();
            AnnotationUtil.defaultManagedServiceInterceptors(framework, interceptors);
            interceptors.add(aiHandler.protocolHandshakeRecorder());
            framework.addAtmosphereHandler(path, handler, interceptors);

            // Step 10: Register protocol bridges
            var protocols = new ArrayList<String>();
            var model = settings != null ? settings.model() : null;
            AiPipeline pipeline = null;
            if (runtime != null) {
                pipeline = buildPipeline(framework, annotatedClass, skillFile, path, runtime,
                        systemPrompt, model, memory, toolRegistry, metrics);
                // Thread the same injectables the web handler publishes into
                // the pipeline's tool scope so the registered tools
                // (delegate_task's AgentFleet, write_todos' plan store, the
                // file tools' provider) resolve their framework parameters
                // identically on the A2A / AG-UI / channel paths
                // (Correctness Invariant #7, Mode Parity).
                pipeline.setToolInjectables(injectables);
                // Its turns' lineage names the coordinator, as the web path's
                // do through AgentHandler#setAgentName (Mode Parity #7).
                pipeline.setLineageAgentId(coordinatorName);
            } else {
                logger.warn("Coordinator '{}': no AgentRuntime on classpath — "
                        + "session.stream() will buffer text instead of invoking LLM",
                        coordinatorName);
            }
            var guardrails = skillFile != null ? skillFile.listItems("Guardrails") : List.<String>of();
            // CHANNELS.md selects which channel types this coordinator serves,
            // merged with the skill file's "Channels" section (mode parity with
            // AgentProcessor). Empty = all channels.
            var channels = new java.util.ArrayList<>(
                    skillFile != null ? skillFile.listItems("Channels") : List.<String>of());
            if (workspaceDef != null) {
                for (var ch : org.atmosphere.ai.workspace.WorkspaceExtensions.channelNames(workspaceDef)) {
                    if (!channels.contains(ch)) {
                        channels.add(ch);
                    }
                }
            }
            // The @Prompt method gets the same injectables on A2A and AG-UI as
            // on the web path and in-process, the fleet bound to the turn
            // (Mode Parity #7).
            var promptInjectables = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<Class<?>, Object>(injectables));
            registerA2a(framework, annotation,
                    promptTarget, promptMethod, promptInjectables,
                    pipeline, typedSurfaces.contains(ProtocolSurface.A2A) ? responseType : null,
                    path, guardrails, protocols);
            registerMcp(framework, annotation, toolRegistry, path, guardrails, protocols);
            registerAgUi(framework, promptTarget, promptMethod, path,
                    pipeline, typedSurfaces.contains(ProtocolSurface.AG_UI) ? responseType : null,
                    promptInjectables, protocols);
            // No answer to a question reaches a channel: the channel bridge runs
            // on a pipeline whose tool scope has no HumanDesk, so ask_human
            // answers there at once that nobody can be asked (Mode Parity #7).
            AiPipeline channelPipeline = pipeline;
            if (pipeline != null && annotation.humanInput()) {
                channelPipeline = answerlessPipeline(pipeline, buildPipeline(framework, annotatedClass, skillFile,
                        path, runtime, systemPrompt, model, memory, toolRegistry, metrics));
                channelPipeline.setLineageAgentId(coordinatorName);
            }
            wireChannelBridge(coordinatorName, commandRouter, instance, systemPrompt,
                    channelPipeline, channels, protocols);

            // In-process calls: Java code in the same JVM reaches this coordinator
            // by name through its application's AgentDirectory, running its
            // @Prompt over the same pipeline as A2A / AG-UI, with the fleet bound
            // to the turn as on the web path.
            if (pipeline != null && org.atmosphere.ai.invoke.AgentDirectory.of(framework.getAtmosphereConfig())
                    .register(org.atmosphere.ai.invoke.InProcessAgent.forPrompt(coordinatorName, pipeline,
                            org.atmosphere.ai.processor.PromptMethodInvoker.forMethod(promptTarget, promptMethod),
                            injectables, responseType))) {
                protocols.add("in-process");
            }

            // The verified plans, listed for the application.
            if (!orchestrations.isEmpty()) {
                Orchestrations.of(framework.getAtmosphereConfig()).register(coordinatorName, orchestrations);
            }

            // Step 11: Log fleet topology
            logTopology(coordinatorName, path, annotation.version(), proxies,
                    fleetAnnotation, protocols, orchestrations);

        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(
                    "Failed to register Coordinator from " + annotatedClass.getName(), e);
        }
    }

    /**
     * {@code answerless}, a pipeline built as {@code pipeline} was, given
     * {@code pipeline}'s tool injectables without the {@code HumanDesk}: the
     * pipeline of a surface no answer to a question reaches (a channel), where {@code ask_human} answers at once that nobody
     * can be asked. Package-private for {@code CoordinatorAskHumanToolTest}.
     */
    static AiPipeline answerlessPipeline(AiPipeline pipeline, AiPipeline answerless) {
        answerless.setToolInjectables(org.atmosphere.ai.human.AskHumanTool.withoutDesk(pipeline.toolInjectables()));
        return answerless;
    }

    /**
     * Build the coordinator's protocol pipeline (the A2A / AG-UI / channel
     * surface). The pipeline is seeded with the framework's installed
     * governance policies so the coordinator admits against the same chain as
     * a plain {@code @AiEndpoint} instead of an empty policy list (Mode Parity
     * #7). The coordinator's scope policy is resolved with the same precedence
     * as an {@code @Agent}'s ({@code ScopePolicyResolver}): the skill file's
     * {@code scopeTier: none} opts out unless a restrictive {@code @AgentScope}
     * is declared, which is enforced as written; a skill with
     * {@code ## Guardrails} and an explicit {@code scopeTier} keeps its scope, and
     * a restrictive {@code @AgentScope} is enforced beside it as a second leg of
     * one policy; otherwise an explicit
     * {@code @AgentScope} on the class beats the policy the {@code ## Guardrails}
     * section alone would derive ({@code unrestricted = true} installs none; a
     * restrictive one installs its own policy plus the skill's topic
     * prohibitions); otherwise the derived policy, else the annotation — and the
     * resolved {@link org.atmosphere.ai.governance.scope.ScopePolicy} is
     * prepended so an off-topic request is rejected at the cheapest gate.
     * {@code @Coordinator} "subsumes {@code @Agent}", so a skill file's
     * guardrails must be an <em>enforced</em> admission boundary here exactly
     * as they are on the {@code @Agent} path — not prompt-only prose that the
     * A2A Agent Card nevertheless advertises (Correctness Invariants #5, #7).
     *
     * <p>Package-private so {@code CoordinatorScopeConfinementTest} can drive a
     * request through the real admission gate this method wires.</p>
     */
    AiPipeline buildPipeline(AtmosphereFramework framework, Class<?> annotatedClass,
                             SkillFileParser skillFile, String path, AgentRuntime runtime,
                             String systemPrompt, String model, AiConversationMemory memory,
                             ToolRegistry toolRegistry, AiMetrics metrics) {
        var policies = GovernancePolicies.installed(framework);
        var scopePolicy = resolveScopePolicy(framework, annotatedClass, skillFile, path);
        if (scopePolicy != null) {
            var extended = new ArrayList<GovernancePolicy>(policies.size() + 1);
            extended.add(scopePolicy);      // scope runs first — cheapest rejection
            extended.addAll(policies);
            policies = List.copyOf(extended);
        }
        var pipeline = new AiPipeline(runtime, systemPrompt, model, memory,
                toolRegistry, List.of(), policies, List.of(), metrics, null);
        // Opt-in response cache (org.atmosphere.ai.cache.semantic=true). The
        // cache gate lives in AiPipeline.execute, which is exactly this
        // surface — the coordinator's A2A / AG-UI / channel dispatch. Off by
        // default, and a no-op when no EmbeddingRuntime backs it, so an
        // unconfigured coordinator behaves exactly as before.
        org.atmosphere.ai.cache.ResponseCacheConfig.install(
                pipeline, framework.getAtmosphereConfig());
        return pipeline;
    }

    /**
     * Resolve the coordinator's admission scope with the shared precedence
     * ({@link ScopePolicyResolver#resolve}). The coordinator name (falling back to the
     * registration path) keys the policy; the annotation description seeds the
     * scope purpose when the skill frontmatter declares none. The scope
     * guardrails are those of the framework's application, so the policy
     * screens with that application's embedding runtime or decision model.
     */
    private ScopePolicy resolveScopePolicy(AtmosphereFramework framework, Class<?> annotatedClass,
                                           SkillFileParser skillFile, String path) {
        var annotation = annotatedClass.getAnnotation(Coordinator.class);
        var name = annotation != null && !annotation.name().isBlank()
                ? annotation.name() : path;
        var description = annotation != null ? annotation.description() : "";
        var environment = framework != null
                ? org.atmosphere.ai.AiEnvironment.find(framework.getAtmosphereConfig()).orElse(null)
                : null;
        return ScopePolicyResolver.resolve(environment, skillFile, annotatedClass, name, description, path);
    }

    /**
     * Build the coordinator's web streaming guardrail chain. Wraps every
     * framework governance policy (including {@code PERMISSIONS.md}-derived ones)
     * as a guardrail and, when the class resolves a scope (from the skill-file
     * {@code ## Guardrails} and the {@code @AgentScope} annotation, with the
     * same precedence as {@link #buildPipeline}), prepends
     * the scope policy so an off-topic request is rejected on the web path
     * exactly as it is on the A2A / AG-UI / channel pipeline ({@link #buildPipeline}).
     * This keeps confinement consistent across every invocation mode of the
     * coordinator (Correctness Invariant #7 — Mode Parity).
     *
     * <p>Package-private so {@code CoordinatorScopeConfinementTest} can assert the
     * scope guardrail is installed first on the web path too.</p>
     */
    List<AiGuardrail> buildWebGuardrails(AtmosphereFramework framework,
                                         Class<?> annotatedClass, SkillFileParser skillFile,
                                         String path) {
        var scopePolicy = resolveScopePolicy(framework, annotatedClass, skillFile, path);
        var guardrails = new ArrayList<AiGuardrail>();
        if (scopePolicy != null) {
            // Scope first — cheapest rejection, before any framework policy.
            guardrails.add(new PolicyAsGuardrail(scopePolicy));
        }
        for (var policy : GovernancePolicies.installed(framework)) {
            guardrails.add(new PolicyAsGuardrail(policy));
        }
        return guardrails;
    }

    // --- Harness wiring ---

    /**
     * Harness DELEGATION: register the built-in LLM-callable
     * {@code delegate_task} tool. The tool's {@link AgentFleet} parameter
     * resolves from the session injectables at dispatch time, so it always
     * sees the final (journal / governance) wrapped fleet published into the
     * handler. Default-deny: absent the feature, delegation stays reachable
     * only via hand-written {@code @AiTool} wrappers.
     *
     * <p>Package-private so {@code CoordinatorProcessorHarnessPresetTest}
     * can pin the gating without driving a full annotation scan.</p>
     */
    void registerPresetDelegation(ToolRegistry toolRegistry, HarnessPreset preset,
                                  boolean delegationOn, String coordinatorName,
                                  List<GovernancePolicy> policies) {
        registerPresetDelegation(toolRegistry, preset, delegationOn, coordinatorName, policies, null);
    }

    /**
     * As {@link #registerPresetDelegation(ToolRegistry, HarnessPreset, boolean, String, List)},
     * the {@code task} tool's subagents running on the runtime of
     * {@code aiEnvironment}, the coordinator's application ({@code null}: the
     * runtime of {@link org.atmosphere.ai.AiEnvironment#current()} when a
     * subagent spawns).
     */
    void registerPresetDelegation(ToolRegistry toolRegistry, HarnessPreset preset,
                                  boolean delegationOn, String coordinatorName,
                                  List<GovernancePolicy> policies,
                                  org.atmosphere.ai.AiEnvironment aiEnvironment) {
        if (!delegationOn) {
            return;
        }
        // A user-declared delegate_task wrapper is authoritative — same
        // convention as the MEMORY path deferring to a user-declared
        // interceptor. Registering the preset's tool anyway would throw
        // (duplicate name) and abort the remaining annotation scan.
        if (toolRegistry.getTool("delegate_task").isPresent()) {
            preset.updateRuntimeState(HarnessPreset.PRIMITIVE_DELEGATION, "ACTIVE(user-tool)");
            logger.info("Harness kept the user-declared delegate_task for coordinator '{}' "
                    + "— the preset tool is not registered", coordinatorName);
        } else {
            toolRegistry.register(new DelegateTaskTool());
            preset.updateRuntimeState(HarnessPreset.PRIMITIVE_DELEGATION, "ACTIVE");
            logger.info("Harness registered delegate_task for coordinator '{}'",
                    coordinatorName);
        }
        // The dynamic counterpart: spawn an ephemeral general-purpose subagent
        // on demand (deepagents' `task` tool). Governed by the same installed
        // policies as the fleet dispatch edge; a user-declared `task` wins.
        if (toolRegistry.getTool("task").isEmpty()) {
            toolRegistry.register(aiEnvironment != null
                    ? new SpawnSubagentTool(policies, aiEnvironment)
                    : new SpawnSubagentTool(policies));
            logger.info("Harness registered task (dynamic subagent spawn) for coordinator '{}'",
                    coordinatorName);
        }
    }

    /**
     * Harness PLANNING: attach the plan surface for one {@code @Coordinator} —
     * {@link org.atmosphere.ai.plan.AgentPlanStore} into the injectables and
     * the built-in {@code write_todos} floor into the registry unless the
     * resolved runtime's native plan machinery wins under
     * {@link org.atmosphere.ai.plan.PlanningMode} (registration-time truth:
     * the same resolved {@link AgentRuntime} the handler dispatches through
     * declares, or does not declare, {@code AiCapability.PLANNING}). Mirrors
     * {@link #registerPresetDelegation}'s seam shape.
     *
     * <p>Package-private so {@code CoordinatorProcessorHarnessPresetTest}
     * can pin the gating without driving a full annotation scan.</p>
     */
    void registerPresetPlanning(ToolRegistry toolRegistry, HarnessPreset preset,
                                boolean planningOn, AgentRuntime runtime,
                                java.util.Map<Class<?>, Object> injectables,
                                String coordinatorName) {
        org.atmosphere.ai.plan.PlanningPreset.register(toolRegistry, preset, planningOn,
                runtime, injectables,
                org.atmosphere.ai.preset.HarnessWorkspace.ownerRoot(
                        "coordinators", coordinatorName),
                coordinatorName);
    }

    /**
     * Harness FILESYSTEM: attach the conversation-scoped file surface for one
     * {@code @Coordinator} —
     * {@link org.atmosphere.ai.fs.AgentFileSystemProvider} into the
     * injectables (scoped per conversation at dispatch) and the built-in
     * eight-tool floor into the registry unless the resolved runtime's native
     * file surface wins under {@link org.atmosphere.ai.fs.FilesystemMode}.
     * Same runtime-truth check as {@link #registerPresetPlanning}.
     *
     * <p>Package-private so {@code CoordinatorProcessorHarnessPresetTest}
     * can pin the gating without driving a full annotation scan.</p>
     */
    void registerPresetFilesystem(ToolRegistry toolRegistry, HarnessPreset preset,
                                  boolean filesystemOn, AgentRuntime runtime,
                                  java.util.Map<Class<?>, Object> injectables,
                                  String coordinatorName) {
        org.atmosphere.ai.fs.FilesystemPreset.register(toolRegistry, preset, filesystemOn,
                runtime, injectables,
                org.atmosphere.ai.preset.HarnessWorkspace.ownerRoot(
                        "coordinators", coordinatorName),
                coordinatorName);
    }

    /**
     * Harness DELEGATION: govern the outbound dispatch edge with the same
     * installed policy chain the inbound pipeline admits against
     * ({@link GovernancePolicies#installed} — resolved here, not re-parsed
     * from policy files). Composed AFTER the journal wrap so admitted
     * dispatches are journaled and auto-evaluated exactly once, while a
     * denied dispatch short-circuits before the transport hop. Must run
     * BEFORE the fleet goes into injectables so {@code @Prompt} /
     * {@code @AiTool} methods see the governed instance.
     *
     * <p>Package-private so {@code CoordinatorProcessorHarnessPresetTest}
     * can pin the wrap composition.</p>
     */
    AgentFleet applyPresetGovernance(AgentFleet fleet, boolean delegationOn,
                                     AtmosphereFramework framework, String coordinatorName) {
        if (!delegationOn) {
            return fleet;
        }
        var governed = fleet.withInterceptor(
                new GovernanceFleetInterceptor(GovernancePolicies.installed(framework)));
        logger.info("Harness governed the fleet dispatch edge for '{}'",
                coordinatorName);
        return governed;
    }

    // --- Fleet resolution ---

    private LinkedHashMap<String, AgentProxy> resolveFleet(
            AtmosphereFramework framework, Fleet fleetAnnotation,
            String coordinatorName, List<AgentActivityListener> activityListeners) {
        var proxies = new LinkedHashMap<String, AgentProxy>();
        var seenNames = new HashSet<String>();

        for (var ref : fleetAnnotation.value()) {
            var agentName = resolveAgentName(ref, coordinatorName);
            if (!seenNames.add(agentName)) {
                throw new IllegalStateException("Duplicate agent reference '"
                        + agentName + "' in coordinator '" + coordinatorName + "'");
            }

            var transport = resolveTransport(framework, agentName, ref);
            var version = ref.version().isEmpty() ? "1.0.0" : ref.version();
            var isLocal = transport instanceof LocalAgentTransport;
            var timeout = ref.timeoutMs() > 0
                    ? java.time.Duration.ofMillis(ref.timeoutMs())
                    : AgentLimits.DEFAULT.timeout();
            var maxTurns = ref.maxTurns() > 0 ? ref.maxTurns() : AgentLimits.DEFAULT.maxTurns();
            var limits = new AgentLimits(timeout, maxTurns);

            AgentProxy proxy = new DefaultAgentProxy(
                    agentName, version, ref.weight(), isLocal,
                    ref.maxRetries(), transport, activityListeners, limits);
            if (ref.circuitBreaker()) {
                proxy = new ResilientAgentProxy(proxy,
                        new DefaultCircuitBreaker(), activityListeners);
            }
            proxies.put(agentName, proxy);

            if (!transport.isAvailable() && ref.required()) {
                logger.warn("Coordinator '{}': required agent '{}' not yet available",
                        coordinatorName, agentName);
            }
        }
        return proxies;
    }

    static String resolveAgentName(AgentRef ref, String coordinatorName) {
        if (ref.type() != void.class) {
            var agentAnn = ref.type().getAnnotation(Agent.class);
            if (agentAnn != null) {
                return agentAnn.name();
            }
            var coordAnn = ref.type().getAnnotation(Coordinator.class);
            if (coordAnn != null) {
                return coordAnn.name();
            }
            throw new IllegalStateException("Coordinator '" + coordinatorName
                    + "': @AgentRef type " + ref.type().getName()
                    + " has neither @Agent nor @Coordinator");
        }
        if (!ref.value().isEmpty()) {
            return ref.value();
        }
        throw new IllegalStateException("Coordinator '" + coordinatorName
                + "': @AgentRef must specify either value() or type()");
    }

    private AgentTransport resolveTransport(AtmosphereFramework framework,
                                            String agentName, AgentRef ref) {
        // Build candidate paths — default + custom endpoint from @Agent annotation
        var defaultPath = "/atmosphere/agent/" + agentName + "/a2a";
        var altPath = "/atmosphere/a2a/" + agentName;

        // If we have the class ref, read the custom endpoint from @Agent(endpoint=...)
        String customEndpoint = null;
        if (ref.type() != void.class) {
            var agentAnn = ref.type().getAnnotation(Agent.class);
            if (agentAnn != null && !agentAnn.endpoint().isEmpty()) {
                customEndpoint = agentAnn.endpoint();
            }
        }

        // Check for explicit remote URL FIRST — env var, system property, or
        // init parameter. When set, the URL overrides local transport even if
        // the agent is in the same JVM. This lets deployments force A2A protocol.
        var envKey = "AGENT_" + agentName.toUpperCase().replace('-', '_') + "_URL";
        var remoteUrl = System.getenv(envKey);
        if (remoteUrl == null) {
            remoteUrl = System.getProperty(
                    "atmosphere.fleet.agents." + agentName + ".url");
        }
        if (remoteUrl == null) {
            remoteUrl = framework.getAtmosphereConfig().getInitParameter(
                    "atmosphere.fleet.agents." + agentName + ".url");
        }
        if (remoteUrl != null && !remoteUrl.isBlank()) {
            var timeouts = remoteUrl.contains("localhost") || remoteUrl.contains("127.0.0.1")
                    ? A2aAgentTransport.Timeouts.CO_LOCATED
                    : A2aAgentTransport.Timeouts.DEFAULT;
            return new A2aAgentTransport(agentName, remoteUrl, timeouts);
        }

        // No explicit URL — always construct a LocalAgentTransport that
        // re-queries the framework handler map on every call. This closes the
        // startup race where the agent bean's A2A handler registers after the
        // coordinator wires its fleet: the transport probes the full candidate
        // path list lazily, so whichever variant the handler ultimately lands
        // at is discovered on the first dispatch without restart. The order
        // matters — customEndpoint wins over the conventional defaults when
        // the @Agent annotation pins one.
        var candidates = new ArrayList<String>(3);
        if (customEndpoint != null) {
            candidates.add(customEndpoint);
        }
        candidates.add(defaultPath);
        candidates.add(altPath);
        return new LocalAgentTransport(framework, agentName, candidates);
    }

    // --- Circular dependency detection ---

    private void detectCircularDependencies(String coordinatorName,
                                            Set<String> agentNames) {
        dependencyGraph.put(coordinatorName, agentNames);
        var visited = new HashSet<String>();
        var inStack = new HashSet<String>();
        var path = new ArrayList<String>();
        if (hasCycle(coordinatorName, visited, inStack, path)) {
            throw new IllegalStateException(
                    "Circular fleet dependency: " + String.join(" -> ", path));
        }
    }

    private boolean hasCycle(String node, Set<String> visited,
                             Set<String> inStack, List<String> path) {
        visited.add(node);
        inStack.add(node);
        path.add(node);

        var deps = dependencyGraph.get(node);
        if (deps != null) {
            for (var dep : deps) {
                if (!visited.contains(dep)) {
                    if (dependencyGraph.containsKey(dep)
                            && hasCycle(dep, visited, inStack, path)) {
                        return true;
                    }
                } else if (inStack.contains(dep)) {
                    path.add(dep);
                    return true;
                }
            }
        }

        inStack.remove(node);
        path.removeLast();
        return false;
    }

    // --- @Orchestration ---

    /** An {@code @Orchestration} method and the name and mode it declares. */
    record OrchestrationMethod(Method method, String name, ControlFlowMode controlFlow) {
    }

    /**
     * The {@code @Orchestration} methods {@code annotatedClass} declares:
     * each takes no parameter and returns a {@link Workflow}, and no two have
     * one name. Pure reflection: nothing is called or registered.
     *
     * @throws IllegalStateException naming the method of another shape, or
     *                               the name two methods share
     */
    static List<OrchestrationMethod> orchestrationMethods(Class<?> annotatedClass, String coordinatorName) {
        var found = new ArrayList<OrchestrationMethod>();
        var names = new LinkedHashMap<String, Method>();
        var methods = annotatedClass.getDeclaredMethods();
        // getDeclaredMethods has no order; sort so the plans are listed and logged the same way each time.
        java.util.Arrays.sort(methods, java.util.Comparator.comparing(Method::getName));
        for (var method : methods) {
            var annotation = method.getAnnotation(Orchestration.class);
            if (annotation == null || method.isBridge() || method.isSynthetic()) {
                continue;
            }
            var where = annotatedClass.getName() + "." + method.getName() + "()";
            if (method.getParameterCount() != 0 || method.getReturnType() != Workflow.class) {
                throw new IllegalStateException("@Coordinator '" + coordinatorName + "': @Orchestration method "
                        + annotatedClass.getName() + "." + method.getName()
                        + " must take no parameter and return " + Workflow.class.getName());
            }
            var name = annotation.name().isEmpty() ? method.getName() : annotation.name();
            if (name.isBlank()) {
                throw new IllegalStateException("@Coordinator '" + coordinatorName + "': @Orchestration method "
                        + where + " has a blank name");
            }
            var previous = names.putIfAbsent(name, method);
            if (previous != null) {
                throw new IllegalStateException("@Coordinator '" + coordinatorName + "': @Orchestration '" + name
                        + "' is declared by both " + annotatedClass.getName() + "." + previous.getName()
                        + "() and " + where);
            }
            found.add(new OrchestrationMethod(method, name, annotation.controlFlow()));
        }
        return found;
    }

    /**
     * Calls each {@code @Orchestration} method once on {@code instance} and
     * verifies its plan as the fleet will run it: against the application's
     * policy narrowing the roster, or the roster alone when there is none
     * ({@link PlanSupport#policyFor}), in the
     * method's control-flow mode, by the verifier chain of {@code support}.
     *
     * @return the verified plans
     * @throws IllegalStateException naming the method that threw or returned
     *                               {@code null}, or the plan that is refused
     *                               with every reason
     */
    static List<NamedPlan> verifyOrchestrations(List<OrchestrationMethod> methods, Object instance,
                                                String coordinatorName, Set<String> roster,
                                                PlanSupport support) {
        var verified = new ArrayList<NamedPlan>(methods.size());
        for (var declared : methods) {
            var method = declared.method();
            var where = method.getDeclaringClass().getName() + "." + method.getName() + "()";
            Workflow plan;
            try {
                if (!method.trySetAccessible()) {
                    throw new IllegalStateException("@Coordinator '" + coordinatorName
                            + "': @Orchestration method " + where + " is not accessible");
                }
                var target = java.lang.reflect.Modifier.isStatic(method.getModifiers()) ? null : instance;
                plan = (Workflow) method.invoke(target);
            } catch (java.lang.reflect.InvocationTargetException e) {
                var cause = e.getCause();
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException("@Coordinator '" + coordinatorName + "': @Orchestration method "
                        + where + " threw " + cause, cause);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("@Coordinator '" + coordinatorName + "': @Orchestration method "
                        + where + " cannot be called", e);
            }
            if (plan == null) {
                throw new IllegalStateException("@Coordinator '" + coordinatorName + "': @Orchestration method "
                        + where + " returned null");
            }
            var policy = support.policyFor(roster).withControlFlow(declared.controlFlow());
            var refusals = support.refusals(plan, roster, policy);
            if (!refusals.isEmpty()) {
                throw new IllegalStateException("@Coordinator '" + coordinatorName + "': @Orchestration '"
                        + declared.name() + "' (" + where + ") is refused: " + String.join("; ", refusals));
            }
            verified.add(new NamedPlan(declared.name(), plan, declared.controlFlow()));
        }
        return verified;
    }

    /** The number of steps of {@code steps}, the steps of every conditional arm included. */
    private static int stepCount(List<WorkflowStep> steps) {
        int count = 0;
        for (var step : steps) {
            count++;
            if (step.node() instanceof ConditionalNode conditional) {
                count += stepCount(conditional.thenSteps()) + stepCount(conditional.elseSteps());
            }
        }
        return count;
    }

    /** The agents {@code steps} delegate to, in the order they first appear. */
    private static void agentsUsed(List<WorkflowStep> steps, Set<String> agents) {
        for (var step : steps) {
            switch (step.node()) {
                case DelegateNode delegate -> agents.add(delegate.agent());
                case FanOutNode fanOut -> fanOut.branches().forEach(branch -> agents.add(branch.agent()));
                case ConditionalNode conditional -> {
                    agentsUsed(conditional.thenSteps(), agents);
                    agentsUsed(conditional.elseSteps(), agents);
                }
                case HumanGateNode gate -> {
                    // No agent.
                }
                case ToolCallNode call -> {
                    // Refused before it is listed.
                }
            }
        }
    }

    // --- Topology logging ---

    private void logTopology(String coordinatorName, String endpointPath, String version,
                             Map<String, AgentProxy> proxies,
                             Fleet fleetAnnotation, List<String> protocols,
                             List<NamedPlan> plans) {
        var refMap = new LinkedHashMap<String, AgentRef>();
        for (var ref : fleetAnnotation.value()) {
            refMap.put(resolveAgentName(ref, coordinatorName), ref);
        }

        var sb = new StringBuilder();
        sb.append(String.format(
                "Coordinator '%s' registered at %s (v%s, fleet: %d agents, protocols: %s)%n",
                coordinatorName, endpointPath, version, proxies.size(),
                protocols.isEmpty() ? "[web]" : protocols));
        sb.append(String.format("  %s (v%s)%n", coordinatorName, version));

        for (var entry : proxies.entrySet()) {
            var proxy = entry.getValue();
            var ref = refMap.get(entry.getKey());
            var typeInfo = ref != null && ref.type() != void.class
                    ? "  [" + ref.type().getSimpleName() + "]" : "";
            sb.append(String.format("  +-- %-15s (%s, v%s, weight=%d, %s)%s%n",
                    proxy.name(),
                    proxy.isLocal() ? "local" : "remote",
                    proxy.version(),
                    proxy.weight(),
                    ref != null && ref.required() ? "required" : "optional",
                    typeInfo));
        }
        for (var plan : plans) {
            var agents = new java.util.LinkedHashSet<String>();
            agentsUsed(plan.plan().steps(), agents);
            sb.append(String.format("  orchestration '%s' verified (%d steps, %s, agents: %s)%n",
                    plan.name(), stepCount(plan.plan().steps()), plan.controlFlow(), agents));
        }
        logger.info(sb.toString().stripTrailing());
    }

    // --- AI infrastructure (public APIs from atmosphere-ai) ---

    private AgentRuntime resolveRuntime(org.atmosphere.ai.AiEnvironment aiEnvironment,
                                        AiConfig.LlmSettings settings) {
        try {
            var all = aiEnvironment.runtimes().resolveAll();
            if (all.isEmpty()) {
                logger.warn("No AgentRuntime found on classpath");
                return null;
            }
            var rt = all.getFirst();
            if (settings != null) {
                rt.configure(settings);
            }
            return rt;
        } catch (org.atmosphere.ai.AgentRuntimeSelectionException e) {
            // atmosphere.ai.runtime names no available runtime: fail the
            // registration, as AiEndpointProcessor does, not run without one.
            throw e;
        } catch (Exception | ServiceConfigurationError e) {
            logger.warn("Failed to resolve AgentRuntime: {}", e.getMessage());
            return null;
        }
    }

    // Package-visible so CoordinatorProcessorCompactionTest can pin the
    // org.atmosphere.ai.compaction seam on the @Coordinator path (Mode Parity).
    AiConversationMemory resolveMemory(int maxHistory, AtmosphereFramework framework) {
        var cfg = framework != null ? framework.getAtmosphereConfig() : null;
        try {
            // The first available store, as on the @AiEndpoint and @Agent paths.
            var persistence = ServiceLoader.load(ConversationPersistence.class).stream()
                    .map(ServiceLoader.Provider::get)
                    .filter(ConversationPersistence::isAvailable)
                    .findFirst().orElse(null);
            if (persistence != null) {
                return new PersistentConversationMemory(persistence, maxHistory,
                        CompactionConfig.resolve(cfg));
            }
        } catch (Exception | ServiceConfigurationError e) {
            logger.debug("No ConversationPersistence provider: {}", e.getMessage());
        }
        return new InMemoryConversationMemory(maxHistory, CompactionConfig.resolve(cfg));
    }

    private ToolRegistry registerTools(Object instance) {
        var registry = new DefaultToolRegistry();
        for (var method : instance.getClass().getDeclaredMethods()) {
            if (method.isAnnotationPresent(AiTool.class)) {
                registry.register(instance);
                break;
            }
        }
        return registry;
    }

    private AiMetrics resolveMetrics() {
        try {
            return ServiceLoader.load(AiMetrics.class)
                    .findFirst().orElse(AiMetrics.NOOP);
        } catch (Exception | NoClassDefFoundError | ServiceConfigurationError e) {
            // MicrometerAiMetrics is listed in META-INF/services but micrometer-core
            // is not on the classpath — fall back to NOOP, as AiEndpointProcessor does
            logger.debug("No AiMetrics provider available: {}", e.getMessage());
            return AiMetrics.NOOP;
        }
    }

    private org.atmosphere.ai.PostPromptHook resolveJournalHook(
            AtmosphereFramework framework, Coordinator annotation,
            AgentFleet fleet, CoordinationJournal journal) {
        var formatClass = annotation.journalFormat();
        if (formatClass == JournalFormat.class || journal == CoordinationJournal.NOOP) {
            return null;
        }
        try {
            var format = framework.newClassInstance(JournalFormat.class, formatClass);
            return session -> {
                var log = fleet.journal().formatLog(format);
                session.emit(new org.atmosphere.ai.AiEvent.ToolStart(
                        "coordination_journal", Map.of("query", "all events")));
                session.emit(new org.atmosphere.ai.AiEvent.ToolResult(
                        "coordination_journal", log));
            };
        } catch (ReflectiveOperationException e) {
            logger.warn("Failed to instantiate JournalFormat '{}': {}",
                    formatClass.getName(), e.getMessage());
            return null;
        }
    }

    /**
     * Result of journal resolution: the journal itself plus a flag indicating
     * whether the processor owns its lifecycle (i.e. should call
     * {@code start()}/{@code stop()}) or not.
     *
     * <p>Externally-managed journals come from the framework property
     * {@link #COORDINATION_JOURNAL_PROPERTY}; built-in resolution via
     * {@link java.util.ServiceLoader} is processor-owned because nothing else
     * starts the discovered provider.</p>
     */
    record ResolvedJournal(CoordinationJournal journal, boolean externallyManaged) {}

    /**
     * Handle for a processor-owned {@link CoordinationJournal}. The
     * {@link #stopped} flag is a close-once CAS: whichever caller flips it
     * from {@code false} to {@code true} is responsible for invoking
     * {@link CoordinationJournal#stop() stop()} exactly once. Re-entrant
     * shutdown attempts and double-destroy sequences become no-ops.
     */
    static final class OwnedJournal {
        final CoordinationJournal journal;
        final AtomicBoolean stopped = new AtomicBoolean(false);

        OwnedJournal(CoordinationJournal journal) {
            this.journal = journal;
        }
    }

    /**
     * Registers a one-shot framework shutdown listener that calls
     * {@link CoordinationJournal#stop() stop()} on every processor-owned
     * journal. Idempotent per-framework: multiple {@code @Coordinator}
     * classes share a processor instance (processors are cached in
     * {@code AnnotationHandler#processors}) so we must not register a
     * duplicate listener for each coordinator found in the same scan.
     *
     * <p>The listener is installed on the first ServiceLoader-started journal
     * we observe. The shutdown path iterates {@link #ownedJournals} at
     * fire time, so journals added for subsequent coordinators (after the
     * listener is already installed) are still stopped correctly.</p>
     */
    private void installShutdownHook(AtmosphereFramework framework) {
        synchronized (shutdownHookInstalledOn) {
            if (!shutdownHookInstalledOn.add(framework)) {
                return;
            }
        }
        framework.frameworkListener(new AtmosphereFrameworkListenerAdapter() {
            @Override
            public void onPreDestroy(AtmosphereFramework f) {
                stopOwnedJournals();
            }
        });
    }

    /**
     * Register a one-shot framework pre-destroy listener (at most once per
     * framework) that closes every MCP server connection opened from MCP.md.
     */
    private void installMcpShutdownHook(AtmosphereFramework framework) {
        synchronized (mcpShutdownHookInstalledOn) {
            if (!mcpShutdownHookInstalledOn.add(framework)) {
                return;
            }
        }
        framework.frameworkListener(new AtmosphereFrameworkListenerAdapter() {
            @Override
            public void onPreDestroy(AtmosphereFramework f) {
                closeOwnedMcpRegistries();
            }
        });
    }

    /**
     * Close every MCP server connection opened from MCP.md. Safe to call
     * repeatedly: each registry is removed before close so a second invocation
     * skips it. A single misbehaving connection is logged at WARN and does not
     * block siblings from releasing (Correctness Invariant #2).
     */
    void closeOwnedMcpRegistries() {
        for (var registry : ownedMcpRegistries) {
            if (!ownedMcpRegistries.remove(registry)) {
                continue;
            }
            try {
                registry.close();
            } catch (Exception e) {
                logger.warn("MCP server registry failed to close on shutdown; "
                        + "connections may leak: {}", e.getMessage(), e);
            }
        }
    }

    /**
     * Test hook: simulate the bookkeeping the {@link #handle} path performs
     * when it successfully starts a ServiceLoader-wired journal. Tests use
     * this to drive the shutdown path without running the full annotation
     * scan. Not part of the public API.
     */
    void trackOwnedJournalForTest(AtmosphereFramework framework,
                                  CoordinationJournal journal) {
        ownedJournals.add(new OwnedJournal(journal));
        installShutdownHook(framework);
    }

    /**
     * Stops every processor-owned journal that was started on the
     * {@link java.util.ServiceLoader} path. Called from the framework
     * {@link org.atmosphere.cpr.AtmosphereFrameworkListener#onPreDestroy
     * onPreDestroy} hook and safe to call repeatedly: the per-journal
     * {@link OwnedJournal#stopped} CAS guarantees {@code stop()} fires at
     * most once per journal. Exceptions thrown by a single journal are
     * logged at WARN and do not abort the loop — a single misbehaving
     * journal must not prevent the framework from shutting down cleanly or
     * block sibling journals from releasing their resources.
     *
     * <p>Package-private for direct exercise from
     * {@code CoordinatorProcessorJournalTest}.</p>
     */
    void stopOwnedJournals() {
        for (var owned : ownedJournals) {
            if (!owned.stopped.compareAndSet(false, true)) {
                continue;
            }
            try {
                owned.journal.stop();
            } catch (RuntimeException e) {
                logger.warn("CoordinationJournal {} failed to stop on framework "
                                + "shutdown; resources may leak: {}",
                        owned.journal.getClass().getName(), e.getMessage(), e);
            }
        }
    }

    /**
     * The plan policy the application published under
     * {@link #PLAN_POLICY_PROPERTY}, or {@code null}; a value of another type
     * is ignored with a warning.
     */
    static org.atmosphere.verifier.policy.Policy resolvePlanPolicy(AtmosphereFramework framework,
                                                                   String coordinatorName) {
        var published = framework.getAtmosphereConfig().properties().get(PLAN_POLICY_PROPERTY);
        if (published == null) {
            return null;
        }
        if (published instanceof org.atmosphere.verifier.policy.Policy policy) {
            return policy;
        }
        logger.warn("Coordinator '{}': {} holds a {}, not a Policy; plans are verified against the "
                + "fleet roster alone", coordinatorName, PLAN_POLICY_PROPERTY, published.getClass().getName());
        return null;
    }

    /**
     * Resolves the {@link CoordinationJournal} for this coordinator. Resolution
     * order:
     * <ol>
     *   <li>Bean bridged via {@link #COORDINATION_JOURNAL_PROPERTY} on
     *       {@code framework.getAtmosphereConfig().properties()} — this is how
     *       Spring Boot's auto-configuration injects a Spring-managed journal
     *       bean. The processor does <strong>not</strong> own its lifecycle.</li>
     *   <li>{@link java.util.ServiceLoader} provider on the classpath. The
     *       processor owns the lifecycle of providers it discovers this way.</li>
     *   <li>{@link CoordinationJournal#NOOP NOOP} fallback.</li>
     * </ol>
     */
    ResolvedJournal resolveJournal(AtmosphereFramework framework) {
        // 1. Externally-bridged (Spring bean, manual setProperty, etc.).
        var bridged = framework.getAtmosphereConfig()
                .properties().get(COORDINATION_JOURNAL_PROPERTY);
        if (bridged instanceof CoordinationJournal cj && cj != CoordinationJournal.NOOP) {
            logger.info("CoordinationJournal: {} (externally managed)",
                    cj.getClass().getName());
            return new ResolvedJournal(cj, true);
        }
        // 2. ServiceLoader fallback for plain-servlet / Quarkus deployments.
        try {
            var journal = ServiceLoader.load(CoordinationJournal.class)
                    .findFirst().orElse(CoordinationJournal.NOOP);
            if (journal != CoordinationJournal.NOOP) {
                logger.info("CoordinationJournal: {}", journal.getClass().getName());
            }
            return new ResolvedJournal(journal, false);
        } catch (Exception | ServiceConfigurationError e) {
            logger.warn("Failed to load CoordinationJournal provider: {}", e.getMessage(), e);
            return new ResolvedJournal(CoordinationJournal.NOOP, false);
        }
    }

    /** The {@link ResultEvaluator}s of one coordinator, each {@linkplain ResultEvaluator#attach attached} to its application. */
    private List<ResultEvaluator> resolveEvaluators(org.atmosphere.ai.AiEnvironment aiEnvironment) {
        var evaluators = new ArrayList<ResultEvaluator>();
        try {
            ServiceLoader.load(ResultEvaluator.class).forEach(evaluators::add);
        } catch (Exception | ServiceConfigurationError e) {
            logger.debug("No ResultEvaluator providers: {}", e.getMessage());
        }
        for (var evaluator : evaluators) {
            evaluator.attach(aiEnvironment);
        }
        return evaluators;
    }

    private List<AgentActivityListener> resolveActivityListeners() {
        var listeners = new ArrayList<AgentActivityListener>();
        try {
            ServiceLoader.load(AgentActivityListener.class).forEach(listeners::add);
        } catch (Exception | ServiceConfigurationError e) {
            logger.debug("No AgentActivityListener providers: {}", e.getMessage());
        }
        return listeners;
    }

    // --- Prompt method resolution ---

    private Method findPromptMethod(Class<?> clazz) {
        for (var method : clazz.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Prompt.class)) {
                return method;
            }
        }
        try {
            return SyntheticPrompt.class.getDeclaredMethod(
                    "onPrompt", String.class, StreamingSession.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Synthetic prompt method not found", e);
        }
    }

    static class SyntheticPrompt {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.stream(message);
        }
    }

    // --- Skill file loading ---

    // Package-private so CoordinatorSkillScopeConfinementTest can check a skill:
    // reference keeps its frontmatter.
    SkillFileParser loadSkillFile(String skillFilePath,
                                  String coordinatorName) {
        if (org.atmosphere.ai.prompt.PromptResolver.isManaged(skillFilePath)) {
            // prompt: prefix resolves a versioned, registry-managed prompt
            // (rollout unit = the coordinator name); fails closed on a missing
            // version, integrity mismatch, or unresolved template variable —
            // mirrors the @Agent path (Mode Parity, Invariant #7).
            return SkillFileParser.parse(org.atmosphere.ai.prompt.PromptResolver
                    .resolveSystemPrompt(skillFilePath, coordinatorName));
        }
        if (skillFilePath == null || skillFilePath.isBlank()) {
            var candidates = List.of(
                    "META-INF/skills/" + coordinatorName + "/SKILL.md",
                    "prompts/" + coordinatorName + ".md",
                    "prompts/" + coordinatorName + "-skill.md"
            );
            for (var candidate : candidates) {
                var content = loadClasspathResource(candidate);
                if (content != null) {
                    return SkillFileParser.parse(content);
                }
            }
            return null;
        }
        // skill: prefix loads from atmosphere-skills repo (classpath -> cache -> GitHub).
        // Raw form, as on the @Agent path: keeps the YAML frontmatter so a
        // scopeTier hint reaches the scope resolver (resolve() strips it);
        // SkillFileParser keeps the block out of systemPrompt().
        var content = org.atmosphere.ai.PromptLoader.resolveRaw(skillFilePath);
        if (content == null) {
            logger.warn("Skill file '{}' not found for coordinator '{}'",
                    skillFilePath, coordinatorName);
            return null;
        }
        return SkillFileParser.parse(content);
    }

    private String loadClasspathResource(String path) {
        try (var is = Thread.currentThread().getContextClassLoader()
                .getResourceAsStream(path)) {
            if (is == null) {
                return null;
            }
            try (var reader = new BufferedReader(
                    new InputStreamReader(is, StandardCharsets.UTF_8))) {
                var sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(line);
                }
                return sb.toString();
            }
        } catch (Exception e) {
            return null;
        }
    }

    // --- Protocol bridge registration ---

    /**
     * The protocol surfaces of {@code annotation} that answer with its
     * {@code responseAs}. Listing one without a {@code responseAs}, or the
     * OpenAI-compatible surface a coordinator does not serve, is a declaration
     * error: the surface would silently keep answering with text.
     */
    static java.util.Set<ProtocolSurface> typedSurfaces(Coordinator annotation, String coordinatorName) {
        var surfaces = annotation.responseAsOn();
        if (surfaces.length == 0) {
            return java.util.Set.of();
        }
        if (annotation.responseAs() == Void.class) {
            throw new IllegalArgumentException("@Coordinator '" + coordinatorName + "' lists responseAsOn "
                    + java.util.Arrays.toString(surfaces) + " but declares no responseAs");
        }
        var typed = java.util.EnumSet.copyOf(java.util.Arrays.asList(surfaces));
        if (typed.contains(ProtocolSurface.OPENAI)) {
            throw new IllegalArgumentException("@Coordinator '" + coordinatorName + "' lists responseAsOn "
                    + "OPENAI, but a coordinator serves no OpenAI-compatible surface");
        }
        return typed;
    }

    private void registerA2a(AtmosphereFramework framework, Coordinator annotation,
                             Object promptTarget,
                             Method promptMethod, Map<Class<?>, Object> promptInjectables,
                             AiPipeline pipeline, Class<?> responseType, String basePath,
                             List<String> guardrails, List<String> protocols) {
        if (!ClasspathDetector.hasA2a()) {
            return;
        }
        try {
            var registry = new org.atmosphere.a2a.registry.A2aRegistry();

            // Register a bridge that binds the coordinator's @Prompt parameters
            // as the web path does (the turn's fleet, the foundation primitives,
            // the AgentDirectory) with a collecting StreamingSession
            var bridge = new A2aCoordinatorBridge(promptTarget, promptMethod, promptInjectables);
            bridge.setPipeline(pipeline);
            bridge.setResponseType(responseType);
            var handleMethod = A2aCoordinatorBridge.class.getDeclaredMethod(
                    "handlePrompt",
                    org.atmosphere.a2a.runtime.TaskContext.class, String.class);
            registry.registerSkill("chat", "Chat",
                    "Natural language conversation",
                    List.of("chat", "nl"), handleMethod, bridge,
                    List.of(new org.atmosphere.a2a.registry.A2aRegistry.ParamEntry(
                            "message", "The message to process", true, String.class)));

            var a2aEndpoint = basePath + "/a2a";
            var description = annotation.description().isEmpty()
                    ? "Coordinator: " + annotation.name()
                    : annotation.description();
            var card = registry.buildAgentCard(annotation.name(), description,
                    annotation.version(), a2aEndpoint,
                    guardrails.isEmpty() ? null : guardrails);
            var a2aConfig = framework.getAtmosphereConfig();
            var a2aScheme = a2aConfig != null
                    ? a2aConfig.getInitParameter("org.atmosphere.a2a.securityScheme", "") : "";
            if (a2aConfig != null) {
                card = org.atmosphere.a2a.security.A2aCardSecurity.advertise(card, a2aScheme,
                        a2aConfig.getInitParameter("org.atmosphere.a2a.apiKeyHeader",
                                org.atmosphere.a2a.security.A2aCardSecurity.DEFAULT_API_KEY_HEADER));
            }
            var taskManager = new org.atmosphere.a2a.runtime.TaskManager();
            var protocolHandler =
                    new org.atmosphere.a2a.runtime.A2aProtocolHandler(
                            registry, taskManager, card);
            // Raw @AgentSkill handlers are invoked reflectively and never reach
            // AiPipeline's pre-admission loop; the framework reference lets the
            // handler resolve the installed governance chain.
            protocolHandler.setFramework(framework);
            // The A2A protocol is live on this framework — publish its bridge
            // so the admin plane reports reachable protocols (registre#22).
            org.atmosphere.ai.bridge.ProtocolBridgeRegistry.install(
                    framework.getAtmosphereConfig(),
                    new org.atmosphere.a2a.bridge.A2aProtocolBridge(framework));
            var a2aHandler =
                    new org.atmosphere.a2a.runtime.A2aHandler(protocolHandler);

            framework.addAtmosphereHandler(a2aEndpoint, a2aHandler,
                    new ArrayList<>());
            org.atmosphere.a2a.security.A2aCardSecurity.warnIfUnauthenticated(logger, a2aScheme,
                    a2aConfig != null && Boolean.parseBoolean(a2aConfig.getInitParameter(
                            "org.atmosphere.a2a.suppressAuthWarning", "false")),
                    a2aEndpoint, annotation.name());
            protocols.add("a2a");
        } catch (Exception e) {
            logger.warn("Failed to register A2A for coordinator '{}'",
                    annotation.name(), e);
        }
    }

    /**
     * Registers the coordinator's {@code @AiTool} methods as MCP tools.
     * The MCP endpoint is registered at {@code basePath + "/mcp"}.
     *
     * <p>All MCP type references live in {@code McpCoordinatorRegistration},
     * which is loaded reflectively only when {@link ClasspathDetector#hasMcp()}
     * succeeds — so samples that depend on {@code atmosphere-coordinator}
     * without the optional {@code atmosphere-mcp} dependency never link any
     * MCP symbols.</p>
     */
    private void registerMcp(AtmosphereFramework framework, Coordinator annotation,
                              ToolRegistry toolRegistry, String basePath,
                              List<String> guardrails, List<String> protocols) {
        if (!ClasspathDetector.hasMcp()) {
            return;
        }
        try {
            // Load the MCP bridge reflectively so CoordinatorProcessor.class
            // never carries symbolic references to org.atmosphere.mcp.* —
            // otherwise linking this class would NoClassDefFoundError on
            // samples that omit the optional atmosphere-mcp dependency.
            var bridge = Class.forName(
                    "org.atmosphere.coordinator.processor.McpCoordinatorRegistration",
                    true, Thread.currentThread().getContextClassLoader());
            var register = bridge.getDeclaredMethod("register",
                    AtmosphereFramework.class, String.class, String.class,
                    ToolRegistry.class, String.class,
                    List.class, List.class);
            register.setAccessible(true);
            register.invoke(null, framework, annotation.name(), annotation.version(),
                    toolRegistry, basePath + "/mcp", guardrails, protocols);
        } catch (ClassNotFoundException e) {
            logger.debug("MCP bridge class not loadable; skipping MCP registration for coordinator '{}'",
                    annotation.name());
        } catch (ReflectiveOperationException e) {
            var cause = e.getCause() != null ? e.getCause() : e;
            logger.warn("Failed to register MCP endpoint for coordinator '{}': {}",
                    annotation.name(), cause.getMessage());
        }
    }

    /**
     * Registers an AG-UI endpoint that bridges the coordinator's {@code @Prompt}
     * method into the AG-UI SSE protocol. The endpoint is registered at
     * {@code basePath + "/agui"}.
     */
    private void registerAgUi(AtmosphereFramework framework,
                               Object promptTarget, Method promptMethod,
                               String basePath, AiPipeline pipeline, Class<?> responseType,
                               Map<Class<?>, Object> promptInjectables, List<String> protocols) {
        if (!ClasspathDetector.hasAgUi()) {
            return;
        }
        try {
            var bridge = new AgUiCoordinatorBridge(promptTarget, promptMethod, promptInjectables, pipeline,
                    responseType);
            var actionMethod = AgUiCoordinatorBridge.class.getDeclaredMethod(
                    "onAction",
                    org.atmosphere.agui.runtime.RunContext.class,
                    StreamingSession.class);

            var handler = new org.atmosphere.agui.runtime.AgUiHandler(
                    bridge, actionMethod, pipeline);
            framework.addAtmosphereHandler(basePath + "/agui", handler, new ArrayList<>());
            protocols.add("ag-ui");
            org.atmosphere.ai.bridge.ProtocolBridgeRegistry.install(
                    framework.getAtmosphereConfig(),
                    new org.atmosphere.agui.bridge.AgUiProtocolBridge(framework));
            logger.debug("AG-UI endpoint registered at {}/agui", basePath);
        } catch (Exception e) {
            logger.warn("Failed to register AG-UI endpoint for coordinator: {}",
                    e.getMessage());
        }
    }

    /**
     * Bridge between the coordinator's {@code @Prompt} method and the AG-UI
     * {@link org.atmosphere.agui.runtime.RunContext}-based action protocol.
     */
    static class AgUiCoordinatorBridge {
        private final org.atmosphere.ai.processor.PromptMethodInvoker promptInvoker;
        private final Map<Class<?>, Object> injectables;
        private final AiPipeline pipeline;
        private final Class<?> responseType;

        AgUiCoordinatorBridge(Object promptTarget, Method promptMethod,
                              Map<Class<?>, Object> injectables, AiPipeline pipeline) {
            this(promptTarget, promptMethod, injectables, pipeline, null);
        }

        /**
         * @param responseType the structured type the AG-UI surface answers
         *                     with, or {@code null} for text
         */
        AgUiCoordinatorBridge(Object promptTarget, Method promptMethod,
                              Map<Class<?>, Object> injectables, AiPipeline pipeline,
                              Class<?> responseType) {
            // Shared @Prompt dispatch seam: the same parameter binding (the
            // fleet bound to the turn, the injectables, @SandboxTool scope) as
            // the web path (Mode Parity #7).
            this.promptInvoker = org.atmosphere.ai.processor.PromptMethodInvoker
                    .forMethod(promptTarget, promptMethod);
            this.injectables = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(injectables));
            this.pipeline = pipeline;
            this.responseType = responseType;
        }

        @SuppressWarnings("unused") // invoked reflectively by AgUiHandler
        public void onAction(org.atmosphere.agui.runtime.RunContext context,
                             StreamingSession wireSession) {
            var session = org.atmosphere.agui.runtime.AgUiHandler.typedSession(
                    pipeline, context, wireSession, responseType);
            var message = context.lastUserMessage();
            if (message != null && !message.isBlank()) {
                // The coordinator's scope admits the user's message before
                // @Prompt runs; a breach streams it, rendering the redirect.
                var admission = pipeline != null
                        ? pipeline.admitScope(
                                org.atmosphere.agui.runtime.AgUiHandler.conversationId(context), message)
                        : java.util.Optional.<AiPipeline.AdmittedScope>empty();
                try {
                    if (pipeline != null && admission.isEmpty()) {
                        session.stream(message);
                        return;
                    }
                    promptInvoker.invoke(message, session, null, injectables);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    session.error(e.getCause() != null ? e.getCause() : e);
                } catch (Exception e) {
                    session.error(e);
                } finally {
                    admission.ifPresent(AiPipeline.AdmittedScope::close);
                }
            } else {
                session.complete();
            }
        }
    }

    /**
     * Bridge between the coordinator's {@code @Prompt} method and the A2A
     * protocol. Binds the coordinator's prompt parameters as the web path does
     * (the {@link AgentFleet} bound to the turn and the other injectables)
     * with a collecting {@link StreamingSession}.
     */
    static class A2aCoordinatorBridge implements org.atmosphere.a2a.runtime.PipelineBackedSkill {
        private final org.atmosphere.ai.processor.PromptMethodInvoker promptInvoker;
        private final Map<Class<?>, Object> injectables;
        private volatile AiPipeline pipeline;
        private volatile Class<?> responseType;

        A2aCoordinatorBridge(Object promptTarget, Method promptMethod,
                             Map<Class<?>, Object> injectables) {
            // Shared @Prompt dispatch seam, as on the AG-UI bridge above.
            this.promptInvoker = org.atmosphere.ai.processor.PromptMethodInvoker
                    .forMethod(promptTarget, promptMethod);
            this.injectables = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(injectables));
        }

        void setPipeline(AiPipeline pipeline) {
            this.pipeline = pipeline;
        }

        /**
         * Set the structured type the A2A surface answers with, or
         * {@code null} for text.
         */
        void setResponseType(Class<?> responseType) {
            this.responseType = responseType;
        }

        @SuppressWarnings("unused") // invoked reflectively by A2aProtocolHandler
        public void handlePrompt(org.atmosphere.a2a.runtime.TaskContext taskCtx,
                                 String message) {
            if (message == null || message.isBlank()) {
                taskCtx.fail("Empty message");
                return;
            }

            // Fast-path: A2A protocol approval responses ("/__approval/<id>/approve")
            // route through the pipeline's ApprovalRegistry so the parked VT from
            // a previous @RequiresApproval tool call resumes. Without this, every
            // approval-shaped message on A2A would be dispatched as a new prompt
            // and the waiting VT would time out.
            // A human-input answer (/__approval/hin_...) is never a prompt,
            // whatever becomes of it.
            if (org.atmosphere.ai.approval.ApprovalRegistry.isApprovalMessage(message)
                    && ((pipeline != null && pipeline.tryResolveApproval(message,
                                    org.atmosphere.a2a.runtime.A2aStreamCollector.caller(taskCtx)))
                            || org.atmosphere.ai.human.HumanInputs.isHumanInputMessage(message))) {
                taskCtx.complete("");
                return;
            }
            if (org.atmosphere.ai.approval.ApprovalRegistry.isApprovalMessage(message)) {
                // Answered already, expired, or parked by another context: not a prompt either.
                taskCtx.fail("No approval of this id is waiting in this context: "
                        + "answer with the contextId of the task that asked");
                return;
            }

            var collector = new A2aCoordinatorCollector(taskCtx, pipeline, responseType);
            // The coordinator's scope admits the user's message before @Prompt
            // runs; a breach streams it, rendering the redirect or the denial.
            var admission = pipeline != null
                    ? pipeline.admitScope(taskCtx.taskId(), message)
                    : java.util.Optional.<AiPipeline.AdmittedScope>empty();
            try {
                if (pipeline != null && admission.isEmpty()) {
                    collector.stream(message);
                    collector.awaitAndFinalize(120_000L);
                    return;
                }
                promptInvoker.invoke(message, collector, null, injectables);
                collector.awaitAndFinalize(120_000L);
            } catch (java.lang.reflect.InvocationTargetException e) {
                var cause = e.getCause() != null ? e.getCause() : e;
                taskCtx.fail(cause.getMessage());
            } catch (Exception e) {
                taskCtx.fail(e.getMessage());
            } finally {
                admission.ifPresent(AiPipeline.AdmittedScope::close);
            }
        }
    }

    /**
     * Thin nested alias over
     * {@link org.atmosphere.a2a.runtime.A2aStreamCollector}, kept only so
     * call sites inside this file can write {@code new A2aCoordinatorCollector(...)}
     * without importing the fully-qualified shared base. The real concurrency,
     * finalization, and error semantics live in the shared base — previously
     * this class and {@code AgentProcessor.A2aStreamCollector} were
     * copy-paste clones with divergent thread-safety.
     */
    static final class A2aCoordinatorCollector extends org.atmosphere.a2a.runtime.A2aStreamCollector {
        A2aCoordinatorCollector(org.atmosphere.a2a.runtime.TaskContext taskCtx,
                                AiPipeline pipeline, Class<?> responseType) {
            super(taskCtx, pipeline, responseType);
        }
    }

    /**
     * Wire the v0.5 foundation primitives (AgentState, AgentIdentity,
     * AgentWorkspace) into the @Coordinator's injectables so @Prompt /
     * @AiTool methods can declare the SPI types as parameters. Same
     * per-agent-root layout as {@code AgentProcessor.buildFoundationPrimitives}
     * and non-fatal on failure — the coordinator still boots, the missing
     * primitive simply won't be injectable.
     */
    private void wireFoundationPrimitives(String coordinatorName,
                                          java.util.Map<Class<?>, Object> injectables) {
        var workspaceRoot = System.getProperty("atmosphere.workspace.root");
        if (workspaceRoot == null) {
            workspaceRoot = System.getenv("ATMOSPHERE_WORKSPACE_ROOT");
        }
        if (workspaceRoot == null) {
            workspaceRoot = System.getProperty("user.home") + "/.atmosphere/workspace";
        }
        try {
            var root = java.nio.file.Path.of(workspaceRoot)
                    .resolve("coordinators").resolve(coordinatorName);
            java.nio.file.Files.createDirectories(root);
            var state = new org.atmosphere.ai.state.FileSystemAgentState(root);
            injectables.put(org.atmosphere.ai.state.AgentState.class, state);
            injectables.put(org.atmosphere.ai.state.FileSystemAgentState.class, state);
        } catch (Exception e) {
            logger.warn("AgentState not wired for coordinator '{}': {}",
                    coordinatorName, e.getMessage());
        }

        try {
            var credentials = org.atmosphere.ai.identity.AtmosphereEncryptedCredentialStore
                    .withFreshKey();
            var identity = new org.atmosphere.ai.identity.InMemoryAgentIdentity(credentials);
            injectables.put(org.atmosphere.ai.identity.AgentIdentity.class, identity);
            injectables.put(org.atmosphere.ai.identity.CredentialStore.class, credentials);
        } catch (Exception e) {
            logger.warn("AgentIdentity not wired for coordinator '{}': {}",
                    coordinatorName, e.getMessage());
        }

        try {
            var loader = new org.atmosphere.ai.workspace.AgentWorkspaceLoader();
            var adapters = loader.adapters();
            if (!adapters.isEmpty()) {
                injectables.put(org.atmosphere.ai.workspace.AgentWorkspace.class,
                        adapters.get(0));
            }
        } catch (Exception e) {
            logger.warn("AgentWorkspace not wired for coordinator '{}': {}",
                    coordinatorName, e.getMessage());
        }
    }

    private void wireChannelBridge(String coordinatorName,
                                   CommandRouter commandRouter, Object instance,
                                   String systemPrompt, AiPipeline pipeline,
                                   List<String> channels, List<String> protocols) {
        if (!ClasspathDetector.hasChannels()) {
            return;
        }
        try {
            var bridgeClass = Class.forName(
                    "org.atmosphere.channels.ChannelAiBridge");
            var registerMethod = bridgeClass.getMethod("registerAgent",
                    String.class, Object.class, Object.class,
                    String.class, Object.class, List.class);
            registerMethod.invoke(null, coordinatorName, commandRouter,
                    instance, systemPrompt, pipeline, channels);
            protocols.add("channels");
        } catch (ClassNotFoundException ex) {
            logger.trace("Channels not available", ex);
        } catch (Exception e) {
            logger.warn("Failed to wire channel bridge for coordinator '{}'",
                    coordinatorName, e);
        }
    }
}
