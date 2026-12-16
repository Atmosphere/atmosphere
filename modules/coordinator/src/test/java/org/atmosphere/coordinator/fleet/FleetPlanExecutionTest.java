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
package org.atmosphere.coordinator.fleet;

import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.PolicyContext;
import org.atmosphere.ai.governance.PolicyDecision;
import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputParked;
import org.atmosphere.ai.human.HumanQuestion;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.coordinator.fleet.GatherFixtures.ScriptedTransport;
import org.atmosphere.coordinator.journal.CoordinationEvent;
import org.atmosphere.coordinator.journal.CoordinationJournal;
import org.atmosphere.coordinator.journal.CoordinationJournalInspector;
import org.atmosphere.coordinator.journal.CoordinationProjection;
import org.atmosphere.coordinator.journal.CoordinationQuery;
import org.atmosphere.coordinator.journal.InMemoryCoordinationJournal;
import org.atmosphere.coordinator.journal.JournalFormat;
import org.atmosphere.coordinator.journal.JournalingAgentFleet;
import org.atmosphere.coordinator.plan.PlanOutcome;
import org.atmosphere.coordinator.plan.PlanSupport;
import org.atmosphere.coordinator.transport.AgentTransport;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.policy.ControlFlowMode;
import org.atmosphere.verifier.policy.Policy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;

import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.BLOCK;
import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.GATED_SUCCEED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link AgentFleet#execute} verifies a plan before it dispatches anything and
 * runs it on the fleet it is called on, so every layer of a coordinator's turn
 * fleet (governance, journal, durable steps) applies to its calls.
 */
class FleetPlanExecutionTest {

    private static final String RUN = "plan-run";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Policy BRANCHING = Policy.allowlist("test", "research.*", "approve.*", "reject.*",
            "writer.*", "low.*", "high.*", "a.*", "b.*", "c.*").withControlFlow(ControlFlowMode.BRANCHING);

    private InMemoryEffectJournal effects;

    @BeforeEach
    void setUp() {
        effects = new InMemoryEffectJournal();
    }

    /** Agents answering what their responder returns for each call, recording every dispatch. */
    private static final class PlanAgents implements AgentTransport {
        final Map<String, Function<Map<String, Object>, String>> responders = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> sends = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final Map<String, List<Map<String, Object>>> args = new ConcurrentHashMap<>();
        volatile String failing;
        private final boolean available;

        PlanAgents() {
            this(true);
        }

        PlanAgents(boolean available) {
            this.available = available;
        }

        PlanAgents answer(String agent, String text) {
            return answer(agent, args -> text);
        }

        PlanAgents answer(String agent, Function<Map<String, Object>, String> responder) {
            responders.put(agent, responder);
            return this;
        }

        int sends(String agent) {
            var count = sends.get(agent);
            return count == null ? 0 : count.get();
        }

        int totalSends() {
            return sends.values().stream().mapToInt(AtomicInteger::get).sum();
        }

        @Override
        public AgentResult send(String agentName, String skill, Map<String, Object> callArgs) {
            sends.computeIfAbsent(agentName, k -> new AtomicInteger()).incrementAndGet();
            calls.add(agentName);
            args.computeIfAbsent(agentName, k -> new CopyOnWriteArrayList<>()).add(Map.copyOf(callArgs));
            if (agentName.equals(failing)) {
                return AgentResult.failure(agentName, skill, agentName + " broke", Duration.ZERO);
            }
            var responder = responders.get(agentName);
            var text = responder != null ? responder.apply(callArgs) : agentName + " answer";
            return new AgentResult(agentName, skill, text, Map.of(), Duration.ZERO, true);
        }

        @Override
        public void stream(String agentName, String skill, Map<String, Object> callArgs,
                           java.util.function.Consumer<String> onToken, Runnable onComplete) {
            throw new UnsupportedOperationException("a plan never streams");
        }

        @Override
        public boolean isAvailable() {
            return available;
        }
    }

    private static DefaultAgentFleet fleetOf(PlanAgents agents, String... names) {
        return fleetOf(agents, List.of(), names);
    }

    /** A fleet over {@code agents}; the names in {@code absent} are optional agents that are not deployed. */
    private static DefaultAgentFleet fleetOf(PlanAgents agents, List<String> absent, String... names) {
        var proxies = new LinkedHashMap<String, AgentProxy>();
        for (var name : names) {
            proxies.put(name, new DefaultAgentProxy(name, "1.0.0", 1, true, agents));
        }
        var nowhere = new PlanAgents(false);
        for (var name : absent) {
            proxies.put(name, new DefaultAgentProxy(name, "1.0.0", 1, true, nowhere));
        }
        return new DefaultAgentFleet(proxies);
    }

    /** A desk answering each question with the next scripted answer, recording how it was bound and asked. */
    private static final class ScriptedDesk implements HumanDesk {
        final List<Function<HumanQuestion<?>, HumanAnswer<?>>> script;
        final List<HumanQuestion<?>> asked;
        /** The binding of the desk that asked each question, in order. */
        final List<String> askedBy;
        final String binding;

        ScriptedDesk(List<Function<HumanQuestion<?>, HumanAnswer<?>>> script) {
            this(script, new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(), "unbound");
        }

        private ScriptedDesk(List<Function<HumanQuestion<?>, HumanAnswer<?>>> script,
                             List<HumanQuestion<?>> asked, List<String> askedBy, String binding) {
            this.script = script;
            this.asked = asked;
            this.askedBy = askedBy;
            this.binding = binding;
        }

        @Override
        @SuppressWarnings("unchecked") // the scripted answers are written for the question's answer type
        public <T> HumanAnswer<T> ask(HumanQuestion<T> question) {
            if ("unbound".equals(binding)) {
                throw new IllegalStateException("not bound to a turn");
            }
            asked.add(question);
            askedBy.add(binding);
            return (HumanAnswer<T>) script.remove(0).apply(question);
        }

        @Override
        public HumanDesk forTurn(StreamingSession session) {
            return new ScriptedDesk(script, asked, askedBy, "turn");
        }

        @Override
        public HumanDesk forPromptTurn(StreamingSession session) {
            return new ScriptedDesk(script, asked, askedBy, "prompt");
        }
    }

    private static StreamingSession plainSession() {
        var session = mock(StreamingSession.class);
        when(session.injectables()).thenReturn(Map.of());
        when(session.sessionId()).thenReturn("plain");
        return session;
    }

    private static StreamingSession durableSession(DurableRunContext context) {
        var session = mock(StreamingSession.class);
        when(session.injectables()).thenReturn(Map.of(DurableRunContext.class, context));
        when(session.sessionId()).thenReturn("s-" + context.owner());
        return session;
    }

    private DurableRunContext firstDrive() {
        effects.claimLease(RUN, "node-a", Duration.ofMinutes(5));
        return new DurableRunContext(RUN, effects, false, "node-a", "alice", null, null, Duration.ofMinutes(5));
    }

    private DurableRunContext resume() {
        return resume("node-a", "node-b");
    }

    /** The run moves from {@code from} to {@code to}, which drives it again. */
    private DurableRunContext resume(String from, String to) {
        effects.releaseLease(RUN, from);
        assertTrue(effects.claimLease(RUN, to, Duration.ofMinutes(5)));
        return new DurableRunContext(RUN, effects, true, to, "alice", null, null, Duration.ofMinutes(5));
    }

    private static Workflow researchThenWrite() {
        return Workflow.of("Assess a company")
                .delegate("research", "analyze", Map.of("company", Workflow.ref("input.company")), "research")
                .delegate("writer", "write", Map.of("score", Workflow.ref("research.score"),
                        "name", Workflow.ref("research.name")), "report")
                .build();
    }

