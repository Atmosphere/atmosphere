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

import org.atmosphere.verifier.ast.ConditionalNode;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.SymRef;
import org.atmosphere.verifier.ast.SymRefPath;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;
import org.atmosphere.verifier.execute.UnresolvedSymRefException;
import org.atmosphere.verifier.execute.WorkflowExecutionException;
import org.atmosphere.verifier.execute.WorkflowExecutor;
import org.atmosphere.verifier.policy.Condition;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.atmosphere.verifier.ast.Workflow.branch;
import static org.atmosphere.verifier.ast.Workflow.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The orchestration node records, the builder, reference paths and the
 * executor's refusal of fleet-only steps.
 */
class OrchestrationAstTest {

    // ── nodes ───────────────────────────────────────────────────────────

    @Test
    void delegateNamesItselfAgentDotSkill() {
        var d = new DelegateNode("research", "analyze", Map.of("q", ref("input.q")), "r", "com.acme.Report");
        assertEquals("research.analyze", d.toolName());
        assertTrue(d.hasResultBinding());
        assertEquals("com.acme.Report", d.outputType());
    }

    @Test
    void delegateRefusesDottedOrBlankNames() {
        assertThrows(IllegalArgumentException.class, () -> new DelegateNode("a.b", "x", Map.of(), null));
        assertThrows(IllegalArgumentException.class, () -> new DelegateNode("a", "x.y", Map.of(), null));
        assertThrows(IllegalArgumentException.class, () -> new DelegateNode(" ", "x", Map.of(), null));
    }

    @Test
    void delegateCopiesItsArguments() {
        var args = new HashMap<String, Object>(Map.of("k", 1));
        var d = new DelegateNode("a", "x", args, null);
        args.put("k", 2);
        assertEquals(1, d.arguments().get("k"));
    }

    @Test
    void fanOutValidatesItsBranches() {
        var a = branch("a", "x", Map.of(), "k");
        assertThrows(IllegalArgumentException.class,
                () -> new FanOutNode(List.of(), FanOutNode.Rule.all(), "g"));
        assertThrows(IllegalArgumentException.class,
                () -> new FanOutNode(List.of(a, branch("b", "y", Map.of(), "k")), FanOutNode.Rule.all(), "g"));
        assertThrows(IllegalArgumentException.class,
                () -> new FanOutNode(List.of(branch("a", "x", Map.of(), null)), FanOutNode.Rule.all(), "g"));
        assertThrows(IllegalArgumentException.class,
                () -> new FanOutNode(List.of(a), FanOutNode.Rule.all(), " "));
        assertThrows(IllegalArgumentException.class,
                () -> new FanOutNode(List.of(a), FanOutNode.Rule.atLeast(2), "g"));
    }

    @Test
    void rulesValidateAndCarryADeadline() {
        assertThrows(IllegalArgumentException.class, () -> FanOutNode.Rule.atLeast(0));
        assertThrows(IllegalArgumentException.class, () -> FanOutNode.Rule.firstWhere("no operator"));
        assertThrows(IllegalArgumentException.class, () -> FanOutNode.Rule.all().within(Duration.ZERO));
        var rule = FanOutNode.Rule.atLeast(2).within(Duration.ofSeconds(30));
        assertEquals(new FanOutNode.Rule.AtLeast(2, Duration.ofSeconds(30)), rule);
        assertNull(FanOutNode.Rule.first().deadline());
        assertEquals(new FanOutNode.Rule.FirstWhere("success == true", Duration.ofMinutes(1)),
                FanOutNode.Rule.firstWhere("success == true").within(Duration.ofMinutes(1)));
    }

    @Test
    void gateValidatesItsTimeout() {
        assertThrows(IllegalArgumentException.class, () -> new HumanGateNode(" ", null, null));
        assertThrows(IllegalArgumentException.class, () -> new HumanGateNode("ok?", Duration.ZERO, null));
        assertThrows(IllegalArgumentException.class, () -> new HumanGateNode("ok?", Duration.ofDays(31), null));
        var gate = new HumanGateNode("ok?", Duration.ofDays(30), null);
        assertEquals(List.of(), gate.reviewers());
    }

