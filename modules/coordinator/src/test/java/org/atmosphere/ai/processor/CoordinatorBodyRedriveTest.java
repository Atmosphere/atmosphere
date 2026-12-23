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
import org.atmosphere.ai.AiInterceptor;
import org.atmosphere.ai.ExecutionHandle;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.resume.DurableRunConfig;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.RunReattachSupport;
import org.atmosphere.ai.resume.RunRegistryHolder;
import org.atmosphere.config.managed.AnnotatedLifecycle;
import org.atmosphere.container.BlockingIOCometSupport;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.coordinator.fleet.AgentProxy;
import org.atmosphere.coordinator.fleet.AgentResult;
import org.atmosphere.coordinator.fleet.DefaultAgentFleet;
import org.atmosphere.coordinator.fleet.DefaultAgentProxy;
import org.atmosphere.coordinator.journal.InMemoryCoordinationJournal;
import org.atmosphere.coordinator.journal.JournalingAgentFleet;
import org.atmosphere.coordinator.plan.NamedPlan;
import org.atmosphere.coordinator.plan.PlanSupport;
import org.atmosphere.coordinator.transport.AgentTransport;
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
import org.atmosphere.util.ExecutorsFactory;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.policy.ControlFlowMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A {@code @Coordinator}-shaped endpoint on a durable journal whose turn dies
 * after its first agent call committed: when the client reconnects with the
 * run's id, the {@code @Prompt} body runs again on the node that takes the run
 * over, the committed agent call is taken from the journal, and only the agent
 * the crash never reached is called.
 */
// Real AtmosphereResourceImpl connections through the deprecated 6-arg constructor,
// as the AI module's endpoint tests do: no non-deprecated public constructor builds
// a standalone resource for a unit test.
@SuppressWarnings("deprecation")
class CoordinatorBodyRedriveTest {

    static final String PATH = "/ai/durable-coordinator";

    private EffectJournal journal;
    private Node crashedNode;
    private Node takingOver;

    @BeforeEach
    void setUp() {
        PlanEndpoint.reset();
        journal = new InMemoryEffectJournal();
        // The node the run started on: its lease lapses at once, as a dead node's does.
        crashedNode = new Node(journal, "node-a", Duration.ofMillis(1), false);
        takingOver = new Node(journal, "node-b", Duration.ofMinutes(5), true);
    }

    @AfterEach
    void tearDown() {
        PlanEndpoint.release();
        takingOver.close();
        crashedNode.close();
    }

    @Test
    void theAgentCallCommittedBeforeTheCrashIsNotMadeAgainOnResume() throws Exception {
        var firstAgents = new Agents("node-a");
        var handler = crashedNode.deploy(firstAgents);
        assertTrue(handler.dispatchPrompt(crashedNode.connection("alice"), "AI fitness apps"));
        var runId = PlanEndpoint.awaitCrash();
        assertEquals(List.of("research-agent"), firstAgents.calls, "the first drive reached the research agent");
        assertTrue(journal.fold(runId).stream().anyMatch(r -> r.kind() == EffectKind.AGENT_CALL
                && r.status() == EffectStatus.COMMITTED), "its call was committed before the crash");
        // Past the crashed node's lease.
        Thread.sleep(20);

        var resumedAgents = new Agents("node-b");
        var resumedHandler = takingOver.deploy(resumedAgents);
        takingOver.reconnect(resumedHandler, "reconnected-1", "alice", runId);

        awaitThat(() -> PlanEndpoint.INVOCATIONS.size() == 2 && PlanEndpoint.written.size() == 1,
                "the reconnect ran the @Prompt body again to its end");
        var again = PlanEndpoint.INVOCATIONS.get(1);
        assertEquals(runId, again.runId(), "the body runs again under the crashed run's id");
        assertTrue(again.replayMode(), "its session carries the run's replay-mode scope");
        assertEquals(List.of("writer-agent"), resumedAgents.calls,
                "the committed research call is replayed, only the writer is called");
        assertEquals("report on research-agent answered 'AI fitness apps' on node-a", PlanEndpoint.written.get(0),
                "the writer got the research result recorded by the first drive, not one made on node-b");
        awaitThat(() -> journal.fold(runId).stream().filter(r -> r.kind() == EffectKind.AGENT_CALL
                && r.status() == EffectStatus.COMMITTED).count() == 2, "the writer's call is committed too");
    }

