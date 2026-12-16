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
package org.atmosphere.verifier;

import org.atmosphere.ai.tool.ToolRegistry;
import org.atmosphere.verifier.ast.ConditionalNode;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.PlanNode;
import org.atmosphere.verifier.ast.SymRef;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;
import org.atmosphere.verifier.checks.AllowlistVerifier;
import org.atmosphere.verifier.checks.AutomatonVerifier;
import org.atmosphere.verifier.checks.CapabilityVerifier;
import org.atmosphere.verifier.checks.StructureVerifier;
import org.atmosphere.verifier.checks.TaintVerifier;
import org.atmosphere.verifier.checks.WellFormednessVerifier;
import org.atmosphere.verifier.policy.AutomatonState;
import org.atmosphere.verifier.policy.AutomatonTransition;
import org.atmosphere.verifier.policy.ControlFlowMode;
import org.atmosphere.verifier.policy.Policy;
import org.atmosphere.verifier.policy.SecurityAutomaton;
import org.atmosphere.verifier.policy.TaintRule;
import org.atmosphere.verifier.spi.VerificationResult;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.atmosphere.verifier.ast.Workflow.branch;
import static org.atmosphere.verifier.ast.Workflow.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How every verifier handles delegates, fan-outs and human gates.
 */
class OrchestrationVerificationTest {

    private static final ToolRegistry REGISTRY = PlanFixtures.registryWithFixtureTools();

    private static Workflow wf(WorkflowStep... steps) {
        return new Workflow("goal", List.of(steps));
    }

    private static WorkflowStep step(String label, PlanNode node) {
        return new WorkflowStep(label, node);
    }

    private static DelegateNode delegate(String agent, String skill, Map<String, Object> args, String binding) {
        return new DelegateNode(agent, skill, args, binding);
    }

    private static List<String> paths(VerificationResult result) {
        return result.violations().stream().map(v -> v.astPath()).toList();
    }

    @Nested
    class Allowlist {

        private final AllowlistVerifier verifier = new AllowlistVerifier();

        @Test
        void delegateAllowedByExactName() {
            var plan = wf(step("r", delegate("research", "analyze", Map.of(), "r")));
            assertTrue(verifier.verify(plan, Policy.allowlist("p", "research.analyze"), REGISTRY).isOk());
        }

        @Test
        void delegateAllowedByAgentWildcardWithoutRegistryLookup() {
            var plan = wf(step("r", delegate("research", "analyze", Map.of(), "r")));
            assertTrue(verifier.verify(plan, Policy.allowlist("p", "research.*"), REGISTRY).isOk());
        }

        @Test
        void delegateOfAnotherAgentIsRefused() {
            var plan = wf(step("r", delegate("billing", "refund", Map.of(), "r")));
            var result = verifier.verify(plan, Policy.allowlist("p", "research.*"), REGISTRY);
            assertFalse(result.isOk());
            assertEquals(List.of("steps[0].agent"), paths(result));
            assertTrue(result.violations().get(0).message().contains("billing.refund"));
        }

        /**
         * A disallowed delegate hidden inside a fan-out must be refused: the
         * walk once skipped every node it did not know.
         */
        @Test
        void disallowedDelegateInsideFanOutIsRefused() {
            var plan = wf(step("fan", new FanOutNode(List.of(
                    branch("research", "analyze", Map.of(), "market"),
                    branch("billing", "refund", Map.of(), "money")),
                    FanOutNode.Rule.all(), "gathered")));
            var result = verifier.verify(plan, Policy.allowlist("p", "research.*"), REGISTRY);
            assertFalse(result.isOk());
            assertEquals(List.of("steps[0].branches[1].agent"), paths(result));
        }

        @Test
        void agentWildcardDoesNotAdmitToolCalls() {
            var plan = wf(step("t", new ToolCallNode("research.analyze", Map.of(), "r")));
            var result = verifier.verify(plan, Policy.allowlist("p", "research.*"), REGISTRY);
            assertFalse(result.isOk());
            assertEquals(List.of("steps[0].toolName"), paths(result));
        }

