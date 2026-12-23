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

import org.atmosphere.ai.approval.PendingApproval;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link WorkflowRunnerTest} fixtures the plan IR can express, run on both
 * engines with the same assertions over one real fleet; the fixtures it cannot
 * express are refused by the plan engine, naming the node and the reason, and
 * still run on the graph engine.
 */
class WorkflowEngineParityTest {

    private static WorkflowManifest.Node node(String id, String type, Map<String, Object> config) {
        return new WorkflowManifest.Node(id, type, id, config);
    }

    private static WorkflowManifest.Edge edge(String from, String to) {
        return new WorkflowManifest.Edge(from, to, null);
    }

    private static WorkflowManifest manifest(List<WorkflowManifest.Node> nodes, List<WorkflowManifest.Edge> edges) {
        return WorkflowManifest.create("wf-test", "test workflow", "", nodes, edges, "alice");
    }

    private static WorkflowRun.NodeResult resultOf(WorkflowRun run, String nodeId) {
        return run.nodeResults().stream().filter(r -> r.nodeId().equals(nodeId)).findFirst().orElseThrow();
    }

    private static WorkflowEngine engine(String name, AgentFleet fleet) {
        return WorkflowEngines.create(name, () -> Map.of("ops", fleet));
    }

    /** Waits for the first approval gate the engine lists, or fails. */
    private static PendingApproval awaitPending(WorkflowEngine engine) throws InterruptedException {
        for (int i = 0; i < 400; i++) {
            var pending = engine.pendingApprovals();
            if (!pending.isEmpty()) {
                return pending.get(0);
            }
            TimeUnit.MILLISECONDS.sleep(25);
        }
        throw new AssertionError("no approval gate was listed");
    }