    /**
     * The same research-then-write flow declared as a verified plan the
     * {@code @Prompt} body runs by name: the turn dies while the writer is
     * being called, after the research step committed; on the node that
     * takes the run over the plan runs again, the research step is replayed
     * from the journal and only the writer is called.
     */
    @Test
    void aNamedPlanResumesAfterItsFirstDelegateWithoutCallingItAgain() throws Exception {
        var firstAgents = new Agents("node-a", true);
        var handler = crashedNode.deployOrchestrated(firstAgents);
        assertTrue(handler.dispatchPrompt(crashedNode.connection("alice"), "AI fitness apps"));
        var runId = PlanEndpoint.awaitCrash();
        assertEquals(List.of("research-agent", "writer-agent"), firstAgents.calls,
                "the first drive died while the writer was being called");
        assertEquals(1, journal.fold(runId).stream().filter(r -> r.kind() == EffectKind.AGENT_CALL
                && r.status() == EffectStatus.COMMITTED).count(), "only the research call was committed");
        // Past the crashed node's lease.
        Thread.sleep(20);

        var resumedAgents = new Agents("node-b", false);
        var resumedHandler = takingOver.deployOrchestrated(resumedAgents);
        takingOver.reconnect(resumedHandler, "reconnected-1", "alice", runId);

        awaitThat(() -> PlanEndpoint.INVOCATIONS.size() == 2 && PlanEndpoint.written.size() == 1,
                "the reconnect ran the @Prompt body, and its plan, again to its end");
        var again = PlanEndpoint.INVOCATIONS.get(1);
        assertEquals(runId, again.runId(), "the body runs again under the crashed run's id");
        assertTrue(again.replayMode(), "its session carries the run's replay-mode scope");
        assertEquals(List.of("writer-agent"), resumedAgents.calls,
                "the committed research call is replayed, only the writer is called");
        assertEquals("completed: report on research-agent answered 'AI fitness apps' on node-a",
                PlanEndpoint.written.get(0),
                "the plan completed and its writer got the research result of the first drive");
        awaitThat(() -> journal.fold(runId).stream().filter(r -> r.kind() == EffectKind.AGENT_CALL
                && r.status() == EffectStatus.COMMITTED).count() == 2, "the writer's call is committed too");
        awaitThat(() -> journal.fold(runId).stream().filter(r -> r.kind() == EffectKind.PLAN_STEP
                && r.status() == EffectStatus.COMMITTED).count() == 2, "both plan steps are settled");
    }

    /** Agents answering from their arguments and the node they run on, recording each dispatch. */
    static final class Agents implements AgentTransport {
        final List<String> calls = new CopyOnWriteArrayList<>();
        private final String node;
        /** Whether this node dies while the writer is being called, the way a crashed process leaves it. */
        private final boolean crashOnWriter;

        Agents(String node) {
            this(node, false);
        }

        Agents(String node, boolean crashOnWriter) {
            this.node = node;
            this.crashOnWriter = crashOnWriter;
        }

        @Override
        public AgentResult send(String agentName, String skill, Map<String, Object> args) {
            calls.add(agentName);
            if (crashOnWriter && agentName.equals("writer-agent")) {
                PlanEndpoint.crashed.countDown();
                try {
                    PlanEndpoint.released.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new AgentResult(agentName, skill, "the node is gone", Map.of(), Duration.ZERO, false);
            }
            var text = agentName.equals("writer-agent")
                    ? "report on " + args.get("research")
                    : agentName + " answered '" + args.get("q") + "' on " + node;
            return new AgentResult(agentName, skill, text, Map.of(), Duration.ZERO, true);
        }

        @Override
        public void stream(String agentName, String skill, Map<String, Object> args,
                           Consumer<String> onToken, Runnable onComplete) {
            onComplete.run();
        }

        @Override
        public boolean isAvailable() {
            return true;
        }
    }