        @Test
        void gateNeedsNoAllowlistEntry() {
            var plan = wf(step("g", new HumanGateNode("ok?", null, List.of())));
            assertTrue(verifier.verify(plan, Policy.allowlist("p"), REGISTRY).isOk());
        }
    }

    @Nested
    class Capability {

        private final CapabilityVerifier verifier = new CapabilityVerifier();

        private final Policy policy = Policy.allowlist("p", "research.*")
                .withCapabilities(Set.of("net"), Map.of("research.analyze", Set.of("net", "pii")));

        @Test
        void delegateRequirementsAreChecked() {
            var plan = wf(step("r", delegate("research", "analyze", Map.of(), "r")));
            var result = verifier.verify(plan, policy, REGISTRY);
            assertEquals(List.of("steps[0].agent"), paths(result));
            assertTrue(result.violations().get(0).message().contains("pii"));
        }

        @Test
        void fanOutBranchRequirementsAreChecked() {
            var plan = wf(step("fan", new FanOutNode(List.of(
                    branch("research", "summarize", Map.of(), "a"),
                    branch("research", "analyze", Map.of(), "b")),
                    FanOutNode.Rule.first(), "gathered")));
            assertEquals(List.of("steps[0].branches[1].agent"), paths(verifier.verify(plan, policy, REGISTRY)));
        }
    }

    @Nested
    class WellFormedness {

        private final WellFormednessVerifier verifier = new WellFormednessVerifier();
        private final Policy policy = Policy.allowlist("p");

        @Test
        void delegateBindingEntersScope() {
            var plan = wf(
                    step("r", delegate("risk", "score", Map.of(), "risk")),
                    step("s", new ToolCallNode(PlanFixtures.SEND, Map.of("body", ref("risk.score")), null)));
            assertTrue(verifier.verify(plan, policy, REGISTRY).isOk());
        }

        @Test
        void delegateArgumentsAreScopeChecked() {
            var plan = wf(step("r", delegate("risk", "score", Map.of("x", Map.of("deep", ref("ghost"))), "risk")));
            assertEquals(List.of("steps[0].arguments.x.deep"), paths(verifier.verify(plan, policy, REGISTRY)));
        }

        @Test
        void inputIsAlwaysInScope() {
            var plan = wf(step("r", delegate("risk", "score", Map.of("c", ref("input.company")), "risk")));
            assertTrue(verifier.verify(plan, policy, REGISTRY).isOk());
        }

        @Test
        void noStepMayBindInput() {
            var plan = wf(step("r", delegate("risk", "score", Map.of(), "input")));
            assertEquals(List.of("steps[0].resultBinding"), paths(verifier.verify(plan, policy, REGISTRY)));
        }

        @Test
        void bindingMustBeAPlainName() {
            var plan = wf(step("t", new ToolCallNode(PlanFixtures.FETCH, Map.of(), "a.b")));
            assertEquals(List.of("steps[0].resultBinding"), paths(verifier.verify(plan, policy, REGISTRY)));
        }

        @Test
        void branchesReadTheIncomingScopeOnlyAndOnlyTheFanOutBindingSurvives() {
            var plan = wf(
                    step("seed", new ToolCallNode(PlanFixtures.FETCH, Map.of(), "seed")),
                    step("fan", new FanOutNode(List.of(
                            branch("a", "x", Map.of("in", ref("seed")), "first"),
                            // A branch cannot read a sibling branch's output.
                            branch("b", "y", Map.of("in", ref("first")), "second")),
                            FanOutNode.Rule.all(), "gathered")),
                    step("use", new ToolCallNode(PlanFixtures.SEND, Map.of(
                            "ok", ref("gathered.first"),
                            // Branch bindings never enter scope after the fan-out.
                            "bad", ref("second")), null)));
            assertEquals(List.of("steps[1].branches[1].arguments.in", "steps[2].arguments.bad"),
                    paths(verifier.verify(plan, policy, REGISTRY)));
        }