    // ── builder ─────────────────────────────────────────────────────────

    @Test
    void builderProducesTheRecordTreeWithUniqueLabels() {
        Workflow built = Workflow.of("Assess")
                .call(PlanFixtures.FETCH, Map.of("folder", "inbox"), "emails")
                .fanOut("research", FanOutNode.Rule.all(),
                        branch("market", "analyze", Map.of("c", ref("input.company")), "market"),
                        branch("finance", "analyze", Map.of("c", ref("input.company")), "finance", String.class))
                .delegate("risk", "score", Map.of("findings", ref("research")), "risk", null)
                .when("risk.score >= 80",
                        then -> then.approve("Proceed?", Duration.ofHours(1), "alice"),
                        otherwise -> otherwise.call("notify", PlanFixtures.SEND, Map.of(), null))
                .approve("Final?", null)
                .build();

        var expected = new Workflow("Assess", List.of(
                new WorkflowStep("emails", new ToolCallNode(PlanFixtures.FETCH, Map.of("folder", "inbox"), "emails")),
                new WorkflowStep("research", new FanOutNode(List.of(
                        new DelegateNode("market", "analyze", Map.of("c", new SymRef("input.company")), "market"),
                        new DelegateNode("finance", "analyze", Map.of("c", new SymRef("input.company")),
                                "finance", "java.lang.String")),
                        FanOutNode.Rule.all(), "research")),
                new WorkflowStep("risk", new DelegateNode("risk", "score",
                        Map.of("findings", new SymRef("research")), "risk")),
                new WorkflowStep("step-4", new ConditionalNode("risk.score >= 80",
                        List.of(new WorkflowStep("step-5",
                                new HumanGateNode("Proceed?", Duration.ofHours(1), List.of("alice")))),
                        List.of(new WorkflowStep("notify",
                                new ToolCallNode(PlanFixtures.SEND, Map.of(), null))))),
                new WorkflowStep("step-7", new HumanGateNode("Final?", null, List.of()))));
        assertEquals(expected, built);
    }

    @Test
    void builderRefusesDuplicateLabelsAndDisambiguatesGeneratedOnes() {
        assertThrows(IllegalArgumentException.class, () -> Workflow.of("g")
                .call("same", PlanFixtures.FETCH, Map.of(), null)
                .call("same", PlanFixtures.FETCH, Map.of(), null));
        Workflow wf = Workflow.of("g")
                .call(PlanFixtures.FETCH, Map.of(), "x")
                .call(PlanFixtures.FETCH, Map.of(), "x")
                .build();
        assertEquals(List.of("x", "x-2"), wf.steps().stream().map(WorkflowStep::label).toList());
    }

    // ── reference paths ─────────────────────────────────────────────────

    @Test
    void pathHeadAndShape() {
        assertEquals("risk", SymRefPath.head("risk.score"));
        assertEquals("items", SymRefPath.head("items[0].name"));
        assertEquals("plain", SymRefPath.head("plain"));
        assertFalse(SymRefPath.hasTail("plain"));
        assertTrue(SymRefPath.isWellFormed("a.b[12].c"));
        assertFalse(SymRefPath.isWellFormed("a..b"));
        assertFalse(SymRefPath.isWellFormed("a[x]"));
        assertFalse(SymRefPath.isWellFormed("a[1"));
        assertFalse(SymRefPath.isWellFormed(".a"));
        assertFalse(SymRefPath.isWellFormed("a]"));
    }

    @Test
    void pathNavigatesMapsListsAndJsonText() {
        Map<String, Object> env = Map.of(
                "map", Map.of("risk", Map.of("score", 91)),
                "list", List.of("zero", Map.of("name", "one")),
                "json", "{\"items\":[{\"title\":\"first\"}],\"score\":7}",
                "text", "plain words");
        assertEquals(Optional.of(91), SymRefPath.resolve(env, "map.risk.score"));
        assertEquals(Optional.of("one"), SymRefPath.resolve(env, "list[1].name"));
        assertEquals(Optional.of("first"), SymRefPath.resolve(env, "json.items[0].title"));
        assertEquals(Optional.of(7), SymRefPath.resolve(env, "json.score"));
        assertEquals(Optional.empty(), SymRefPath.resolve(env, "json.missing"));
        assertEquals(Optional.empty(), SymRefPath.resolve(env, "list[5]"));
        assertEquals(Optional.empty(), SymRefPath.resolve(env, "text.field"));
        assertEquals(Optional.empty(), SymRefPath.resolve(env, "ghost.field"));
        assertEquals(Optional.empty(), SymRefPath.resolve(env, "json..score"));
    }

