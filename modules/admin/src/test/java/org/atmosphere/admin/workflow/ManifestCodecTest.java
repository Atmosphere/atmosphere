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
package org.atmosphere.admin.workflow;

import org.atmosphere.coordinator.plan.PlanSupport;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.SymRef;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManifestCodecTest {

    private static WorkflowManifest.Node node(String id, String type, Map<String, Object> config) {
        return new WorkflowManifest.Node(id, type, id, config);
    }

    private static WorkflowManifest.Edge edge(String from, String to) {
        return new WorkflowManifest.Edge(from, to, null);
    }

    private static WorkflowManifest manifest(List<WorkflowManifest.Node> nodes, List<WorkflowManifest.Edge> edges) {
        return WorkflowManifest.create("wf", "release", "ship a release", nodes, edges, "alice");
    }

    /** Agent, gate, fan-out of two into a join: every shape the codec maps, normalized. */
    private static WorkflowManifest everyShape() {
        return manifest(
                List.of(node("draft", WorkflowManifest.NodeType.AGENT,
                                Map.of("agent", "writer", "skill", "draft", "args", Map.of("tone", "dry"))),
                        node("review", WorkflowManifest.NodeType.APPROVAL,
                                Map.of("message", "Publish the draft?", "timeoutSeconds", 120)),
                        node("split", WorkflowManifest.NodeType.FAN_OUT, Map.of()),
                        node("en", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("fr", WorkflowManifest.NodeType.AGENT, Map.of("skill", "translate")),
                        node("merged", WorkflowManifest.NodeType.JOIN, Map.of())),
                List.of(edge("draft", "review"), edge("review", "split"),
                        edge("split", "en"), edge("split", "fr"),
                        edge("en", "merged"), edge("fr", "merged")));
    }

    @Test
    void manifestTranslatesToTheExpectedPlan() {
        var plan = ManifestCodec.toPlan(everyShape());

        assertEquals("ship a release", plan.goal());
        assertEquals(3, plan.steps().size());

        var draft = assertInstanceOf(DelegateNode.class, plan.steps().get(0).node());
        assertEquals("draft", plan.steps().get(0).label());
        assertEquals(new DelegateNode("writer", "draft",
                Map.of("tone", "dry", "input", new SymRef("input.input")), "draft"), draft);

        var gate = assertInstanceOf(HumanGateNode.class, plan.steps().get(1).node());
        assertEquals("review", plan.steps().get(1).label());
        assertEquals(new HumanGateNode("Publish the draft?", Duration.ofSeconds(120), List.of()), gate);

        var fanOut = assertInstanceOf(FanOutNode.class, plan.steps().get(2).node());
        assertEquals("split", plan.steps().get(2).label());
        assertEquals("merged", fanOut.resultBinding());
        assertEquals(FanOutNode.Rule.all(), fanOut.rule());
        assertEquals(List.of(
                new DelegateNode("en", "run", Map.of("input", new SymRef("draft")), "en"),
                new DelegateNode("fr", "translate", Map.of("input", new SymRef("draft")), "fr")),
                fanOut.branches(), "a gate passes the upstream text through; branches read the draft");
    }

    @Test
    void manifestRoundTripsThroughThePlan() {
        var original = everyShape();

        var back = ManifestCodec.toManifest("wf", "release", ManifestCodec.toPlan(original), "alice");

        assertEquals(original.nodes(), back.nodes());
        assertEquals(original.edges(), back.edges());
        assertEquals(original.description(), back.description());
    }

    @Test
    void planRoundTripsThroughTheManifest() {
        var plan = Workflow.of("triage a ticket")
                .delegate("classify", "classify", Map.of("input", Workflow.ref("input.input"), "lang", "en"),
                        "classify")
                .approve("Escalate?", Duration.ofMinutes(5))
                .step("split", new FanOutNode(List.of(
                        Workflow.branch("support", "answer", Map.of("input", Workflow.ref("classify")), "support"),
                        Workflow.branch("billing", "answer", Map.of("input", Workflow.ref("classify")), "billing")),
                        FanOutNode.Rule.all(), "answers"))
                .build();

        var manifest = ManifestCodec.toManifest("triage", "Triage", plan, "bob");

        assertEquals(plan, ManifestCodec.toPlan(manifest));
        assertEquals("triage a ticket", manifest.description());
    }

    @Test
    void aBuilderFanOutNamesItsFanOutNodeAfterTheLabel() {
        var plan = Workflow.of("ask both")
                .fanOut("answers", FanOutNode.Rule.all(),
                        Workflow.branch("support", "answer", Map.of("input", Workflow.ref("input.input")), "support"),
                        Workflow.branch("billing", "answer", Map.of("input", Workflow.ref("input.input")), "billing"))
                .build();

        var manifest = ManifestCodec.toManifest("ask", "ask both", plan, null);

        assertEquals(List.of("answers-fan-out", "support", "billing", "answers"),
                manifest.nodes().stream().map(WorkflowManifest.Node::id).toList());
        var back = ManifestCodec.toPlan(manifest);
        assertEquals("answers-fan-out", back.steps().get(0).label());
        assertEquals(plan.steps().get(0).node(), back.steps().get(0).node());
    }

    @Test
    void anEmptyManifestIsAnEmptyPlan() {
        var plan = ManifestCodec.toPlan(manifest(List.of(), List.of()));

        assertTrue(plan.steps().isEmpty());
    }

    @Test
    void anOutputNodeIsNoStep() {
        var plan = ManifestCodec.toPlan(manifest(
                List.of(node("a", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("done", WorkflowManifest.NodeType.OUTPUT, Map.of())),
                List.of(edge("a", "done"))));

        assertEquals(1, plan.steps().size());
        assertEquals("a", plan.steps().get(0).label());
    }

    private static ManifestCodecException refused(WorkflowManifest manifest) {
        return assertThrows(ManifestCodecException.class, () -> ManifestCodec.toPlan(manifest));
    }

    @Test
    void aConditionNodeIsRefusedNamingItsConditions() {
        var refusal = refused(manifest(
                List.of(node("a", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("route", WorkflowManifest.NodeType.CONDITION, Map.of()),
                        node("ok", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("ko", WorkflowManifest.NodeType.AGENT, Map.of())),
                List.of(edge("a", "route"),
                        new WorkflowManifest.Edge("route", "ok", "success"),
                        new WorkflowManifest.Edge("route", "ko", "failure"))));

        assertEquals("route", refusal.nodeId());
        assertTrue(refusal.reason().contains("[success, failure]"), refusal.reason());
        assertTrue(refusal.getMessage().startsWith("node 'route': "), refusal.getMessage());
    }

    @Test
    void anEdgeConditionIsRefused() {
        var refusal = refused(manifest(
                List.of(node("a", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("b", WorkflowManifest.NodeType.AGENT, Map.of())),
                List.of(new WorkflowManifest.Edge("a", "b", "contains:x"))));

        assertEquals("a", refusal.nodeId());
        assertTrue(refusal.reason().contains("'contains:x'"), refusal.reason());
    }

    @Test
    void aSecondEntryNodeIsRefused() {
        var refusal = refused(manifest(
                List.of(node("a", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("b", WorkflowManifest.NodeType.AGENT, Map.of())),
                List.of()));

        assertEquals("b", refusal.nodeId());
        assertTrue(refusal.reason().contains("a second entry node"), refusal.reason());
    }

    @Test
    void aNodeFeedingAFanOutsJoinIsRefused() {
        var refusal = refused(manifest(
                List.of(node("pre", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("split", WorkflowManifest.NodeType.FAN_OUT, Map.of()),
                        node("x", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("y", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("merge", WorkflowManifest.NodeType.JOIN, Map.of())),
                List.of(edge("pre", "split"), edge("pre", "merge"),
                        edge("split", "x"), edge("split", "y"),
                        edge("x", "merge"), edge("y", "merge"))));

        // pre branches (to split and to merge) before the join is reached.
        assertEquals("pre", refusal.nodeId());
        assertTrue(refusal.reason().contains("only a fan-out node branches"), refusal.reason());
    }

    @Test
    void anAgentReadingAJoinIsRefused() {
        var refusal = refused(manifest(
                List.of(node("split", WorkflowManifest.NodeType.FAN_OUT, Map.of()),
                        node("x", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("y", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("merge", WorkflowManifest.NodeType.JOIN, Map.of()),
                        node("summarize", WorkflowManifest.NodeType.AGENT, Map.of())),
                List.of(edge("split", "x"), edge("split", "y"),
                        edge("x", "merge"), edge("y", "merge"), edge("merge", "summarize"))));

        assertEquals("summarize", refusal.nodeId());
        assertTrue(refusal.reason().contains("as a map, not as the joined text"), refusal.reason());
    }

    @Test
    void aJoinOutsideAFanOutIsRefused() {
        var refusal = refused(manifest(
                List.of(node("a", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("merge", WorkflowManifest.NodeType.JOIN, Map.of())),
                List.of(edge("a", "merge"))));

        assertEquals("merge", refusal.nodeId());
        assertTrue(refusal.reason().contains("does not gather the branches of a fan-out"), refusal.reason());
    }

    @Test
    void anAgentIdThePlanCannotBindIsRefused() {
        var reserved = refused(manifest(List.of(node("input", WorkflowManifest.NodeType.AGENT, Map.of())), List.of()));
        assertEquals("input", reserved.nodeId());
        assertTrue(reserved.reason().contains("binding for the run's input"), reserved.reason());

        var digit = refused(manifest(List.of(node("1st", WorkflowManifest.NodeType.AGENT, Map.of())), List.of()));
        assertEquals("1st", digit.nodeId());
        assertTrue(digit.reason().contains("must start with a letter or '_'"), digit.reason());
    }

    @Test
    void aDottedAgentNameIsRefused() {
        var refusal = refused(manifest(
                List.of(node("a", WorkflowManifest.NodeType.AGENT, Map.of("agent", "team.lead"))), List.of()));

        assertEquals("a", refusal.nodeId());
        assertTrue(refusal.reason().contains("'team.lead' holds a '.'"), refusal.reason());
    }

    @Test
    void aGateTimeoutOverThirtyDaysIsRefused() {
        var refusal = refused(manifest(
                List.of(node("gate", WorkflowManifest.NodeType.APPROVAL,
                        Map.of("timeoutSeconds", 31 * 24 * 3600))), List.of()));

        assertEquals("gate", refusal.nodeId());
        assertTrue(refusal.reason().contains("over the plan gate's limit of 30 days"), refusal.reason());
    }

    @Test
    void aConditionalPlanHasNoManifest() {
        var plan = Workflow.of("route")
                .delegate("score", "rate", Map.of("input", Workflow.ref("input.input")), "score")
                .when("score >= 5", then -> then.delegate("high", "run",
                        Map.of("input", Workflow.ref("score")), "high"))
                .build();

        var refusal = assertThrows(ManifestCodecException.class,
                () -> ManifestCodec.toManifest("r", "route", plan, null));

        assertEquals("step-2", refusal.nodeId());
        assertTrue(refusal.reason().contains("the conditional 'score >= 5' has no manifest form"), refusal.reason());
    }

    @Test
    void aToolCallPlanHasNoManifest() {
        var plan = Workflow.of("fetch").call("fetch", "http_get", Map.of("url", "https://example.org"), "page")
                .build();

        var refusal = assertThrows(ManifestCodecException.class,
                () -> ManifestCodec.toManifest("f", "fetch", plan, null));

        assertEquals("fetch", refusal.nodeId());
        assertTrue(refusal.reason().contains("calls the tool 'http_get'"), refusal.reason());
    }

    @Test
    void aGateWithReviewersHasNoManifest() {
        var plan = Workflow.of("ship").approve("Ship?", Duration.ofMinutes(1), "release-managers").build();

        var refusal = assertThrows(ManifestCodecException.class,
                () -> ManifestCodec.toManifest("s", "ship", plan, null));

        assertTrue(refusal.reason().contains("reviewers [release-managers]"), refusal.reason());
    }

    @Test
    void aDelegateReadingAnotherBindingThanItsUpstreamHasNoManifest() {
        var plan = Workflow.of("two")
                .delegate("a", "run", Map.of("input", Workflow.ref("input.input")), "a")
                .delegate("b", "run", Map.of("input", Workflow.ref("input.input")), "b")
                .build();

        var refusal = assertThrows(ManifestCodecException.class,
                () -> ManifestCodec.toManifest("t", "two", plan, null));

        assertEquals("b", refusal.nodeId());
        assertTrue(refusal.reason().contains("is not @a"), refusal.reason());
    }

    /** A chain of {@code count} agent nodes {@code a1 .. a<count>}, appended to {@code nodes} and {@code edges}. */
    private static void agentChain(int count, List<WorkflowManifest.Node> nodes, List<WorkflowManifest.Edge> edges) {
        for (int i = 1; i <= count; i++) {
            nodes.add(node("a" + i, WorkflowManifest.NodeType.AGENT, Map.of()));
            if (i > 1) {
                edges.add(edge("a" + (i - 1), "a" + i));
            }
        }
    }

    @Test
    void aChainOfAsManyAgentsAsAPlanRunDispatchesTranslates() {
        var nodes = new ArrayList<WorkflowManifest.Node>();
        var edges = new ArrayList<WorkflowManifest.Edge>();
        agentChain(PlanSupport.MAX_DISPATCHES, nodes, edges);

        assertEquals(PlanSupport.MAX_DISPATCHES, ManifestCodec.toPlan(manifest(nodes, edges)).steps().size());
    }

    @Test
    void aChainOfMoreAgentsThanAPlanRunDispatchesIsRefusedAtTheAgentOverTheBound() {
        var nodes = new ArrayList<WorkflowManifest.Node>();
        var edges = new ArrayList<WorkflowManifest.Edge>();
        agentChain(PlanSupport.MAX_DISPATCHES + 1, nodes, edges);

        var refusal = refused(manifest(nodes, edges));

        assertEquals("a" + (PlanSupport.MAX_DISPATCHES + 1), refusal.nodeId());
        assertTrue(refusal.reason().contains("over the " + PlanSupport.MAX_DISPATCHES), refusal.reason());
    }

    @Test
    void fanOutBranchesCountTowardsTheDispatchBound() {
        var nodes = new ArrayList<WorkflowManifest.Node>();
        var edges = new ArrayList<WorkflowManifest.Edge>();
        // One agent short of the bound, then a fan-out of two branches: one call over it.
        var chain = PlanSupport.MAX_DISPATCHES - 1;
        agentChain(chain, nodes, edges);
        nodes.add(node("split", WorkflowManifest.NodeType.FAN_OUT, Map.of()));
        nodes.add(node("en", WorkflowManifest.NodeType.AGENT, Map.of()));
        nodes.add(node("fr", WorkflowManifest.NodeType.AGENT, Map.of()));
        nodes.add(node("merged", WorkflowManifest.NodeType.JOIN, Map.of()));
        edges.add(edge("a" + chain, "split"));
        edges.add(edge("split", "en"));
        edges.add(edge("split", "fr"));
        edges.add(edge("en", "merged"));
        edges.add(edge("fr", "merged"));

        var refusal = refused(manifest(nodes, edges));

        assertEquals("split", refusal.nodeId());
        assertTrue(refusal.reason().contains("dispatches " + (PlanSupport.MAX_DISPATCHES + 1) + " calls"),
                refusal.reason());
    }

    @Test
    void aPlanOverTheDispatchBoundHasNoManifest() {
        var steps = new ArrayList<WorkflowStep>();
        var source = ManifestCodec.RUN_INPUT_REF;
        for (int i = 1; i <= PlanSupport.MAX_DISPATCHES + 1; i++) {
            var label = "s" + i;
            steps.add(new WorkflowStep(label, new DelegateNode(label, "run",
                    Map.<String, Object>of("input", Workflow.ref(source)), label)));
            source = label;
        }
        var plan = new Workflow("a long chain", steps);

        var refusal = assertThrows(ManifestCodecException.class,
                () -> ManifestCodec.toManifest("long", "long", plan, null));

        assertEquals("s" + (PlanSupport.MAX_DISPATCHES + 1), refusal.nodeId());
    }

    @Test
    void aPlanBindingTheManifestCannotRunHasNoManifest() {
        for (var binding : List.of("input", "1st")) {
            var plan = new Workflow("bind", List.of(new WorkflowStep(binding,
                    new DelegateNode("writer", "run",
                            Map.<String, Object>of("input", Workflow.ref(ManifestCodec.RUN_INPUT_REF)),
                            binding))));

            var refusal = assertThrows(ManifestCodecException.class,
                    () -> ManifestCodec.toManifest("b", "bind", plan, null), binding);

            assertEquals(binding, refusal.nodeId());
        }
    }

    @Test
    void aFanOutGatheredUnderABindingTheManifestCannotRunHasNoManifest() {
        var input = Map.<String, Object>of("input", Workflow.ref(ManifestCodec.RUN_INPUT_REF));
        var plan = new Workflow("split", List.of(new WorkflowStep("split", new FanOutNode(List.of(
                new DelegateNode("en", "run", input, "en"),
                new DelegateNode("fr", "run", input, "fr")),
                FanOutNode.Rule.all(), "1merged"))));

        var refusal = assertThrows(ManifestCodecException.class,
                () -> ManifestCodec.toManifest("s", "split", plan, null));

        assertEquals("1merged", refusal.nodeId());
        assertTrue(refusal.reason().contains("must start with a letter or '_'"), refusal.reason());
    }
}