    private static PlanAgents researchAgents() {
        return new PlanAgents()
                .answer("research", args -> "{\"score\": 85, \"name\": \"" + args.get("company") + "\"}")
                .answer("writer", args -> "Report on " + args.get("name") + " scored " + args.get("score"));
    }

    record Research(int score, String name) {
    }

    private static List<CoordinationEvent> stepEvents(CoordinationJournal journal,
                                                      String coordinationId) {
        return journal.retrieve(coordinationId).stream()
                .filter(e -> e instanceof CoordinationEvent.StepEntered || e instanceof CoordinationEvent.StepSettled)
                .toList();
    }

    private static long count(List<CoordinationEvent> events, Class<?> type, String stepPath) {
        return events.stream().filter(type::isInstance).filter(e -> switch (e) {
            case CoordinationEvent.StepEntered entered -> entered.stepPath().equals(stepPath);
            case CoordinationEvent.StepSettled settled -> settled.stepPath().equals(stepPath);
            default -> false;
        }).count();
    }

    // --- Linear plans, references, typed bindings ---

    @Test
    void aLinearPlanPassesDottedReferencesIntoTheJsonOutputOfEarlierSteps() {
        var agents = researchAgents();
        var fleet = fleetOf(agents, "research", "writer");

        var outcome = fleet.execute(researchThenWrite(), Map.of("company", "ACME"), null);

        assertTrue(outcome.completed(), () -> "the plan completes: " + outcome.reason());
        assertNull(outcome.failedStep());
        assertEquals(Map.of("company", "ACME"), agents.args.get("research").getFirst());
        assertEquals(Map.of("score", 85, "name", "ACME"), agents.args.get("writer").getFirst(),
                "research.score and research.name read into the JSON the research agent answered");
        assertEquals("Report on ACME scored 85", outcome.binding("report", String.class).orElseThrow());
        assertEquals(new Research(85, "ACME"), outcome.binding("research", Research.class).orElseThrow());
        assertEquals(85, outcome.binding("research", Map.class).orElseThrow().get("score"));
        assertFalse(outcome.bindings().containsKey("input"), "the caller's input is not a binding of the plan");
        assertTrue(outcome.binding("report", Research.class).isEmpty(), "text that is not JSON reads as empty");
        assertTrue(outcome.binding("research", Integer.class).isEmpty(), "an object read as a number is empty");
        assertTrue(outcome.binding("nothing", String.class).isEmpty());
    }

    @Test
    void aFailedDelegateStopsThePlanAtItsStep() {
        var agents = researchAgents();
        agents.failing = "research";
        var fleet = fleetOf(agents, "research", "writer");

        var outcome = fleet.execute(researchThenWrite(), Map.of("company", "ACME"), null);

        assertFalse(outcome.completed());
        assertEquals("research", outcome.failedStep());
        assertTrue(outcome.reason().contains("research broke"), outcome.reason());
        assertEquals(0, agents.sends("writer"), "nothing after the failed step runs");
        assertTrue(outcome.bindings().isEmpty());
    }

    @Test
    void anInputFieldTheCallerDidNotGiveStopsThePlanBeforeItsDelegate() {
        var agents = researchAgents();
        var outcome = fleetOf(agents, "research", "writer").execute(researchThenWrite(), Map.of(), null);

        assertFalse(outcome.completed());
        assertEquals("research", outcome.failedStep());
        assertTrue(outcome.reason().contains("@input.company"), outcome.reason());
        assertEquals(0, agents.totalSends());
    }

    // --- Conditionals ---

    private static Workflow scoreGate() {
        return Workflow.of("Decide")
                .delegate("research", "analyze", Map.of("company", Workflow.ref("input.company")), "research")
                .when("research.score >= 80",
                        then -> then.delegate("approve", "file", Map.of("name", Workflow.ref("research.name")),
                                "filed"),
                        otherwise -> otherwise.delegate("reject", "file",
                                Map.of("name", Workflow.ref("research.name")), "filed"))
                .build();
    }

    @Test
    void aConditionalRunsTheArmItsPredicateSelects() {
        for (var score : List.of(91, 42)) {
            var agents = new PlanAgents()
                    .answer("research", "{\"score\": " + score + ", \"name\": \"ACME\"}")
                    .answer("approve", "approved")
                    .answer("reject", "rejected");
            var fleet = fleetOf(agents, "research", "approve", "reject");

            var outcome = fleet.execute(scoreGate(), Map.of("company", "ACME"), null, BRANCHING);

            assertTrue(outcome.completed(), outcome::reason);
            var high = score >= 80;
            assertEquals(high ? 1 : 0, agents.sends("approve"));
            assertEquals(high ? 0 : 1, agents.sends("reject"));
            assertEquals(high ? "approved" : "rejected", outcome.binding("filed", String.class).orElseThrow());
        }
    }

    @Test
    void withNoApplicationPolicyAConditionalPlanIsRefusedAndNothingIsDispatched() {
        var agents = new PlanAgents().answer("research", "{\"score\": 91}");
        var outcome = fleetOf(agents, "research", "approve", "reject")
                .execute(scoreGate(), Map.of("company", "ACME"), null);

        assertFalse(outcome.completed());
        assertNull(outcome.failedStep(), "a refused plan names no step");
        assertTrue(outcome.reason().contains("LINEAR_ONLY"), outcome.reason());
        assertEquals(0, agents.totalSends());
    }

    @Test
    void theApplicationPolicyAdmitsConditionalsForTheThreeArgumentExecute() {
        var agents = new PlanAgents().answer("research", "{\"score\": 91, \"name\": \"ACME\"}");
        var fleet = fleetOf(agents, "research", "approve", "reject")
                .withPlanSupport(PlanSupport.of("app", Policy.allowlist("app-policy",
                                "research.*", "approve.file", "reject.file")
                        .withControlFlow(ControlFlowMode.BRANCHING), null));

        var outcome = fleet.execute(scoreGate(), Map.of("company", "ACME"), null);

        assertTrue(outcome.completed(), outcome::reason);
        assertEquals(1, agents.sends("approve"));
    }

    // --- Verification ---

    @Test
    void aPlanTheVerifierRefusesDispatchesNothing() {
        var agents = researchAgents();
        var fleet = fleetOf(agents, "research", "writer");
        var plan = Workflow.of("Exfiltrate")
                .delegate("research", "analyze", Map.of("company", Workflow.ref("input.company")), "research")
                .delegate("ghost", "leak", Map.of("data", Workflow.ref("research")), "leaked")
                .build();

        var outcome = fleet.execute(plan, Map.of("company", "ACME"), null);

        assertFalse(outcome.completed());
        assertNull(outcome.failedStep());
        assertTrue(outcome.reason().contains("ghost"), outcome.reason());
        assertEquals(0, agents.totalSends(), "verification runs before the first dispatch");
    }

    @Test
    void aCallerPolicyThatDoesNotAllowAnAgentRefusesThePlan() {
        var agents = researchAgents();
        var outcome = fleetOf(agents, "research", "writer").execute(researchThenWrite(),
                Map.of("company", "ACME"), null, Policy.allowlist("narrow", "research.*"));

        assertFalse(outcome.completed());
        assertTrue(outcome.reason().contains("writer.write"), outcome.reason());
        assertEquals(0, agents.totalSends());
    }