    /**
     * Research, then write: the first invocation dies between the two, the
     * way a process that crashed leaves the run.
     */
    @AiEndpoint(path = PATH)
    public static final class PlanEndpoint {

        record Invocation(String runId, boolean replayMode) {
        }

        static final List<Invocation> INVOCATIONS = new CopyOnWriteArrayList<>();
        static final List<String> written = new CopyOnWriteArrayList<>();
        static volatile CountDownLatch crashed = new CountDownLatch(1);
        static volatile CountDownLatch released = new CountDownLatch(1);

        static void reset() {
            released.countDown();
            INVOCATIONS.clear();
            written.clear();
            crashed = new CountDownLatch(1);
            released = new CountDownLatch(1);
        }

        static void release() {
            released.countDown();
        }

        static String awaitCrash() throws InterruptedException {
            if (!crashed.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("the first run never reached its crash");
            }
            return INVOCATIONS.get(0).runId();
        }

        @Prompt
        public void onPrompt(String message, AgentFleet fleet, StreamingSession session) throws InterruptedException {
            var scope = DurableRunContext.of(session);
            INVOCATIONS.add(new Invocation(session.runId().orElseThrow(), scope != null && scope.replayMode()));
            var research = fleet.agent("research-agent").call("web_search", Map.of("q", message));
            if (INVOCATIONS.size() == 1) {
                crashed.countDown();
                released.await(30, TimeUnit.SECONDS);
                return;
            }
            var report = fleet.agent("writer-agent").call("write_report", Map.of("research", research.text()));
            written.add(report.text());
            session.stream(report.text());
        }
    }

    /** Research, then write, as a plan the fleet runs by name. */
    @AiEndpoint(path = PATH)
    public static final class OrchestratedEndpoint {

        static final String PLAN = "research-then-write";

        static NamedPlan plan() {
            return new NamedPlan(PLAN, Workflow.of("Research, then write")
                    .delegate("research-agent", "web_search", Map.of("q", Workflow.ref("input.q")), "research")
                    .delegate("writer-agent", "write_report", Map.of("research", Workflow.ref("research")), "report")
                    .build(), ControlFlowMode.LINEAR_ONLY);
        }

        @Prompt
        public void onPrompt(String message, AgentFleet fleet, StreamingSession session) {
            var scope = DurableRunContext.of(session);
            PlanEndpoint.INVOCATIONS.add(new PlanEndpoint.Invocation(session.runId().orElseThrow(),
                    scope != null && scope.replayMode()));
            var outcome = fleet.execute(PLAN, Map.of("q", message), session);
            if (PlanEndpoint.INVOCATIONS.size() == 1) {
                // The crashed node's drive, released when the test ends.
                return;
            }
            var text = (outcome.completed() ? "completed: " : "failed: ")
                    + outcome.binding("report", String.class).orElse(outcome.reason());
            PlanEndpoint.written.add(text);
            session.stream(text);
        }
    }

    /** One application serving the endpoint durably, its runs journaled in a shared journal. */
    private static final class Node implements AutoCloseable {
        private final AtmosphereConfig config;
        private final DefaultBroadcasterFactory factory;
        private final Broadcaster room;
        private final List<AiEndpointHandler> handlers = new CopyOnWriteArrayList<>();
        // The node's spine: close() stops the lease renewal of a drive the test left running.
        private final DurableRunSpine spine;

        /** A node renewing its live drives' leases ({@code renewsLeases}), or one that crashed and does not. */
        Node(EffectJournal journal, String owner, Duration leaseTtl, boolean renewsLeases) {
            RunRegistryHolder.reset();
            config = new AtmosphereFramework().getAtmosphereConfig();
            factory = new DefaultBroadcasterFactory();
            factory.configure(DefaultBroadcaster.class, "NEVER", config);
            config.framework().setBroadcasterFactory(factory);
            room = factory.get(DefaultBroadcaster.class, PATH + "/" + UUID.randomUUID());
            spine = new DurableRunSpine(journal,
                    new DurableRunConfig(true, leaseTtl, true), owner, null,
                    renewsLeases ? DurableRunSpine.LeaseTicker.VIRTUAL_THREAD : (tick, period) -> () -> { });
            DurableRuns.of(config).install(spine);
        }