    @Test
    void executorResolvesPathsAndReportsMissingOnes() {
        var captured = new ArrayList<Map<String, Object>>();
        var executor = new WorkflowExecutor((tool, args) -> {
            captured.add(args);
            return "{\"score\":42,\"tags\":[\"a\",\"b\"]}";
        });
        Workflow plan = Workflow.of("g")
                .call(PlanFixtures.FETCH, Map.of(), "risk")
                .call(PlanFixtures.SEND, Map.of(
                        "score", ref("risk.score"),
                        "nested", Map.of("tag", ref("risk.tags[1]")),
                        "who", ref("input.name"),
                        "raw", ref("risk")), null)
                .build();
        executor.run(plan, Map.of("input", Map.of("name", "Alice")));
        Map<String, Object> sent = captured.get(1);
        assertEquals(42, sent.get("score"));
        assertEquals(Map.of("tag", "b"), sent.get("nested"));
        assertEquals("Alice", sent.get("who"));
        // A plain reference is passed through untouched.
        assertEquals("{\"score\":42,\"tags\":[\"a\",\"b\"]}", sent.get("raw"));

        Workflow missing = Workflow.of("g")
                .call(PlanFixtures.FETCH, Map.of(), "risk")
                .call(PlanFixtures.SEND, Map.of("x", ref("risk.nope")), null)
                .build();
        var ex = assertThrows(UnresolvedSymRefException.class, () -> executor.run(missing, Map.of()));
        assertEquals("risk.nope", ex.ref());
    }

    @Test
    void conditionReadsDottedNamesOnBothSides() {
        Map<String, Object> env = Map.of(
                "risk", "{\"score\":85}",
                "limits", Map.of("max", 80));
        assertTrue(Condition.parse("risk.score >= 80").evaluate(env));
        assertTrue(Condition.parse("risk.score > @limits.max").evaluate(env));
        assertFalse(Condition.parse("@risk.score < @limits.max").evaluate(env));
        assertThrows(IllegalArgumentException.class, () -> Condition.parse("risk.nope == 1").evaluate(env));
        // An exactly bound dotted key still wins.
        assertTrue(Condition.parse("a.b == 1").evaluate(Map.of("a.b", 1)));
    }

    @Test
    void staticConditionOverAnUnresolvedPathIsUnknownNeverFalse() {
        Map<String, Object> args = Map.of("order", Map.of("amount", 10), "ref", new SymRef("x"));
        assertEquals(Condition.Tristate.TRUE, Condition.parse("order.amount < 100").evaluateStatic(args));
        assertEquals(Condition.Tristate.UNKNOWN, Condition.parse("order.missing < 100").evaluateStatic(args));
        assertEquals(Condition.Tristate.UNKNOWN, Condition.parse("ref.amount < 100").evaluateStatic(args));
    }

    @Test
    void aPathNameHoldsOnlyIdentifierCharacters() {
        assertTrue(SymRefPath.isWellFormed("a_b-c.d_e[0].F9"));
        assertTrue(SymRefPath.isWellFormed("_x"));
        for (String bad : List.of("my var", "a.b c", "a.\"b\"", "a.b==c", "a b.c", "1a", "a.9", "a.b'c",
                "a.b!", "a.<b")) {
            assertFalse(SymRefPath.isWellFormed(bad), bad);
        }
    }