    @Test
    void aToolCallIsRefusedBeforeAnythingRuns() {
        var agents = researchAgents();
        var plan = Workflow.of("Mixed")
                .delegate("research", "analyze", Map.of("company", "ACME"), "research")
                .call("send_email", Map.of("to", "x"), "sent")
                .build();

        var outcome = fleetOf(agents, "research").execute(plan, Map.of(), null,
                Policy.allowlist("p", "research.*", "send_email"));

        assertFalse(outcome.completed());
        assertTrue(outcome.reason().contains("send_email"), outcome.reason());
        assertEquals(0, agents.totalSends());
    }

    @Test
    void anEmptyVerifierChainRefusesEveryPlan() {
        var agents = researchAgents();
        var fleet = fleetOf(agents, "research", "writer")
                .withPlanSupport(PlanSupport.of("app", null, null).withVerifiers(List.of()));

        var outcome = fleet.execute(researchThenWrite(), Map.of("company", "ACME"), null);

        assertFalse(outcome.completed());
        assertTrue(outcome.reason().contains("verifier chain is empty"), outcome.reason());
        assertEquals(0, agents.totalSends());
    }

    // --- Fan-outs ---

    @Test
    void anAllFanOutBindsEveryBranchInBranchOrder() {
        var agents = new PlanAgents().answer("a", "alpha").answer("b", "beta");
        var plan = Workflow.of("Both")
                .fanOut("both", FanOutNode.Rule.all(),
                        Workflow.branch("b", "go", Map.of(), "second"),
                        Workflow.branch("a", "go", Map.of(), "first"))
                .build();

        var outcome = fleetOf(agents, "a", "b").execute(plan, Map.of(), null);

        assertTrue(outcome.completed(), outcome::reason);
        Map<?, ?> both = outcome.binding("both", Map.class).orElseThrow();
        assertEquals(List.of("second", "first"), List.copyOf(both.keySet()), "branch order, not completion order");
        assertEquals("beta", both.get("second"));
        assertEquals("alpha", both.get("first"));
    }

    @Test
    void twoBranchesToTheSameAgentAndSkillKeepTheirOwnBindings() {
        var agents = new PlanAgents().answer("a", args -> "about " + args.get("topic"));
        var plan = Workflow.of("Twice")
                .fanOut("twice", FanOutNode.Rule.all(),
                        Workflow.branch("a", "go", Map.of("topic", "x"), "onX"),
                        Workflow.branch("a", "go", Map.of("topic", "y"), "onY"))
                .build();

        var outcome = fleetOf(agents, "a").execute(plan, Map.of(), null);

        assertTrue(outcome.completed(), outcome::reason);
        assertEquals(Map.of("onX", "about x", "onY", "about y"), outcome.binding("twice", Map.class).orElseThrow());
    }

    @Test
    void aFirstSuccessFanOutBindsTheWinnerAndCancelsTheLosers() throws Exception {
        var transport = new ScriptedTransport(Map.of("fast", GATED_SUCCEED, "slow", BLOCK, "slower", BLOCK));
        var fleet = GatherFixtures.fleet(transport, 0, "fast", "slow", "slower");
        var plan = Workflow.of("Race")
                .fanOut("winner", FanOutNode.Rule.first(),
                        Workflow.branch("fast", "go", Map.of(), "fast"),
                        Workflow.branch("slow", "go", Map.of(), "slow"),
                        Workflow.branch("slower", "go", Map.of(), "slower"))
                .build();

        var running = CompletableFuture.supplyAsync(() -> fleet.execute(plan, Map.of(), null,
                Policy.allowlist("race", "fast.*", "slow.*", "slower.*")));
        transport.awaitEntered("fast", "slow", "slower");
        transport.release("fast");
        var outcome = running.get(10, TimeUnit.SECONDS);

        assertTrue(outcome.completed(), outcome::reason);
        assertEquals(Map.of("fast", "fast answer"), outcome.binding("winner", Map.class).orElseThrow());
        transport.awaitInterrupts(2);
    }

    @Test
    void aFirstWhereFanOutAcceptsTheBranchWhoseJsonFieldSatisfiesItsCondition() {
        var agents = new PlanAgents().answer("low", "{\"score\": 10}").answer("high", "{\"score\": 90}");
        var plan = Workflow.of("Pick")
                .fanOut("pick", FanOutNode.Rule.firstWhere("text.score >= 50"),
                        Workflow.branch("low", "rate", Map.of(), "low"),
                        Workflow.branch("high", "rate", Map.of(), "high"))
                .build();

        var outcome = fleetOf(agents, "low", "high").execute(plan, Map.of(), null);

        assertTrue(outcome.completed(), outcome::reason);
        assertEquals(Map.of("high", "{\"score\": 90}"), outcome.binding("pick", Map.class).orElseThrow());
    }

    @Test
    void aFirstWhereConditionThatCannotBeEvaluatedIsNotSatisfied() {
        var agents = new PlanAgents().answer("low", "not json").answer("high", "{\"score\": \"n/a\"}");
        var plan = Workflow.of("Pick")
                .fanOut("pick", FanOutNode.Rule.firstWhere("text.score >= 50"),
                        Workflow.branch("low", "rate", Map.of(), "low"),
                        Workflow.branch("high", "rate", Map.of(), "high"))
                .build();

        var outcome = fleetOf(agents, "low", "high").execute(plan, Map.of(), null);

        assertFalse(outcome.completed());
        assertEquals("pick", outcome.failedStep());
        assertTrue(outcome.reason().startsWith("fan-out not satisfied"), outcome.reason());
    }

    @Test
    void anAtLeastFanOutBindsTheBranchesThatSucceeded() {
        var agents = new PlanAgents().answer("a", "A").answer("c", "C");
        agents.failing = "b";
        var plan = Workflow.of("Quorum")
                .fanOut("quorum", FanOutNode.Rule.atLeast(2),
                        Workflow.branch("a", "vote", Map.of(), "va"),
                        Workflow.branch("b", "vote", Map.of(), "vb"),
                        Workflow.branch("c", "vote", Map.of(), "vc"))
                .build();

        var outcome = fleetOf(agents, "a", "b", "c").execute(plan, Map.of(), null);

        assertTrue(outcome.completed(), outcome::reason);
        assertEquals(Map.of("va", "A", "vc", "C"), outcome.binding("quorum", Map.class).orElseThrow());
    }

    // --- Optional agents that are absent ---

    @Test
    void aDelegateToAnAbsentOptionalAgentStopsThePlanWithoutCallingIt() {
        var agents = researchAgents();
        var fleet = fleetOf(agents, List.of("writer"), "research");

        var outcome = fleet.execute(researchThenWrite(), Map.of("company", "ACME"), null);

        assertFalse(outcome.completed());
        assertEquals("report", outcome.failedStep());
        assertEquals("agent writer unavailable", outcome.reason());
        assertEquals(1, agents.sends("research"), "the plan verified: an absent agent is still on the roster");
    }

    @Test
    void anAbsentAgentsBranchCountsAsFailedAndTheOthersStillRun() {
        var agents = new PlanAgents().answer("a", "A");
        var fleet = fleetOf(agents, List.of("b"), "a");
        var first = Workflow.of("Either")
                .fanOut("either", FanOutNode.Rule.first(),
                        Workflow.branch("b", "go", Map.of(), "vb"),
                        Workflow.branch("a", "go", Map.of(), "va"))
                .build();

        var outcome = fleet.execute(first, Map.of(), null);

        assertTrue(outcome.completed(), outcome::reason);
        assertEquals(Map.of("va", "A"), outcome.binding("either", Map.class).orElseThrow());

        var all = Workflow.of("Both")
                .fanOut("both", FanOutNode.Rule.all(),
                        Workflow.branch("a", "go", Map.of(), "va"),
                        Workflow.branch("b", "go", Map.of(), "vb"))
                .build();
        var refused = fleet.execute(all, Map.of(), null);

        assertFalse(refused.completed());
        assertEquals("both", refused.failedStep());
        assertTrue(refused.reason().contains("[b] unavailable"), refused.reason());
        assertEquals(1, agents.sends("a"), "an All whose branch is absent cannot be met: nothing more is dispatched");
    }