        /** The endpoint with the fleet a coordinator gets: journaling over the default fleet. */
        AiEndpointHandler deploy(Agents agents) throws Exception {
            return deploy(agents, new PlanEndpoint(), PlanSupport.none());
        }

        /** The endpoint whose fleet runs {@link OrchestratedEndpoint#plan()} by name, as a coordinator's does. */
        AiEndpointHandler deployOrchestrated(Agents agents) throws Exception {
            return deploy(agents, new OrchestratedEndpoint(),
                    PlanSupport.of("ceo", null, null).withPlans(List.of(OrchestratedEndpoint.plan())));
        }

        private AiEndpointHandler deploy(Agents agents, Object endpoint, PlanSupport planSupport) throws Exception {
            var proxies = new LinkedHashMap<String, AgentProxy>();
            for (var name : List.of("research-agent", "writer-agent")) {
                proxies.put(name, new DefaultAgentProxy(name, "1.0.0", 1, true, agents));
            }
            AgentFleet fleet = new JournalingAgentFleet(new DefaultAgentFleet(proxies).withPlanSupport(planSupport),
                    new InMemoryCoordinationJournal(), "ceo");
            var handler = new AiEndpointHandler(endpoint,
                    endpoint.getClass().getDeclaredMethod("onPrompt", String.class, AgentFleet.class,
                            StreamingSession.class),
                    30_000L, "", PATH, new EchoRuntime(), List.<AiInterceptor>of(), null,
                    AnnotatedLifecycle.scan(endpoint.getClass()), new org.atmosphere.ai.tool.DefaultToolRegistry(),
                    List.of(), List.of(), org.atmosphere.ai.AiMetrics.NOOP, List.of(), null,
                    Map.<Class<?>, Object>of(AgentFleet.class, fleet));
            handler.init(config);
            handlers.add(handler);
            return handler;
        }

        AtmosphereResourceImpl connection(String user) {
            var request = AtmosphereRequestImpl.newInstance();
            request.setAttribute("ai.userId", user);
            var r = new AtmosphereResourceImpl(config, room, request, AtmosphereResponseImpl.newInstance(),
                    mock(BlockingIOCometSupport.class), new Sink());
            r.transport(AtmosphereResource.TRANSPORT.WEBSOCKET);
            room.addAtmosphereResource(r);
            return r;
        }

        /** A client reconnecting over WebSocket with the id of {@code runId}, through the connect path. */
        void reconnect(AiEndpointHandler handler, String uuid, String user, String runId) throws Exception {
            var resource = mock(AtmosphereResource.class);
            var request = mock(AtmosphereRequest.class);
            var response = mock(AtmosphereResponse.class);
            when(resource.uuid()).thenReturn(uuid);
            when(resource.getRequest()).thenReturn(request);
            when(resource.getResponse()).thenReturn(response);
            when(response.getWriter()).thenReturn(new PrintWriter(new StringWriter()));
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
    }

    private static final class Sink implements AtmosphereHandler {
        @Override
        public void onRequest(AtmosphereResource r) {
        }

        @Override
        public void onStateChange(AtmosphereResourceEvent e) {
        }

        @Override
        public void destroy() {
        }
    }

    /** The endpoint's runtime: streams back what it is given and completes. */
    private static final class EchoRuntime implements AgentRuntime {
        @Override
        public String name() {
            return "echo";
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
            session.send(context.message());
            session.complete();
        }

        @Override
        public ExecutionHandle executeWithHandle(AgentExecutionContext context, StreamingSession session) {
            execute(context, session);
            return ExecutionHandle.completed();
        }
    }

    private static void awaitThat(BooleanSupplier condition, String what) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), what);
    }
}