        @Test
        void firstWhereConditionReadsOnlyOutcomeNames() {
            var ok = wf(step("fan", new FanOutNode(List.of(branch("a", "x", Map.of(), "k")),
                    FanOutNode.Rule.firstWhere("text.score >= 80"), "g")));
            assertTrue(verifier.verify(ok, policy, REGISTRY).isOk());
            var bad = wf(step("fan", new FanOutNode(List.of(branch("a", "x", Map.of(), "k")),
                    FanOutNode.Rule.firstWhere("score >= 80"), "g")));
            assertEquals(List.of("steps[0].rule.condition"), paths(verifier.verify(bad, policy, REGISTRY)));
        }

        @Test
        void gateBindsNothing() {
            var plan = wf(
                    step("g", new HumanGateNode("go?", Duration.ofMinutes(5), List.of("alice"))),
                    step("t", new ToolCallNode(PlanFixtures.SEND, Map.of("b", ref("g")), null)));
            assertEquals(List.of("steps[1].arguments.b"), paths(verifier.verify(plan, policy, REGISTRY)));
        }

        @Test
        void predicateScopeUsesTheHeadOfADottedName() {
            var plan = wf(
                    step("r", delegate("risk", "score", Map.of(), "risk")),
                    step("c", new ConditionalNode("risk.score >= @input.limit",
                            List.of(), List.of())));
            assertTrue(verifier.verify(plan, policy, REGISTRY).isOk());
        }

        @Test
        void malformedPathIsRefused() {
            var plan = wf(step("t", new ToolCallNode(PlanFixtures.SEND, Map.of("b", new SymRef("input..x")), null)));
            assertEquals(List.of("steps[0].arguments.b"), paths(verifier.verify(plan, policy, REGISTRY)));
        }

        /** A dotted read of a fan-out's binding names one of its branch keys. */
        @Test
        void aFanOutKeyThatNoBranchBindsIsRefused() {
            var plan = Workflow.of("g")
                    .fanOut("research", FanOutNode.Rule.all(),
                            branch("a", "x", Map.of(), "market"),
                            branch("b", "y", Map.of(), "finance"))
                    .delegate("w", "write", Map.of(
                            "ok", ref("research.market.score"),
                            "whole", ref("research"),
                            "typo", ref("research.markt")), "report")
                    .build();
            assertEquals(List.of("steps[1].arguments.typo"), paths(verifier.verify(plan, policy, REGISTRY)));

            var predicate = Workflow.of("g")
                    .fanOut("research", FanOutNode.Rule.all(), branch("a", "x", Map.of(), "market"))
                    .when("research.finance == high", then -> then.approve("go?", null))
                    .build();
            assertEquals(List.of("steps[1].predicate"), paths(verifier.verify(predicate, policy, REGISTRY)));
        }

        @Test
        void aBindingThatReplacesAFanOutDropsItsKeys() {
            var plan = Workflow.of("g")
                    .fanOut("research", FanOutNode.Rule.all(), branch("a", "x", Map.of(), "market"))
                    .delegate("r", "redo", Map.of(), "research")
                    .delegate("w", "write", Map.of("any", ref("research.anything")), "report")
                    .build();
            assertTrue(verifier.verify(plan, policy, REGISTRY).isOk());
        }
    }

    @Nested
    class Taint {

        private final TaintVerifier verifier = new TaintVerifier();

        private final Policy policy = new Policy("p", Set.of(),
                List.of(new TaintRule("no-leak", "inbox.read", PlanFixtures.SEND, "body")), List.of());

        @Test
        void delegateIsASourceAndADottedRefCarriesItsHeadTaint() {
            var plan = wf(
                    step("read", delegate("inbox", "read", Map.of(), "mail")),
                    step("send", new ToolCallNode(PlanFixtures.SEND, Map.of("body", ref("mail.body")), null)));
            var result = verifier.verify(plan, policy, REGISTRY);
            assertEquals(List.of("steps[1].arguments.body"), paths(result));
        }