    @ParameterizedTest
    @ValueSource(strings = {WorkflowEngine.GRAPH, WorkflowEngine.PLAN})
    void linearAgentChainThreadsTextThroughTheFleet(String engineName) {
        var agents = new RecordingAgents()
                .respond("summarize", input -> "summary(" + input + ")")
                .respond("translate", input -> "fr(" + input + ")");
        try (var engine = engine(engineName, agents.fleet("summarize", "translate"))) {
            var run = engine.run(manifest(
                    List.of(node("summarize", WorkflowManifest.NodeType.AGENT, Map.of()),
                            node("translate", WorkflowManifest.NodeType.AGENT, Map.of()),
                            node("done", WorkflowManifest.NodeType.OUTPUT, Map.of())),
                    List.of(edge("summarize", "translate"), edge("translate", "done"))),
                    "ops", Map.of("input", "raw-text"));

            assertEquals(WorkflowRun.Status.SUCCEEDED, run.status());
            assertEquals("fr(summary(raw-text))", run.output());
            assertEquals(List.of("summarize", "translate"), agents.dispatchedAgents());
            assertEquals("raw-text", agents.dispatched.get(0).args().get("input"));
            assertEquals(3, run.nodeResults().size(), "every manifest node appears in the run record");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {WorkflowEngine.GRAPH, WorkflowEngine.PLAN})
    void agentNodeConfigSelectsAgentSkillAndArgs(String engineName) {
        var agents = new RecordingAgents().respond("researcher", input -> "ok");
        try (var engine = engine(engineName, agents.fleet("researcher"))) {
            var run = engine.run(manifest(
                    List.of(node("step1", WorkflowManifest.NodeType.AGENT,
                            Map.of("agent", "researcher", "skill", "deep-dive", "args", Map.of("depth", 3)))),
                    List.of()), "ops", Map.of("input", "topic"));

            assertEquals(WorkflowRun.Status.SUCCEEDED, run.status());
            assertEquals("ok", run.output());
            var call = agents.dispatched.get(0);
            assertEquals("researcher", call.agentName());
            assertEquals("deep-dive", call.skill());
            assertEquals(3, call.args().get("depth"));
            assertEquals("topic", call.args().get("input"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {WorkflowEngine.GRAPH, WorkflowEngine.PLAN})
    void cyclicManifestIsRejectedBeforeAnyDispatch(String engineName) {
        var agents = new RecordingAgents().respond("a", input -> "A").respond("b", input -> "B");
        try (var engine = engine(engineName, agents.fleet("a", "b"))) {
            var cyclic = manifest(
                    List.of(node("a", WorkflowManifest.NodeType.AGENT, Map.of()),
                            node("b", WorkflowManifest.NodeType.AGENT, Map.of())),
                    List.of(edge("a", "b"), edge("b", "a")));

            var refused = assertThrows(IllegalArgumentException.class, () -> engine.run(cyclic, "ops", Map.of()));
            assertTrue(refused.getMessage().contains("cycle"), refused.getMessage());
            assertTrue(agents.dispatched.isEmpty(), "a cycle must be rejected before dispatch");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {WorkflowEngine.GRAPH, WorkflowEngine.PLAN})
    void unknownCoordinatorIsRejected(String engineName) {
        var agents = new RecordingAgents();
        try (var engine = engine(engineName, agents.fleet("a"))) {
            var wf = manifest(List.of(node("a", WorkflowManifest.NodeType.AGENT, Map.of())), List.of());

            var refused = assertThrows(IllegalArgumentException.class, () -> engine.run(wf, "nope", Map.of()));
            assertTrue(refused.getMessage().contains("unknown coordinator: nope"), refused.getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {WorkflowEngine.GRAPH, WorkflowEngine.PLAN})
    void fanOutDispatchesEveryBranchAndJoinConcatenatesInEdgeOrder(String engineName) {
        var agents = new RecordingAgents()
                .respond("east", input -> "E:" + input)
                .respond("west", input -> "W:" + input);
        try (var engine = engine(engineName, agents.fleet("east", "west"))) {
            var run = engine.run(manifest(
                    List.of(node("split", WorkflowManifest.NodeType.FAN_OUT, Map.of()),
                            node("east", WorkflowManifest.NodeType.AGENT, Map.of()),
                            node("west", WorkflowManifest.NodeType.AGENT, Map.of()),
                            node("merge", WorkflowManifest.NodeType.JOIN, Map.of("separator", "|"))),
                    List.of(edge("split", "east"), edge("split", "west"),
                            edge("east", "merge"), edge("west", "merge"))),
                    "ops", Map.of("input", "q"));

            assertEquals(WorkflowRun.Status.SUCCEEDED, run.status());
            assertEquals(2, agents.dispatched.size());
            assertTrue(agents.dispatchedAgents().containsAll(List.of("east", "west")));
            assertEquals("E:q", resultOf(run, "east").output());
            assertEquals("W:q", resultOf(run, "west").output());
            assertEquals("E:q|W:q", resultOf(run, "merge").output());
            assertEquals("E:q|W:q", run.output());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {WorkflowEngine.GRAPH, WorkflowEngine.PLAN})
    void approvedGatePassesInputThrough(String engineName) throws Exception {
        var agents = new RecordingAgents().respond("deploy", input -> "deployed:" + input);
        try (var engine = engine(engineName, agents.fleet("deploy"))) {
            var listed = new AtomicReference<PendingApproval>();
            var approver = Thread.ofVirtual().start(() -> {
                try {
                    var pending = awaitPending(engine);
                    listed.set(pending);
                    assertTrue(engine.resolveApproval(pending.approvalId(), true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            var run = engine.run(manifest(
                    List.of(node("gate", WorkflowManifest.NodeType.APPROVAL,
                                    Map.of("message", "ship it?", "timeoutSeconds", 30)),
                            node("deploy", WorkflowManifest.NodeType.AGENT, Map.of())),
                    List.of(edge("gate", "deploy"))),
                    "ops", Map.of("input", "v2"));
            approver.join();

            assertNotNull(listed.get(), "the gate must be listed while it waits");
            assertEquals("ship it?", listed.get().message());
            assertEquals("workflow:wf-test:gate", listed.get().toolName());
            assertEquals(WorkflowRun.Status.SUCCEEDED, run.status());
            assertEquals("deployed:v2", run.output());
            assertTrue(engine.pendingApprovals().isEmpty(), "resolved approvals must not linger");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {WorkflowEngine.GRAPH, WorkflowEngine.PLAN})
    void deniedGatePrunesEverythingBehindIt(String engineName) throws Exception {
        var agents = new RecordingAgents().respond("deploy", input -> "deployed");
        try (var engine = engine(engineName, agents.fleet("deploy"))) {
            var denier = Thread.ofVirtual().start(() -> {
                try {
                    var pending = awaitPending(engine);
                    assertTrue(engine.resolveApproval(pending.approvalId(), false));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            var run = engine.run(manifest(
                    List.of(node("gate", WorkflowManifest.NodeType.APPROVAL, Map.of("timeoutSeconds", 30)),
                            node("deploy", WorkflowManifest.NodeType.AGENT, Map.of())),
                    List.of(edge("gate", "deploy"))),
                    "ops", Map.of());
            denier.join();

            assertEquals(WorkflowRun.Status.FAILED, run.status());
            assertEquals(WorkflowRun.NodeStatus.FAILED, resultOf(run, "gate").status());
            assertEquals(WorkflowRun.NodeStatus.SKIPPED, resultOf(run, "deploy").status(),
                    "a denied gate must fail closed: nothing behind it may run");
            assertTrue(agents.dispatched.isEmpty());
            assertTrue(engine.pendingApprovals().isEmpty(), "a denied approval must not linger");
        }
    }

    @Test
    void planEngineFailsAGateClosedWhenItIsClosed() throws Exception {
        var agents = new RecordingAgents().respond("deploy", input -> "deployed");
        var engine = engine(WorkflowEngine.PLAN, agents.fleet("deploy"));
        var result = new AtomicReference<WorkflowRun>();
        var runner = Thread.ofVirtual().start(() -> result.set(engine.run(manifest(
                List.of(node("gate", WorkflowManifest.NodeType.APPROVAL, Map.of("timeoutSeconds", 60)),
                        node("deploy", WorkflowManifest.NodeType.AGENT, Map.of())),
                List.of(edge("gate", "deploy"))),
                "ops", Map.of())));

        awaitPending(engine);
        engine.close();
        runner.join(TimeUnit.SECONDS.toMillis(10));

        assertFalse(runner.isAlive(), "closing the engine must end the waiting gate");
        assertEquals(WorkflowRun.Status.FAILED, result.get().status());
        assertEquals(WorkflowRun.NodeStatus.FAILED, resultOf(result.get(), "gate").status());
        assertEquals(WorkflowRun.NodeStatus.SKIPPED, resultOf(result.get(), "deploy").status());
        assertTrue(agents.dispatched.isEmpty());
        assertTrue(engine.pendingApprovals().isEmpty());
    }

    @Test
    void planEngineStopsAtTheFirstFailedStepWhereTheGraphEngineGoesOn() {
        var manifest = manifest(
                List.of(node("flaky", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("next", WorkflowManifest.NodeType.AGENT, Map.of())),
                List.of(edge("flaky", "next")));

        var planAgents = new RecordingAgents().failWith("flaky", "boom").respond("next", input -> "after");
        try (var plan = engine(WorkflowEngine.PLAN, planAgents.fleet("flaky", "next"))) {
            var run = plan.run(manifest, "ops", Map.of());
            assertEquals(WorkflowRun.Status.FAILED, run.status());
            assertEquals(WorkflowRun.NodeStatus.FAILED, resultOf(run, "flaky").status());
            assertTrue(resultOf(run, "flaky").error().contains("boom"), resultOf(run, "flaky").error());
            assertEquals(WorkflowRun.NodeStatus.SKIPPED, resultOf(run, "next").status());
            assertEquals(List.of("flaky"), planAgents.dispatchedAgents());
        }

        var graphAgents = new RecordingAgents().failWith("flaky", "boom").respond("next", input -> "after");
        try (var graph = engine(WorkflowEngine.GRAPH, graphAgents.fleet("flaky", "next"))) {
            var run = graph.run(manifest, "ops", Map.of());
            assertEquals(WorkflowRun.Status.FAILED, run.status());
            assertEquals(WorkflowRun.NodeStatus.SUCCEEDED, resultOf(run, "next").status());
            assertEquals(List.of("flaky", "next"), graphAgents.dispatchedAgents());
        }
    }

    @Test
    void planEngineReportsAVerifierRefusalWithoutDispatching() {
        var agents = new RecordingAgents().respond("a", input -> "A");
        try (var engine = engine(WorkflowEngine.PLAN, agents.fleet("a"))) {
            var run = engine.run(manifest(
                    List.of(node("ghost", WorkflowManifest.NodeType.AGENT, Map.of())), List.of()),
                    "ops", Map.of("input", "x"));

            assertEquals(WorkflowRun.Status.FAILED, run.status());
            var ghost = resultOf(run, "ghost");
            assertEquals(WorkflowRun.NodeStatus.SKIPPED, ghost.status());
            assertTrue(ghost.error().startsWith("plan refused"), ghost.error());
            assertTrue(ghost.error().contains("ghost"), ghost.error());
            assertTrue(agents.dispatched.isEmpty(), "a refused plan dispatches nothing");
        }
    }

    // ── Fixtures the plan IR cannot express ──

    private static WorkflowManifest diamond() {
        return manifest(
                List.of(node("a", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("b", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("c", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("d", WorkflowManifest.NodeType.AGENT, Map.of())),
                List.of(edge("a", "b"), edge("a", "c"), edge("b", "d"), edge("c", "d")));
    }

    private static WorkflowManifest multiNodeBranch() {
        return manifest(
                List.of(node("split", WorkflowManifest.NodeType.FAN_OUT, Map.of()),
                        node("b1", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("b2", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("c", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("merge", WorkflowManifest.NodeType.JOIN, Map.of())),
                List.of(edge("split", "b1"), edge("b1", "b2"), edge("b2", "merge"),
                        edge("split", "c"), edge("c", "merge")));
    }

    private static WorkflowManifest containsRouting() {
        return manifest(
                List.of(node("a", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("gate", WorkflowManifest.NodeType.CONDITION, Map.of()),
                        node("b", WorkflowManifest.NodeType.AGENT, Map.of()),
                        node("c", WorkflowManifest.NodeType.AGENT, Map.of())),
                List.of(edge("a", "gate"),
                        new WorkflowManifest.Edge("gate", "b", "contains:spam"),
                        new WorkflowManifest.Edge("gate", "c", "default")));
    }

    private static WorkflowManifest unknownType() {
        return manifest(
                List.of(node("mystery", "hologram", Map.of()),
                        node("done", WorkflowManifest.NodeType.OUTPUT, Map.of())),
                List.of(edge("mystery", "done")));
    }

    private static void assertRefused(WorkflowManifest unfit, String nodeId, String reasonFragment) {
        var agents = new RecordingAgents()
                .respond("a", i -> "A").respond("b", i -> "B").respond("c", i -> "C")
                .respond("d", i -> "D").respond("b1", i -> "B1").respond("b2", i -> "B2");
        try (var plan = engine(WorkflowEngine.PLAN, agents.fleet("a", "b", "c", "d", "b1", "b2"))) {
            var onSave = assertThrows(ManifestCodecException.class, () -> plan.check(unfit));
            var onRun = assertThrows(ManifestCodecException.class, () -> plan.run(unfit, "ops", Map.of()));
            for (var refused : List.of(onSave, onRun)) {
                assertEquals(nodeId, refused.nodeId());
                assertTrue(refused.reason().contains(reasonFragment), refused.reason());
                assertTrue(refused.getMessage().contains("node '" + nodeId + "'"), refused.getMessage());
                assertTrue(refused.getMessage().contains("atmosphere.admin.workflow.engine=graph"),
                        refused.getMessage());
            }
            assertTrue(agents.dispatched.isEmpty(), "a refused manifest dispatches nothing");
        }
        try (var graph = engine(WorkflowEngine.GRAPH, agents.fleet("a", "b", "c", "d", "b1", "b2"))) {
            graph.check(unfit);
            assertNotNull(graph.run(unfit, "ops", Map.of()), "the graph engine still runs it");
        }
    }

    @Test
    void planEngineRefusesADiamond() {
        assertRefused(diamond(), "a", "only a fan-out node branches");
    }

    @Test
    void planEngineRefusesAFanOutBranchOfMoreThanOneNode() {
        assertRefused(multiNodeBranch(), "b1", "a plan fan-out branch is a single agent call");
    }

    @Test
    void planEngineRefusesContainsRouting() {
        assertRefused(containsRouting(), "gate", "contains:spam");
    }

    @Test
    void planEngineRefusesAnUnknownNodeType() {
        assertRefused(unknownType(), "mystery", "unknown node type 'hologram'");
    }
}