    @Test
    void aConditionFindsItsOperatorOutsideAQuotedLiteral() {
        var condition = Condition.parse("risk.level != \"a==b\"");
        assertEquals(java.util.Set.of("risk.level"), condition.referencedNames());
        assertTrue(condition.evaluate(Map.of("risk", Map.of("level", "low"))));
        assertFalse(condition.evaluate(Map.of("risk", Map.of("level", "a==b"))));
        assertTrue(Condition.parse("name == 'x<y'").evaluate(Map.of("name", "x<y")));
        assertTrue(Condition.parse("n<=2").evaluate(Map.of("n", 2)));
    }

    @Test
    void jsonTextWithADuplicateKeyDoesNotResolve() {
        Map<String, Object> env = Map.of("order", "{\"amount\":5000,\"amount\":1}");
        assertEquals(Optional.empty(), SymRefPath.resolve(env, "order.amount"));
        assertEquals(Condition.Tristate.UNKNOWN, Condition.parse("order.amount > 1000").evaluateStatic(env));
        assertThrows(IllegalArgumentException.class, () -> Condition.parse("order.amount > 1000").evaluate(env));
    }

    /**
     * {@code input} is always in scope for the verifier, so the executor
     * binds it: a plan run without one reads an empty input, and a field of
     * it that is missing is an unresolved reference, not a verifier bug.
     */
    @Test
    void theExecutorBindsAnEmptyInputWhenTheCallerGivesNone() {
        var captured = new ArrayList<Map<String, Object>>();
        var executor = new WorkflowExecutor((tool, args) -> {
            captured.add(args);
            return "ok";
        });
        Workflow plan = Workflow.of("g").call(PlanFixtures.SEND, Map.of("whole", ref("input")), null).build();
        var env = executor.run(plan, Map.of());
        assertEquals(Map.of(), captured.get(0).get("whole"));
        assertEquals(Map.of(), env.get(Workflow.INPUT_BINDING));

        Workflow field = Workflow.of("g").call(PlanFixtures.SEND, Map.of("c", ref("input.company")), null).build();
        var ex = assertThrows(UnresolvedSymRefException.class, () -> executor.run(field, Map.of()));
        assertEquals("input.company", ex.ref());
        assertFalse(ex.getMessage().contains("WellFormednessVerifier"), ex.getMessage());

        executor.run(field, Map.of(Workflow.INPUT_BINDING, Map.of("company", "ACME")));
        assertEquals("ACME", captured.get(captured.size() - 1).get("c"));
    }

    @Test
    void aHandBuiltConditionalRegistersItsNestedLabels() {
        var nested = new ConditionalNode("x == 1",
                List.of(new WorkflowStep("inner", new HumanGateNode("go?", null, null))), List.of());
        var builder = Workflow.of("g").step("outer", nested);
        assertThrows(IllegalArgumentException.class,
                () -> builder.approve("again?", null).step("inner", new HumanGateNode("dup?", null, null)));
        var twice = new ConditionalNode("x == 1",
                List.of(new WorkflowStep("same", new HumanGateNode("a?", null, null))),
                List.of(new WorkflowStep("same", new HumanGateNode("b?", null, null))));
        assertThrows(IllegalArgumentException.class, () -> Workflow.of("g").step("c", twice));
    }

    // ── executor refusal ────────────────────────────────────────────────

    @Test
    void executorRefusesFleetOnlyStepsBeforeDispatchingAnything() {
        var dispatched = new ArrayList<String>();
        var executor = new WorkflowExecutor((tool, args) -> {
            dispatched.add(tool);
            return "ok";
        });
        for (Workflow plan : List.of(
                Workflow.of("g").call(PlanFixtures.FETCH, Map.of(), "e")
                        .delegate("a", "x", Map.of(), "d").build(),
                Workflow.of("g").call(PlanFixtures.FETCH, Map.of(), "e")
                        .fanOut("f", FanOutNode.Rule.all(), branch("a", "x", Map.of(), "k")).build(),
                Workflow.of("g").call(PlanFixtures.FETCH, Map.of(), "e")
                        .when("e == ok", then -> then.approve("go?", null)).build())) {
            var ex = assertThrows(WorkflowExecutionException.class, () -> executor.run(plan, Map.of()));
            assertTrue(ex.getMessage().contains("AgentFleet.execute"), ex::getMessage);
        }
        assertEquals(List.of(), dispatched);
    }
}