        @Test
        void delegateIsASink() {
            var sinkPolicy = new Policy("p", Set.of(),
                    List.of(new TaintRule("no-leak", PlanFixtures.FETCH, "mailer.send", "body")), List.of());
            var plan = wf(
                    step("f", new ToolCallNode(PlanFixtures.FETCH, Map.of(), "emails")),
                    step("s", delegate("mailer", "send", Map.of("body", ref("emails")), null)));
            assertEquals(List.of("steps[1].arguments.body"), paths(verifier.verify(plan, sinkPolicy, REGISTRY)));
        }

        @Test
        void fanOutBindingCarriesTheUnionOfItsBranches() {
            var plan = wf(
                    step("fan", new FanOutNode(List.of(
                            branch("inbox", "read", Map.of(), "mail"),
                            branch("web", "search", Map.of(), "web")),
                            FanOutNode.Rule.all(), "found")),
                    step("send", new ToolCallNode(PlanFixtures.SEND, Map.of("body", ref("found.web")), null)));
            // Reference-level analysis: the gathered map is tainted as a whole.
            assertEquals(List.of("steps[1].arguments.body"), paths(verifier.verify(plan, policy, REGISTRY)));
        }

        @Test
        void sinkInsideABranchIsChecked() {
            var sinkPolicy = new Policy("p", Set.of(),
                    List.of(new TaintRule("no-leak", PlanFixtures.FETCH, "mailer.send", "body")), List.of());
            var plan = wf(
                    step("f", new ToolCallNode(PlanFixtures.FETCH, Map.of(), "emails")),
                    step("fan", new FanOutNode(List.of(
                            branch("web", "search", Map.of(), "web"),
                            branch("mailer", "send", Map.of("body", ref("emails")), "sent")),
                            FanOutNode.Rule.all(), "out")));
            assertEquals(List.of("steps[1].branches[1].arguments.body"),
                    paths(verifier.verify(plan, sinkPolicy, REGISTRY)));
        }

        @Test
        void untaintedFanOutPasses() {
            var plan = wf(
                    step("fan", new FanOutNode(List.of(branch("web", "search", Map.of(), "web")),
                            FanOutNode.Rule.all(), "found")),
                    step("send", new ToolCallNode(PlanFixtures.SEND, Map.of("body", ref("found")), null)));
            assertTrue(verifier.verify(plan, policy, REGISTRY).isOk());
        }
    }

    @Nested
    class Automaton {

        private final AutomatonVerifier verifier = new AutomatonVerifier();

        /** {@code auth.login} must happen before {@code feed.post}. */
        private SecurityAutomaton loginBeforePost() {
            return new SecurityAutomaton("login-before-post",
                    List.of(new AutomatonState("anon", false),
                            new AutomatonState("in", false),
                            new AutomatonState("error", true)),
                    List.of(new AutomatonTransition("anon", "in", "auth.login", null),
                            new AutomatonTransition("anon", "error", "feed.post", null),
                            new AutomatonTransition("in", "in", "feed.post", null)),
                    "anon");
        }

        private Policy policy() {
            return new Policy("p", Set.of(), List.of(), List.of(loginBeforePost()));
        }

        @Test
        void delegatesInOrderPass() {
            var plan = wf(
                    step("login", delegate("auth", "login", Map.of(), null)),
                    step("post", delegate("feed", "post", Map.of(), null)));
            assertTrue(verifier.verify(plan, policy(), REGISTRY).isOk());
        }

        @Test
        void delegateOutOfOrderIsRefused() {
            var plan = wf(step("post", delegate("feed", "post", Map.of(), null)));
            assertEquals(List.of("steps[0].agent"), paths(verifier.verify(plan, policy(), REGISTRY)));
        }

        /**
         * Listed in a safe order, but branches run concurrently: the post
         * may happen before the login.
         */
        @Test
        void fanOutBranchesInAnyOrderAreExplored() {
            var plan = wf(step("fan", new FanOutNode(List.of(
                    branch("auth", "login", Map.of(), "a"),
                    branch("feed", "post", Map.of(), "b")),
                    FanOutNode.Rule.all(), "g")));
            var result = verifier.verify(plan, policy(), REGISTRY);
            assertFalse(result.isOk());
            assertEquals(List.of("steps[0].branches[1].agent"), paths(result));
        }

