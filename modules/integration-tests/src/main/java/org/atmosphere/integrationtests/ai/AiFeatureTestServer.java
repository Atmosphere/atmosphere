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
package org.atmosphere.integrationtests.ai;

import org.atmosphere.ai.SummarizingStrategy;
import org.atmosphere.ai.TokenWindowStrategy;
import org.atmosphere.ai.processor.AiEndpointProcessor;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Embedded Jetty server with all AI feature test endpoints registered.
 * Used by Playwright E2E tests via exec:java.
 */
public class AiFeatureTestServer {

    private static final Logger logger = LoggerFactory.getLogger(AiFeatureTestServer.class);

    @SuppressWarnings("try")
    public static void main(String[] args) throws Exception {
        int port = Integer.getInteger("server.port", 8090);

        // Every handler is registered BEFORE start(), and start() initialises the framework
        // before Jetty accepts a connection: the Playwright fixture treats the first HTTP
        // response as "ready", and a request that raced handler registration used to find
        // no /ai/* mapping at all.
        try (var server = new EmbeddedAtmosphereServer()
                .withPort(port)
                .withInitOnStart()
                .withInitParam(ApplicationConfig.ANNOTATION_PACKAGE, "NONE")
                .withInitParam(ApplicationConfig.WEBSOCKET_SUPPORT, "true")) {
            var framework = server.getFramework();

            // Register AI test handlers
            framework.addAtmosphereHandler("/ai/filters", new FilterTestHandler());
            framework.addAtmosphereHandler("/ai/fanout", new FanOutTestHandler());
            framework.addAtmosphereHandler("/ai/cache", new CacheTestHandler());
            framework.addAtmosphereHandler("/ai/routing", new RoutingTestHandler());
            framework.addAtmosphereHandler("/ai/budget", new BudgetTestHandler());
            // Predictable-AI primitives — three framework-level capabilities
            // that close gaps Bonér's "Herding LLMs" deck flagged for
            // distributed-system reliability. Each handler exercises the full
            // AiPipeline session-decorator stack so the e2e specs see the
            // wire-level effect, not a unit-test stub.
            framework.addAtmosphereHandler("/ai/budget-circuit-breaker",
                    new BudgetCircuitBreakerTestHandler());
            framework.addAtmosphereHandler("/ai/confidence-elicitation",
                    new ConfidenceElicitationTestHandler());
            // LLM_CLASSIFIER injection tier over a DecisionModel: RAG documents
            // screened through SafetyContextProvider on the AiStreamingSession path.
            framework.addAtmosphereHandler("/ai/decision", new DecisionModelTestHandler());
            // Intent routing in front of the LLM: one Question.Choice over the
            // routes. /ai/intent serves the AiPipeline path; the @AiEndpoint path
            // is a real annotated endpoint, registered by AiEndpointProcessor
            // once the framework has initialised (annotation scanning is off on
            // this server) and before Jetty accepts a connection.
            framework.addAtmosphereHandler("/ai/intent", new IntentRoutingTestHandler());
            framework.getAtmosphereConfig().startupHook(started -> new AiEndpointProcessor()
                    .handle(started, annotated(IntentRoutingTestEndpoint.class)));
            // A @Prompt body that asks the person a typed question through its
            // HumanDesk, answered or declined on the same connection.
            framework.getAtmosphereConfig().startupHook(started -> new AiEndpointProcessor()
                    .handle(started, annotated(HumanInputTestEndpoint.class)));
            // A question that outlives its turn parks the durable run: durable
            // runs on (SQLite journal) with park timers, and a principal for
            // the parked endpoint's connections (an anonymous run never parks).
            var parkedRuns = ParkedRunsWiring.install(framework.getAtmosphereConfig());
            framework.interceptor(new TestPrincipalInterceptor(ParkedHumanInputTestEndpoint.PATH));
            framework.getAtmosphereConfig().startupHook(started -> new AiEndpointProcessor()
                    .handle(started, annotated(ParkedHumanInputTestEndpoint.class)));
            // The Playwright fixture stops the server with SIGTERM: main never
            // leaves join(), so what it created is closed from here.
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                parkedRuns.uninstall();
                try {
                    server.close();
                } catch (Exception e) {
                    logger.warn("Stopping the server failed: {}", e.toString());
                }
                parkedRuns.close();
            }, "ai-feature-test-server-shutdown"));
            framework.addAtmosphereHandler("/ai/passivation",
                    new PassivationTestHandler());
            framework.addAtmosphereHandler("/ai/cache-coalescing", new CacheCoalescingTestHandler());
            framework.addAtmosphereHandler("/ai/cost-routing", new CostLatencyRoutingTestHandler());
            framework.addAtmosphereHandler("/ai/combined-cost-cache", new CombinedCostCacheTestHandler());
            framework.addAtmosphereHandler("/ai/classroom/math", new ClassroomTestHandler("math"));
            framework.addAtmosphereHandler("/ai/classroom/code", new ClassroomTestHandler("code"));
            framework.addAtmosphereHandler("/ai/memory", new ConversationMemoryTestHandler(20));
            framework.addAtmosphereHandler("/ai/error-recovery", new ErrorRecoveryTestHandler());
            framework.addAtmosphereHandler("/ai/events", new AiEventTestHandler());
            framework.addAtmosphereHandler("/ai/identity", new IdentityTestHandler());
            framework.addAtmosphereHandler("/ai/memory-token-window",
                    new MemoryStrategyTestHandler(new TokenWindowStrategy(200)));
            framework.addAtmosphereHandler("/ai/memory-summarizing",
                    new MemoryStrategyTestHandler(new SummarizingStrategy(4)));
            framework.addAtmosphereHandler("/ai/multimodal", new MultiModalTestHandler());
            framework.addAtmosphereHandler("/ai/cache-hint", new CacheHintTestHandler());
            framework.addAtmosphereHandler("/ai/embedding", new EmbeddingTestHandler());
            framework.addAtmosphereHandler("/ai/retry-policy", new RetryPolicyTestHandler());
            framework.addAtmosphereHandler("/ai/structured-output", new StructuredOutputTestHandler());
            framework.addAtmosphereHandler("/ai/tool-call-delta", new ToolCallDeltaTestHandler());
            framework.addAtmosphereHandler("/ai/jfr-observability",
                    new JfrObservabilityTestHandler());
            framework.addAtmosphereHandler("/ai/tool-permission",
                    new ToolPermissionTestHandler());
            framework.addAtmosphereHandler("/ai/coordinator-first-run",
                    new CoordinatorFirstRunTestHandler());
            framework.addAtmosphereHandler("/ai/episodic-memory",
                    new EpisodicMemoryTestHandler());
            // Runtime-truth capability reflection — enumerates every
            // AgentRuntime discovered via ServiceLoader on this classpath,
            // used by ai-tool-call-delta.spec.ts for the Gap #8 negative
            // capability assertion. See CapabilitiesTestHandler javadoc for
            // why only Built-in is discoverable in this module.
            framework.addAtmosphereHandler("/ai/capabilities", new CapabilitiesTestHandler());
            framework.addAtmosphereHandler("/ai/lifecycle-listener", new LifecycleListenerTestHandler());
            framework.addAtmosphereHandler("/ai/models", new ModelsTestHandler());
            framework.addAtmosphereHandler("/ai/hitl-real", new HitlApprovalTestHandler());
            framework.addAtmosphereHandler("/ai/cache-skip", new CacheSkipTestHandler());
            framework.addAtmosphereHandler("/ai/hitl-cross-session", new HitlCrossSessionTestHandler());
            framework.addAtmosphereHandler("/ai/gap-coverage", new AiGapCoverageTestHandler());
            // Wire-level ExecutionHandle.cancel() regression matrix (5 rows):
            // Built-in exercises the real runtime stream-close path; the
            // framework rows exercise the handler/session/wire contract via
            // ExecutionHandle.Settable since those runtime modules are not on
            // the integration-tests classpath. Semantic Kernel and Embabel
            // are intentionally excluded — both no-op cancel by design.
            framework.addAtmosphereHandler("/ai/cancel/built-in",
                    new CancelTestHandler("built-in"));
            framework.addAtmosphereHandler("/ai/cancel/spring-ai",
                    new CancelTestHandler("spring-ai"));
            framework.addAtmosphereHandler("/ai/cancel/langchain4j",
                    new CancelTestHandler("langchain4j"));
            framework.addAtmosphereHandler("/ai/cancel/adk",
                    new CancelTestHandler("adk"));
            framework.addAtmosphereHandler("/ai/cancel/koog",
                    new CancelTestHandler("koog"));
            // Real-LLM tier: only wired when LLM_MODE indicates a live provider.
            // Keeps the default fake-mode test matrix free of network dependencies.
            var llmMode = System.getenv().getOrDefault("LLM_MODE", "fake");
            if (llmMode.startsWith("real-")) {
                framework.addAtmosphereHandler("/ai/real/chat",
                        new org.atmosphere.integrationtests.ai.real.RealLlmChatTestHandler());
                framework.addAtmosphereHandler("/ai/real/decision",
                        new org.atmosphere.integrationtests.ai.real.RealLlmDecisionTestHandler());
                logger.info("Real-LLM handlers registered at /ai/real/chat, /ai/real/decision (LLM_MODE={})",
                        llmMode);
            }

            server.start();

            logger.info("AI Feature Test Server started on port {}", server.getPort());
            logger.info("Endpoints: /ai/filters, /ai/fanout, /ai/cache, /ai/routing, /ai/budget, "
                    + "/ai/cache-coalescing, /ai/cost-routing, /ai/combined-cost-cache, "
                    + "/ai/classroom/math, /ai/classroom/code, /ai/memory, /ai/error-recovery, "
                    + "/ai/events, /ai/identity, /ai/memory-token-window, /ai/memory-summarizing, "
                    + "/ai/multimodal, /ai/cache-hint, /ai/embedding, /ai/decision, /ai/intent, "
                    + IntentRoutingTestEndpoint.PATH + ", " + HumanInputTestEndpoint.PATH + ", "
                    + ParkedHumanInputTestEndpoint.PATH);

            Thread.currentThread().join();
        }
    }

    /**
     * {@code AnnotationHandler.handle} takes a {@code Class<Object>}, the type
     * the annotation scanner hands it; an endpoint class literal needs the
     * unchecked widening the scanner does.
     */
    @SuppressWarnings("unchecked")
    private static Class<Object> annotated(Class<?> endpoint) {
        return (Class<Object>) endpoint;
    }
}