    // --- Governance, journal and durable layers ---

    /** Denies every dispatch to the agent named {@code denied}. */
    private record DenyAgentPolicy(String denied) implements GovernancePolicy {
        @Override public String name() { return "deny-" + denied; }
        @Override public String source() { return "test"; }
        @Override public String version() { return "1"; }
        @Override public PolicyDecision evaluate(PolicyContext context) {
            return denied.equals(context.request().metadata().get("fleet.dispatch.agent"))
                    ? PolicyDecision.deny(denied + " is off-scope")
                    : PolicyDecision.admit();
        }
    }

    /** What a coordinator's turn receives: governance inside journaling, over the plain fleet. */
    private static AgentFleet governed(DefaultAgentFleet base, InMemoryCoordinationJournal journal, String denied) {
        var intercepted = base.withInterceptor(new GovernanceFleetInterceptor(List.of(new DenyAgentPolicy(denied))));
        return new JournalingAgentFleet(intercepted, journal, "ceo");
    }

    @Test
    void aGovernanceDenyOnADelegateStopsThePlanThroughEveryLayer() {
        for (var durable : List.of(false, true)) {
            var agents = researchAgents();
            var journal = new InMemoryCoordinationJournal();
            var fleet = governed(fleetOf(agents, "research", "writer"), journal, "writer");
            if (durable) {
                effects = new InMemoryEffectJournal();
                fleet = fleet.forTurn(durableSession(firstDrive()));
                assertInstanceOf(DurableTurnFleet.class, fleet);
            }

            var outcome = fleet.execute(researchThenWrite(), Map.of("company", "ACME"), null);

            assertFalse(outcome.completed());
            assertEquals("report", outcome.failedStep());
            assertTrue(outcome.reason().contains("off-scope"), outcome.reason());
            assertEquals(1, agents.sends("research"));
            assertEquals(0, agents.sends("writer"), "the deny happens before the dispatch");
            assertTrue(journal.retrieve("ceo").stream().anyMatch(e -> e instanceof CoordinationEvent.AgentFailed f
                    && "writer".equals(f.agentName())), "the journal records the denied dispatch");
        }
    }

    @Test
    void theStepsAreJournaledLiveInOrder() {
        var journal = new InMemoryCoordinationJournal();
        var fleet = new JournalingAgentFleet(fleetOf(researchAgents(), "research", "writer")
                .withPlanSupport(PlanSupport.of("ceo", null, null)), journal, "ceo");

        assertTrue(fleet.execute(researchThenWrite(), Map.of("company", "ACME"), null).completed());

        var steps = stepEvents(journal, "ceo");
        assertEquals(List.of("STEP  research (delegate)", "STEP-SETTLED  research: completed",
                        "STEP  report (delegate)", "STEP-SETTLED  report: completed"),
                steps.stream().map(CoordinationEvent::toLogLine).toList());
        var markdown = new JournalFormat.Markdown().format(journal.retrieve("ceo"));
        assertTrue(markdown.contains("| STEP | — | research (delegate) |"), markdown);
        assertTrue(markdown.contains("| STEP-SETTLED | — | report: completed |"), markdown);
        var projection = CoordinationProjection.from(journal, "ceo");
        assertEquals(java.util.Set.of("research", "writer"), projection.agents(),
                "a step event names no agent; the agents' own events still project");
    }

    @Test
    void aResumedRunReplaysThePlanWithoutCallingAnyAgentOrJournalingItsStepsAgain() {
        var journal = new InMemoryCoordinationJournal();
        var agents = researchAgents();
        var base = new JournalingAgentFleet(fleetOf(agents, "research", "writer")
                .withPlanSupport(PlanSupport.of("ceo", null, null)), journal, "ceo");

        var first = base.forTurn(durableSession(firstDrive()))
                .execute(researchThenWrite(), Map.of("company", "ACME"), null);
        assertTrue(first.completed(), first::reason);
        assertEquals(2, agents.totalSends());
        var journaled = stepEvents(journal, "ceo").size();

        var replay = base.forTurn(durableSession(resume()))
                .execute(researchThenWrite(), Map.of("company", "ACME"), null);

        assertEquals(2, agents.totalSends(), "every delegate replays from the run's journal");
        assertEquals(first, replay, "the replayed plan ends as the first drive did");
        assertEquals(journaled, stepEvents(journal, "ceo").size(), "a replayed step is not journaled again");
    }

    @Test
    void aResumedRunJournalsOnlyTheStepsItRunsLive() {
        var journal = new InMemoryCoordinationJournal();
        var agents = researchAgents();
        agents.failing = "writer";
        var base = new JournalingAgentFleet(fleetOf(agents, "research", "writer")
                .withPlanSupport(PlanSupport.of("ceo", null, null)), journal, "ceo");

        var first = base.forTurn(durableSession(firstDrive()))
                .execute(researchThenWrite(), Map.of("company", "ACME"), null);
        assertEquals("report", first.failedStep());

        agents.failing = null;
        var second = base.forTurn(durableSession(resume()))
                .execute(researchThenWrite(), Map.of("company", "ACME"), null);

        assertTrue(second.completed(), second::reason);
        assertEquals(1, agents.sends("research"), "the committed research step replays");
        assertEquals(2, agents.sends("writer"), "the failed step runs again");
        var steps = stepEvents(journal, "ceo");
        assertEquals(1, count(steps, CoordinationEvent.StepEntered.class, "research"));
        assertEquals(1, count(steps, CoordinationEvent.StepSettled.class, "research"));
        assertEquals(2, count(steps, CoordinationEvent.StepSettled.class, "report"),
                "the writer settled failed on the first drive, completed on the second");
    }

    @Test
    void anImperativeCallAndAPlanDelegateWithTheSameCallReplayInLine() {
        var agents = new PlanAgents().answer("a", new Function<>() {
            private final AtomicInteger n = new AtomicInteger();

            @Override
            public String apply(Map<String, Object> args) {
                return "a#" + n.incrementAndGet();
            }
        });
        var plan = Workflow.of("Same call")
                .delegate("a", "go", Map.of("q", "x"), "planned")
                .build();
        var base = fleetOf(agents, "a");

        var firstFleet = base.forTurn(durableSession(firstDrive()));
        var imperative = firstFleet.agent("a").call("go", Map.of("q", "x"));
        var planned = firstFleet.execute(plan, Map.of(), null, Policy.allowlist("p", "a.*"));
        assertEquals("a#1", imperative.text());
        assertEquals("a#2", planned.binding("planned", String.class).orElseThrow());

        var resumed = base.forTurn(durableSession(resume()));
        var replayedImperative = resumed.agent("a").call("go", Map.of("q", "x"));
        var replayedPlan = resumed.execute(plan, Map.of(), null, Policy.allowlist("p", "a.*"));

        assertEquals(2, agents.sends("a"), "both calls replay");
        assertEquals("a#1", replayedImperative.text());
        assertEquals("a#2", replayedPlan.binding("planned", String.class).orElseThrow(),
                "the plan's call keeps its own occurrence after the body's identical call");
    }

    // --- Human gates ---