        @Test
        void fanOutAfterLoginPasses() {
            var plan = wf(
                    step("login", delegate("auth", "login", Map.of(), null)),
                    step("fan", new FanOutNode(List.of(
                            branch("feed", "post", Map.of(), "a"),
                            branch("feed", "post", Map.of("n", 2), "b")),
                            FanOutNode.Rule.atLeast(1), "g")),
                    step("after", delegate("feed", "post", Map.of(), null)));
            assertTrue(verifier.verify(plan, policy(), REGISTRY).isOk());
        }

        /** A non-all rule may cancel the login branch, so the later post is unsafe. */
        @Test
        void firstRuleMayCancelTheLogin() {
            var plan = wf(
                    step("fan", new FanOutNode(List.of(
                            branch("auth", "login", Map.of(), "a"),
                            branch("web", "search", Map.of(), "b")),
                            FanOutNode.Rule.first(), "g")),
                    step("post", delegate("feed", "post", Map.of(), null)));
            assertEquals(List.of("steps[1].agent"), paths(verifier.verify(plan, policy(), REGISTRY)));
        }

        @Test
        void allRuleGuaranteesEveryBranchRan() {
            var plan = wf(
                    step("fan", new FanOutNode(List.of(
                            branch("auth", "login", Map.of(), "a"),
                            branch("web", "search", Map.of(), "b")),
                            FanOutNode.Rule.all(), "g")),
                    step("post", delegate("feed", "post", Map.of(), null)));
            assertTrue(verifier.verify(plan, policy(), REGISTRY).isOk());
        }

        @Test
        void tooManyOrderedBranchesAreRefused() {
            var branches = new ArrayList<DelegateNode>();
            for (int i = 0; i < 11; i++) {
                branches.add(branch("auth", "login", Map.of(), "b" + i));
            }
            var plan = wf(step("fan", new FanOutNode(branches, FanOutNode.Rule.all(), "g")));
            assertEquals(List.of("steps[0].branches"), paths(verifier.verify(plan, policy(), REGISTRY)));
        }

        @Test
        void branchesWithoutTransitionsDoNotCountTowardTheCap() {
            var branches = new ArrayList<DelegateNode>();
            for (int i = 0; i < 20; i++) {
                branches.add(branch("web", "search", Map.of(), "b" + i));
            }
            var plan = wf(step("fan", new FanOutNode(branches, FanOutNode.Rule.all(), "g")));
            assertTrue(verifier.verify(plan, policy(), REGISTRY).isOk());
        }

        @Test
        void gateMovesNoAutomaton() {
            var plan = wf(
                    step("g", new HumanGateNode("go?", null, null)),
                    step("login", delegate("auth", "login", Map.of(), null)),
                    step("post", delegate("feed", "post", Map.of(), null)));
            assertTrue(verifier.verify(plan, policy(), REGISTRY).isOk());
        }

        /**
         * JSON text with a duplicate key has no single value to prove a guard
         * over: the guard is unknown, so the error state stays reachable.
         */
        @Test
        void aGuardOverJsonWithADuplicateKeyIsNotProvenFalse() {
            var automaton = new SecurityAutomaton("cap",
                    List.of(new AutomatonState("ok", false), new AutomatonState("error", true)),
                    List.of(new AutomatonTransition("ok", "error", "payments.transfer", "order.amount > 1000")),
                    "ok");
            var policy = new Policy("p", Set.of(), List.of(), List.of(automaton));
            var safe = wf(step("pay", delegate("payments", "transfer",
                    Map.of("order", "{\"amount\":1}"), null)));
            assertTrue(verifier.verify(safe, policy, REGISTRY).isOk());
            var smuggled = wf(step("pay", delegate("payments", "transfer",
                    Map.of("order", "{\"amount\":5000,\"amount\":1}"), null)));
            assertEquals(List.of("steps[0].agent"), paths(verifier.verify(smuggled, policy, REGISTRY)));
        }
    }

    /**
     * A rule keyed {@code agent.*} applies to every delegate of that agent in
     * every verifier, not only the allowlist: a wildcard rule that matched
     * nothing would be ignored, fail-open.
     */
    @Nested
    class AgentWildcard {

        @Test
        void aCapabilityRequirementKeyedOnTheAgentWildcardApplies() {
            var policy = Policy.allowlist("p", "crm.*")
                    .withCapabilities(Set.of(), Map.of("crm.*", Set.of("net")));
            var plan = wf(
                    step("s", delegate("crm", "send", Map.of(), null)),
                    step("f", new FanOutNode(List.of(branch("crm", "sync", Map.of(), "k")),
                            FanOutNode.Rule.all(), "g")));
            var result = new CapabilityVerifier().verify(plan, policy, REGISTRY);
            assertEquals(List.of("steps[0].agent", "steps[1].branches[0].agent"), paths(result));
        }

        @Test
        void anAgentWildcardDoesNotMatchAToolCall() {
            var policy = Policy.allowlist("p", "crm.send")
                    .withCapabilities(Set.of(), Map.of("crm.*", Set.of("net")));
            var plan = wf(step("t", new ToolCallNode("crm.send", Map.of(), "e")));
            assertTrue(new CapabilityVerifier().verify(plan, policy, REGISTRY).isOk());
        }

        @Test
        void aTaintRuleKeyedOnAgentWildcardsRefusesTheLeak() {
            var policy = new Policy("p", Set.of(),
                    List.of(new TaintRule("no-leak", "inbox.*", "mailer.*", "body")), List.of());
            var plan = wf(
                    step("read", delegate("inbox", "read", Map.of(), "mail")),
                    step("send", delegate("mailer", "send", Map.of("body", ref("mail.body")), null)));
            assertEquals(List.of("steps[1].arguments.body"),
                    paths(new TaintVerifier().verify(plan, policy, REGISTRY)));
        }

        @Test
        void anAutomatonTransitionKeyedOnAnAgentWildcardFires() {
            var automaton = new SecurityAutomaton("no-feed",
                    List.of(new AutomatonState("ok", false), new AutomatonState("error", true)),
                    List.of(new AutomatonTransition("ok", "error", "feed.*", null)),
                    "ok");
            var policy = new Policy("p", Set.of(), List.of(), List.of(automaton));
            var direct = wf(step("post", delegate("feed", "post", Map.of(), null)));
            assertEquals(List.of("steps[0].agent"), paths(new AutomatonVerifier().verify(direct, policy, REGISTRY)));
            var branched = wf(step("fan", new FanOutNode(List.of(
                    branch("web", "search", Map.of(), "a"),
                    branch("feed", "post", Map.of(), "b")),
                    FanOutNode.Rule.all(), "g")));
            assertEquals(List.of("steps[0].branches[1].agent"),
                    paths(new AutomatonVerifier().verify(branched, policy, REGISTRY)));
        }
    }

    @Nested
    class Structure {

        private final StructureVerifier verifier = new StructureVerifier();

        @Test
        void linearOnlyAdmitsDelegatesFanOutsAndGates() {
            var plan = wf(
                    step("d", delegate("a", "x", Map.of(), "d")),
                    step("f", new FanOutNode(List.of(branch("a", "y", Map.of(), "k")), FanOutNode.Rule.all(), "f")),
                    step("g", new HumanGateNode("go?", null, null)));
            var policy = Policy.allowlist("p");
            assertEquals(ControlFlowMode.LINEAR_ONLY, policy.controlFlow());
            assertTrue(verifier.verify(plan, policy, REGISTRY).isOk());
        }

        @Test
        void linearOnlyStillRefusesConditionals() {
            var plan = Workflow.of("g")
                    .delegate("a", "x", Map.of(), "d")
                    .when("d == yes", then -> then.approve("sure?", null))
                    .build();
            var result = verifier.verify(plan, Policy.allowlist("p"), REGISTRY);
            assertEquals(List.of("steps[1]"), paths(result));
        }
    }
}