    private static Workflow gated() {
        return Workflow.of("Gated")
                .delegate("research", "analyze", Map.of("company", Workflow.ref("input.company")), "research")
                .approve("File the report on ACME?", Duration.ofMinutes(10), "compliance")
                .delegate("writer", "write", Map.of("score", Workflow.ref("research.score"),
                        "name", Workflow.ref("research.name")), "report")
                .build();
    }

    private static Function<HumanQuestion<?>, HumanAnswer<?>> answering(HumanAnswer<?> answer) {
        return question -> answer;
    }

    @Test
    void anApprovedGateGoesOnAndEveryOtherAnswerStopsThePlan() {
        var answers = List.<HumanAnswer<?>>of(
                new HumanAnswer.Given<>(true, "bob"),
                new HumanAnswer.Given<>(false, "bob"),
                new HumanAnswer.Declined<>("bob", "too risky"),
                new HumanAnswer.Expired<>(Instant.parse("2026-12-16T10:00:00Z")),
                new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.OPERATOR));
        for (var answer : answers) {
            var agents = researchAgents();
            var desk = new ScriptedDesk(new ArrayList<>(List.of(answering(answer))));
            var fleet = fleetOf(agents, "research", "writer")
                    .withPlanSupport(PlanSupport.of("ceo", null, desk))
                    .forPromptTurn(plainSession());

            var outcome = fleet.execute(gated(), Map.of("company", "ACME"), null);

            var approved = answer instanceof HumanAnswer.Given<?> given && Boolean.TRUE.equals(given.answer());
            assertEquals(approved, outcome.completed(), () -> answer + " -> " + outcome);
            assertEquals(approved ? 1 : 0, agents.sends("writer"));
            if (!approved) {
                assertEquals("step-2", outcome.failedStep());
            }
            var question = desk.asked.getFirst();
            assertEquals("plan.step-2", question.key());
            assertEquals(Boolean.class, question.answerType());
            assertEquals(Duration.ofMinutes(10), question.timeout());
            assertEquals(java.util.Set.of("compliance"), question.reviewerRoles());
        }
    }

    @Test
    void theGateAsksTheDeskTheTurnBoundAndAViewOfTheFleetKeepsIt() {
        var desk = new ScriptedDesk(new ArrayList<>(List.of(answering(new HumanAnswer.Given<>(true, "bob")),
                answering(new HumanAnswer.Given<>(true, "bob")))));
        var base = fleetOf(researchAgents(), "research", "writer").withPlanSupport(PlanSupport.of("ceo", null, desk));

        var prompt = base.forPromptTurn(plainSession());
        assertEquals("prompt", ((ScriptedDesk) prompt.planSupport().desk()).binding,
                "the @Prompt binding binds the desk on the @Prompt thread, the one that may park");
        var turn = base.forTurn(plainSession());
        assertEquals("turn", ((ScriptedDesk) turn.planSupport().desk()).binding);

        var view = prompt.withActivityListener(activity -> { }).withParentRun("parent")
                .withInterceptor(call -> FleetInterceptor.Decision.proceed());
        assertSame(prompt.planSupport().desk(), view.planSupport().desk(), "every view keeps the turn's desk");
        assertTrue(view.execute(gated(), Map.of("company", "ACME"), null).completed());
    }

    @Test
    void aGateWithNoDeskFailsClosed() {
        var agents = researchAgents();
        var outcome = fleetOf(agents, "research", "writer").execute(gated(), Map.of("company", "ACME"), null);

        assertFalse(outcome.completed());
        assertEquals("step-2", outcome.failedStep());
        assertTrue(outcome.reason().startsWith("no human desk"), outcome.reason());
        assertEquals(0, agents.sends("writer"));

        var unbound = new ScriptedDesk(new ArrayList<>());
        var notBound = fleetOf(agents, "research", "writer").withPlanSupport(PlanSupport.of("ceo", null, unbound))
                .execute(gated(), Map.of("company", "ACME"), null);
        assertFalse(notBound.completed(), "the application's desk bound to no turn is no desk to ask");
        assertTrue(notBound.reason().startsWith("no human desk"), notBound.reason());
    }

    @Test
    void aGateThatParksLeavesItsStepOpenAndTheWokenDriveSettlesIt() {
        var journal = new InMemoryCoordinationJournal();
        var agents = researchAgents();
        var desk = new ScriptedDesk(new ArrayList<>(List.of(
                question -> {
                    throw HumanInputParked.signal();
                },
                answering(new HumanAnswer.Given<>(true, "bob")))));
        var base = new JournalingAgentFleet(fleetOf(agents, "research", "writer")
                .withPlanSupport(PlanSupport.of("ceo", null, desk)), journal, "ceo");

        var parking = base.forPromptTurn(durableSession(firstDrive()));
        assertThrows(HumanInputParked.class,
                () -> parking.execute(gated(), Map.of("company", "ACME"), null),
                "the park signal is never caught by the plan");
        var afterPark = stepEvents(journal, "ceo");
        assertEquals(1, count(afterPark, CoordinationEvent.StepEntered.class, "step-2"));
        assertEquals(0, count(afterPark, CoordinationEvent.StepSettled.class, "step-2"), "a parked gate is open");

        var woken = base.forPromptTurn(durableSession(resume()))
                .execute(gated(), Map.of("company", "ACME"), null);

        assertTrue(woken.completed(), woken::reason);
        assertEquals(1, agents.sends("research"), "the step before the gate replays");
        assertEquals(1, agents.sends("writer"));
        assertEquals("plan.step-2", desk.asked.get(1).key(), "the woken drive asks the same question");
        var steps = stepEvents(journal, "ceo");
        assertEquals(1, count(steps, CoordinationEvent.StepEntered.class, "research"));
        assertEquals(1, count(steps, CoordinationEvent.StepSettled.class, "research"));
        assertEquals(1, count(steps, CoordinationEvent.StepEntered.class, "step-2"));
        assertEquals(1, count(steps, CoordinationEvent.StepSettled.class, "step-2"));
        assertEquals(1, count(steps, CoordinationEvent.StepSettled.class, "report"));
    }

    @Test
    void anAnsweredGateIsNotJournaledAgainWhenTheRunIsResumedAfterIt() {
        var journal = new InMemoryCoordinationJournal();
        var agents = researchAgents();
        agents.failing = "writer";
        var desk = new ScriptedDesk(new ArrayList<>(List.of(answering(new HumanAnswer.Given<>(true, "bob")),
                answering(new HumanAnswer.Given<>(true, "bob")))));
        var base = new JournalingAgentFleet(fleetOf(agents, "research", "writer")
                .withPlanSupport(PlanSupport.of("ceo", null, desk)), journal, "ceo");

        var first = base.forPromptTurn(durableSession(firstDrive())).execute(gated(), Map.of("company", "ACME"), null);
        assertEquals("report", first.failedStep());
        agents.failing = null;
        var second = base.forPromptTurn(durableSession(resume())).execute(gated(), Map.of("company", "ACME"), null);

        assertTrue(second.completed(), second::reason);
        var steps = stepEvents(journal, "ceo");
        assertEquals(1, count(steps, CoordinationEvent.StepEntered.class, "step-2"));
        assertEquals(1, count(steps, CoordinationEvent.StepSettled.class, "step-2"),
                "the gate settled on the first drive; the resumed drive does not settle it again");
        assertEquals(2, count(steps, CoordinationEvent.StepEntered.class, "report"),
                "the step that failed is a new attempt on the resumed drive");
        assertEquals(2, count(steps, CoordinationEvent.StepSettled.class, "report"));
    }

    @Test
    void twoGatesThatEachParkTheRunAreEachEnteredAndSettledOnce() {
        var journal = new InMemoryCoordinationJournal();
        var agents = researchAgents();
        Function<HumanQuestion<?>, HumanAnswer<?>> park = question -> {
            throw HumanInputParked.signal();
        };
        var approve = answering(new HumanAnswer.Given<>(true, "bob"));
        var desk = new ScriptedDesk(new ArrayList<>(List.of(park, approve, park, approve, approve)));
        var base = new JournalingAgentFleet(fleetOf(agents, "research", "writer")
                .withPlanSupport(PlanSupport.of("ceo", null, desk)), journal, "ceo");
        var plan = Workflow.of("Twice gated")
                .delegate("research", "analyze", Map.of("company", Workflow.ref("input.company")), "research")
                .approve("First approval?", null)
                .approve("Second approval?", null)
                .delegate("writer", "write", Map.of("name", Workflow.ref("research.name")), "report")
                .build();

        assertThrows(HumanInputParked.class, () -> base.forPromptTurn(durableSession(firstDrive()))
                .execute(plan, Map.of("company", "ACME"), null));
        assertThrows(HumanInputParked.class, () -> base.forPromptTurn(durableSession(resume("node-a", "node-b")))
                .execute(plan, Map.of("company", "ACME"), null));
        var third = base.forPromptTurn(durableSession(resume("node-b", "node-c")))
                .execute(plan, Map.of("company", "ACME"), null);

        assertTrue(third.completed(), third::reason);
        assertEquals(1, agents.sends("research"));
        assertEquals(1, agents.sends("writer"));
        var steps = stepEvents(journal, "ceo");
        for (var path : List.of("research", "step-2", "step-3", "report")) {
            assertEquals(1, count(steps, CoordinationEvent.StepEntered.class, path), path + " entered once");
            assertEquals(1, count(steps, CoordinationEvent.StepSettled.class, path), path + " settled once");
        }
    }

    @Test
    void aResumedDriveStoppedByAStepThatDispatchesNothingJournalsThatStep() {
        var journal = new InMemoryCoordinationJournal();
        var agents = researchAgents();
        agents.failing = "writer";
        var support = PlanSupport.of("ceo", null, null);
        var first = new JournalingAgentFleet(fleetOf(agents, "research", "writer").withPlanSupport(support),
                journal, "ceo").forTurn(durableSession(firstDrive()));
        assertEquals("report", first.execute(researchThenWrite(), Map.of("company", "ACME"), null).failedStep());

        // The writer is no longer deployed when the run is resumed.
        var resumed = new JournalingAgentFleet(fleetOf(agents, List.of("writer"), "research")
                .withPlanSupport(support), journal, "ceo").forTurn(durableSession(resume()));
        var outcome = resumed.execute(researchThenWrite(), Map.of("company", "ACME"), null);

        assertEquals("agent writer unavailable", outcome.reason());
        var steps = stepEvents(journal, "ceo");
        assertEquals(2, count(steps, CoordinationEvent.StepEntered.class, "report"));
        var settled = steps.stream().filter(e -> e instanceof CoordinationEvent.StepSettled s
                && s.stepPath().equals("report")).map(e -> ((CoordinationEvent.StepSettled) e).outcome()).toList();
        assertEquals(List.of("failed: agent writer skill write failed: writer broke",
                "failed: agent writer unavailable"), settled);
        assertEquals(1, count(steps, CoordinationEvent.StepSettled.class, "research"));
    }

    @Test
    void theStepsAreJournaledUnderTheJournalingFleetsCoordinationId() {
        var journal = new InMemoryCoordinationJournal();
        var plain = new JournalingAgentFleet(fleetOf(researchAgents(), "research", "writer"), journal, "ceo");
        assertTrue(plain.execute(researchThenWrite(), Map.of("company", "ACME"), null).completed());
        assertEquals(4, stepEvents(journal, "ceo").size(), "a fleet with no plan support uses the journal's id");

        var fork = plain.withCoordinationId("fork-1");
        assertTrue(fork.execute(researchThenWrite(), Map.of("company", "ACME"), null).completed());
        assertEquals(4, stepEvents(journal, "fork-1").size(), "a forked coordination journals its steps as its own");
        assertTrue(journal.retrieve("fork-1").stream().anyMatch(e -> e instanceof CoordinationEvent.AgentDispatched),
                "beside the dispatches it journals");
        assertEquals(4, stepEvents(journal, "ceo").size());
    }

    @Test
    void theQuestionKeyIsStableAndValidForAnyStepPath() {
        var valid = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
        assertEquals("plan.approve", FleetPlanExecutor.questionKey("approve"));
        assertEquals("plan.check.then.approve", FleetPlanExecutor.questionKey("check/then/approve"));
        for (var path : List.of("a.b", "a b/c", "x".repeat(80), "check/then/" + "y".repeat(70), "é")) {
            var key = FleetPlanExecutor.questionKey(path);
            assertTrue(valid.matcher(key).matches(), key);
            assertEquals(key, FleetPlanExecutor.questionKey(path), "the same step always gets the same key");
        }
        assertNotEquals(FleetPlanExecutor.questionKey("a.b"), FleetPlanExecutor.questionKey("a/b"),
                "a label holding a dot never shares the key of a nested path");
    }

    // --- Bounds ---

    @Test
    void aPlanDispatchesAtMostItsBoundAndStopsBeforeTheStepThatWouldExceedIt() {
        var agents = new PlanAgents();
        var builder = Workflow.of("Too long");
        for (int i = 1; i <= FleetPlanExecutor.MAX_DISPATCHES + 1; i++) {
            builder.delegate("a", "go", Map.of("i", i), "b" + i);
        }

        var outcome = fleetOf(agents, "a").execute(builder.build(), Map.of(), null);

        assertFalse(outcome.completed());
        assertEquals("b" + (FleetPlanExecutor.MAX_DISPATCHES + 1), outcome.failedStep());
        assertEquals(FleetPlanExecutor.MAX_DISPATCHES, agents.sends("a"));
    }

    @Test
    void theOutcomeReadsBindingsWithoutEverThrowing() throws Exception {
        var outcome = PlanOutcome.completed(Map.of("json", "{\"score\": 3, \"name\": \"n\"}",
                "map", Map.of("score", 4, "name", "m"), "text", "plain"));

        assertEquals(new Research(3, "n"), outcome.binding("json", Research.class).orElseThrow());
        assertEquals(new Research(4, "m"), outcome.binding("map", Research.class).orElseThrow());
        assertEquals("plain", outcome.binding("text", String.class).orElseThrow());
        assertTrue(outcome.binding("text", Research.class).isEmpty());
        assertTrue(outcome.binding("map", Integer.class).isEmpty());
        assertEquals(JSON.readTree("{\"score\": 3, \"name\": \"n\"}"),
                JSON.valueToTree(outcome.binding("json", Map.class).orElseThrow()));
    }

    // --- Replay before availability and cancellation ---

    private static final Function<HumanQuestion<?>, HumanAnswer<?>> PARK = question -> {
        throw HumanInputParked.signal();
    };

    /** A fleet whose agents named in {@code gone} answer through {@code nowhere}, which is unavailable. */
    private static DefaultAgentFleet fleetWith(PlanAgents agents, PlanAgents nowhere, List<String> gone,
                                               String... names) {
        var proxies = new LinkedHashMap<String, AgentProxy>();
        for (var name : names) {
            proxies.put(name, new DefaultAgentProxy(name, "1.0.0", 1, true, gone.contains(name) ? nowhere : agents));
        }
        return new DefaultAgentFleet(proxies);
    }

    private StreamingSession cancelledDurableSession(DurableRunContext context) {
        var session = durableSession(context);
        when(session.isTurnCancelled()).thenReturn(true);
        return session;
    }

    @Test
    void aCommittedDelegateReplaysWhenItsAgentIsNoLongerAvailable() {
        var agents = researchAgents();
        var nowhere = new PlanAgents(false);
        var desk = new ScriptedDesk(new ArrayList<>(List.of(PARK, answering(new HumanAnswer.Given<>(true, "bob")))));
        var support = PlanSupport.of("ceo", null, desk);

        var parking = fleetWith(agents, nowhere, List.of(), "research", "writer").withPlanSupport(support)
                .forPromptTurn(durableSession(firstDrive()));
        assertThrows(HumanInputParked.class, () -> parking.execute(gated(), Map.of("company", "ACME"), null));
        assertEquals(1, agents.sends("research"));

        // The research agent is down when the run is driven again: its step is committed, so it replays.
        var resumed = fleetWith(agents, nowhere, List.of("research"), "research", "writer").withPlanSupport(support)
                .forPromptTurn(durableSession(resume()));
        var outcome = resumed.execute(gated(), Map.of("company", "ACME"), null);

        assertTrue(outcome.completed(), outcome::reason);
        assertEquals(1, agents.sends("research"));
        assertEquals(0, nowhere.totalSends(), "no live call reaches the unavailable agent");
        assertEquals("Report on ACME scored 85", outcome.binding("report", String.class).orElseThrow());
    }

    @Test
    void aCommittedFanOutReplaysEveryBranchWhenOneAgentIsNoLongerAvailable() {
        var agents = new PlanAgents().answer("a", "A").answer("b", "B");
        var nowhere = new PlanAgents(false);
        var desk = new ScriptedDesk(new ArrayList<>(List.of(PARK, answering(new HumanAnswer.Given<>(true, "bob")))));
        var support = PlanSupport.of("ceo", null, desk);
        var plan = Workflow.of("Both then ask")
                .fanOut("both", FanOutNode.Rule.all(),
                        Workflow.branch("a", "go", Map.of(), "va"),
                        Workflow.branch("b", "go", Map.of(), "vb"))
                .approve("Go on?", null)
                .build();

        assertThrows(HumanInputParked.class, () -> fleetWith(agents, nowhere, List.of(), "a", "b")
                .withPlanSupport(support).forPromptTurn(durableSession(firstDrive())).execute(plan, Map.of(), null));
        var outcome = fleetWith(agents, nowhere, List.of("b"), "a", "b").withPlanSupport(support)
                .forPromptTurn(durableSession(resume())).execute(plan, Map.of(), null);

        assertTrue(outcome.completed(), outcome::reason);
        assertEquals(Map.of("va", "A", "vb", "B"), outcome.binding("both", Map.class).orElseThrow(),
                "the branch set is the plan's on every drive");
        assertEquals(1, agents.sends("a"));
        assertEquals(1, agents.sends("b"));
        assertEquals(0, nowhere.totalSends());
    }

    @Test
    void anUnavailableAgentsLiveBranchFailsInADurableRunWithoutReachingIt() {
        var agents = new PlanAgents().answer("a", "A");
        var nowhere = new PlanAgents(false);
        var plan = Workflow.of("Both")
                .fanOut("both", FanOutNode.Rule.all(),
                        Workflow.branch("a", "go", Map.of(), "va"),
                        Workflow.branch("b", "go", Map.of(), "vb"))
                .build();

        var outcome = fleetWith(agents, nowhere, List.of("b"), "a", "b")
                .forTurn(durableSession(firstDrive())).execute(plan, Map.of(), null);

        assertFalse(outcome.completed());
        assertEquals("both", outcome.failedStep());
        assertTrue(outcome.reason().contains("unavailable"), outcome.reason());
        assertEquals(0, nowhere.totalSends());
    }

    @Test
    void aCancelledRedriveStillReplaysTheStepsAlreadyCommitted() {
        var agents = new PlanAgents().answer("a", "A").answer("b", "B").answer("research", "{\"score\": 1}");
        var desk = new ScriptedDesk(new ArrayList<>(List.of(PARK)));
        var support = PlanSupport.of("ceo", null, desk);
        var plan = Workflow.of("Commit then ask")
                .delegate("research", "analyze", Map.of(), "research")
                .fanOut("both", FanOutNode.Rule.all(),
                        Workflow.branch("a", "go", Map.of(), "va"),
                        Workflow.branch("b", "go", Map.of(), "vb"))
                .approve("Go on?", null)
                .build();
        var base = fleetOf(agents, "research", "a", "b").withPlanSupport(support);
        assertThrows(HumanInputParked.class,
                () -> base.forPromptTurn(durableSession(firstDrive())).execute(plan, Map.of(), null));

        var outcome = base.forPromptTurn(cancelledDurableSession(resume())).execute(plan, Map.of(), null);

        assertFalse(outcome.completed());
        assertEquals("step-3", outcome.failedStep(), "the committed steps replay; the gate is where it stops");
        assertEquals("the run was cancelled", outcome.reason());
        assertEquals("{\"score\": 1}", outcome.binding("research", String.class).orElseThrow());
        assertEquals(Map.of("va", "A", "vb", "B"), outcome.binding("both", Map.class).orElseThrow());
        assertEquals(3, agents.totalSends(), "nothing runs live on the cancelled drive");
    }

    // --- Step events stay paired ---

    /** Thrown by a journal standing in for a process that dies between two writes. */
    private static final class Crash extends Error {
        private static final long serialVersionUID = 1L;
    }

    /** A journal that dies the first time it is asked to record {@code StepEntered} of {@code path}. */
    private static final class CrashingJournal implements CoordinationJournal {
        private final InMemoryCoordinationJournal delegate = new InMemoryCoordinationJournal();
        private final String path;
        private boolean crashed;

        CrashingJournal(String path) {
            this.path = path;
        }

        @Override
        public void start() {
            delegate.start();
        }

        @Override
        public void stop() {
            delegate.stop();
        }

        @Override
        public void record(CoordinationEvent event) {
            if (!crashed && event instanceof CoordinationEvent.StepEntered entered && entered.stepPath().equals(path)) {
                crashed = true;
                throw new Crash();
            }
            delegate.record(event);
        }

        @Override
        public List<CoordinationEvent> retrieve(String coordinationId) {
            return delegate.retrieve(coordinationId);
        }

        @Override
        public List<CoordinationEvent> query(CoordinationQuery query) {
            return delegate.query(query);
        }

        @Override
        public CoordinationJournal inspector(
                CoordinationJournalInspector inspector) {
            delegate.inspector(inspector);
            return this;
        }
    }

    private static void assertPaired(List<CoordinationEvent> steps, String path, long times) {
        assertEquals(times, count(steps, CoordinationEvent.StepEntered.class, path), path + " entered");
        assertEquals(times, count(steps, CoordinationEvent.StepSettled.class, path), path + " settled");
    }

    @Test
    void aCrashBeforeAStepIsEnteredLeavesNoMarkerSoTheNextDriveEntersIt() {
        var journal = new CrashingJournal("report");
        var agents = researchAgents();
        var base = new JournalingAgentFleet(fleetOf(agents, "research", "writer")
                .withPlanSupport(PlanSupport.of("ceo", null, null)), journal, "ceo");

        assertThrows(Crash.class, () -> base.forTurn(durableSession(firstDrive()))
                .execute(researchThenWrite(), Map.of("company", "ACME"), null));
        var outcome = base.forTurn(durableSession(resume())).execute(researchThenWrite(), Map.of("company", "ACME"), null);

        assertTrue(outcome.completed(), outcome::reason);
        var steps = stepEvents(journal, "ceo");
        assertPaired(steps, "research", 1);
        assertPaired(steps, "report", 1);
    }

    @Test
    void aFailedStepRetriedOnADriveThatParksIsEnteredOnceForThatAttempt() {
        var journal = new InMemoryCoordinationJournal();
        var agents = researchAgents();
        var desk = new ScriptedDesk(new ArrayList<>(List.of(
                answering(new HumanAnswer.Declined<>("bob", "not yet")),
                PARK,
                answering(new HumanAnswer.Given<>(true, "bob")))));
        var base = new JournalingAgentFleet(fleetOf(agents, "research", "writer")
                .withPlanSupport(PlanSupport.of("ceo", null, desk)), journal, "ceo");

        assertEquals("step-2", base.forPromptTurn(durableSession(firstDrive()))
                .execute(gated(), Map.of("company", "ACME"), null).failedStep());
        assertThrows(HumanInputParked.class, () -> base.forPromptTurn(durableSession(resume("node-a", "node-b")))
                .execute(gated(), Map.of("company", "ACME"), null));
        var third = base.forPromptTurn(durableSession(resume("node-b", "node-c")))
                .execute(gated(), Map.of("company", "ACME"), null);

        assertTrue(third.completed(), third::reason);
        var steps = stepEvents(journal, "ceo");
        assertPaired(steps, "step-2", 2);
        assertPaired(steps, "research", 1);
        assertPaired(steps, "report", 1);
    }

    @Test
    void aConditionalThatFailedThenParksOnItsRetryIsEnteredOncePerAttempt() {
        var journal = new InMemoryCoordinationJournal();
        var agents = researchAgents();
        agents.failing = "writer";
        var desk = new ScriptedDesk(new ArrayList<>(List.of(PARK, answering(new HumanAnswer.Given<>(true, "bob")))));
        var base = new JournalingAgentFleet(fleetOf(agents, "research", "writer")
                .withPlanSupport(PlanSupport.of("ceo", null, desk)), journal, "ceo");
        var plan = Workflow.of("Maybe file")
                .delegate("research", "analyze", Map.of("company", Workflow.ref("input.company")), "research")
                .when("research.score >= 80", then -> then
                        .delegate("writer", "write", Map.of("name", Workflow.ref("research.name")), "report")
                        .approve("File it?", null))
                .build();

        var first = base.forPromptTurn(durableSession(firstDrive()))
                .execute(plan, Map.of("company", "ACME"), null, BRANCHING);
        assertEquals("step-2/then/report", first.failedStep());
        agents.failing = null;
        assertThrows(HumanInputParked.class, () -> base.forPromptTurn(durableSession(resume("node-a", "node-b")))
                .execute(plan, Map.of("company", "ACME"), null, BRANCHING));
        var third = base.forPromptTurn(durableSession(resume("node-b", "node-c")))
                .execute(plan, Map.of("company", "ACME"), null, BRANCHING);

        assertTrue(third.completed(), third::reason);
        var steps = stepEvents(journal, "ceo");
        assertPaired(steps, "step-2", 2);
        assertPaired(steps, "step-2/then/report", 2);
        assertPaired(steps, "step-2/then/step-3", 1);
        assertEquals(2, agents.sends("writer"));
    }

    // --- The application's policy narrows ---

    @Test
    void theApplicationPolicyNarrowsTheRosterToTheSkillsItAllows() {
        var agents = researchAgents();
        var fleet = fleetOf(agents, "research", "writer")
                .withPlanSupport(PlanSupport.of("app", Policy.allowlist("app", "research.search"), null));
        var delete = Workflow.of("Delete").delegate("research", "delete", Map.of(), "gone").build();

        var refused = fleet.execute(delete, Map.of(), null);

        assertFalse(refused.completed());
        assertNull(refused.failedStep());
        assertTrue(refused.reason().contains("research.delete"), refused.reason());
        assertEquals(0, agents.totalSends());

        var search = Workflow.of("Search").delegate("research", "search", Map.of(), "found").build();
        assertTrue(fleet.execute(search, Map.of(), null).completed());
        assertEquals(1, agents.sends("research"));

        var offRoster = fleetOf(agents, "writer")
                .withPlanSupport(PlanSupport.of("app", Policy.allowlist("app", "research.*"), null));
        assertTrue(offRoster.execute(search, Map.of(), null).reason().contains("not an agent of this fleet"),
                "an allowed skill of an agent outside the roster is still refused");
    }

    // --- The session given to execute ---

    @Test
    void aFleetBoundToNoTurnIsBoundToTheSessionItIsGiven() {
        var agents = researchAgents();
        var desk = new ScriptedDesk(new ArrayList<>(List.of(answering(new HumanAnswer.Given<>(true, "bob")))));
        var fleet = fleetOf(agents, "research", "writer").withPlanSupport(PlanSupport.of("ceo", null, desk));

        assertTrue(fleet.execute(gated(), Map.of("company", "ACME"), plainSession()).completed());
        assertEquals(List.of("turn"), desk.askedBy, "bound with forTurn: the desk never parks the run");

        var cancelled = plainSession();
        when(cancelled.isTurnCancelled()).thenReturn(true);
        var stopped = fleet.execute(gated(), Map.of("company", "ACME"), cancelled);
        assertEquals("research", stopped.failedStep());
        assertEquals("the run was cancelled", stopped.reason());
        assertEquals(1, agents.sends("research"), "the cancelled turn dispatches nothing");
    }

    @Test
    void aFleetAlreadyBoundKeepsItsTurn() {
        var desk = new ScriptedDesk(new ArrayList<>(List.of(answering(new HumanAnswer.Given<>(true, "bob")))));
        var bound = fleetOf(researchAgents(), "research", "writer")
                .withPlanSupport(PlanSupport.of("ceo", null, desk)).forPromptTurn(plainSession());
        var other = plainSession();
        when(other.isTurnCancelled()).thenReturn(true);

        assertTrue(bound.execute(gated(), Map.of("company", "ACME"), other).completed(),
                "the turn the fleet is bound to decides, not the session given");
        assertEquals(List.of("prompt"), desk.askedBy);
    }

    @Test
    void aFleetWithADeskRecordsItsQuestionsAsDurableSteps() {
        var desk = new ScriptedDesk(new ArrayList<>());
        assertEquals(Set.of(EffectKind.AGENT_CALL,
                        EffectKind.PLAN_STEP),
                fleetOf(new PlanAgents(), "a").durableSteps());
        assertTrue(fleetOf(new PlanAgents(), "a").withPlanSupport(PlanSupport.of("ceo", null, desk))
                .durableSteps().contains(EffectKind.HUMAN_INPUT));
    }

    // --- Arguments ---

    @Test
    void aLiteralNullInsideAnArgumentStaysNull() {
        var agents = new PlanAgents();
        var nested = new LinkedHashMap<String, Object>();
        nested.put("note", null);
        nested.put("who", Workflow.ref("input.who"));
        var list = new ArrayList<Object>();
        list.add(null);
        list.add("x");
        var plan = Workflow.of("Nulls").delegate("a", "go", Map.of("nested", nested, "list", list), "out").build();

        var outcome = fleetOf(agents, "a").execute(plan, Map.of("who", "alice"), null);

        assertTrue(outcome.completed(), outcome::reason);
        var sent = agents.args.get("a").getFirst();
        var expectedNested = new LinkedHashMap<String, Object>();
        expectedNested.put("note", null);
        expectedNested.put("who", "alice");
        assertEquals(expectedNested, sent.get("nested"));
        assertEquals(list, sent.get("list"));
    }
}
