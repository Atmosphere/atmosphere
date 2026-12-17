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

import org.atmosphere.admin.ControlAuditLog;
import org.atmosphere.admin.ControlAuthorizer;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.coordinator.plan.NamedPlan;
import org.atmosphere.coordinator.plan.PlanSupport;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.policy.ControlFlowMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class WorkflowControllerTest {

    private InMemoryWorkflowStore store;
    private ControlAuditLog auditLog;

    @BeforeEach
    void setUp() {
        store = new InMemoryWorkflowStore();
        auditLog = new ControlAuditLog(50);
    }

    @Test
    void runRequiresAuthorization() {
        var runner = new WorkflowRunner(Map::of);
        var controller = new WorkflowController(store, ControlAuthorizer.DENY_ALL, auditLog, runner);

        assertThrows(SecurityException.class,
                () -> controller.run("wf1", "ops", Map.of(), "alice"),
                "default-deny authorizer must reject runs");
    }

    @Test
    void runWithoutRunnerFailsLoudly() {
        var controller = new WorkflowController(store, ControlAuthorizer.ALLOW_ALL, auditLog);
        store.save(WorkflowManifest.create(
                "wf1", "Workflow 1", null,
                List.of(new WorkflowManifest.Node("a", "agent", "A", Map.of())),
                List.of(), "alice"));

        assertThrows(IllegalStateException.class,
                () -> controller.run("wf1", "ops", Map.of(), "alice"),
                "a deployment without a runner must not silently pretend to execute");
    }

    @Test
    void runUnknownWorkflowThrowsNoSuchElement() {
        var runner = new WorkflowRunner(Map::of);
        var controller = new WorkflowController(store, ControlAuthorizer.ALLOW_ALL, auditLog, runner);

        assertThrows(java.util.NoSuchElementException.class,
                () -> controller.run("ghost", "ops", Map.of(), "alice"));
    }

    @Test
    void approvalResolutionRequiresAuthorization() {
        var runner = new WorkflowRunner(Map::of);
        var controller = new WorkflowController(store, ControlAuthorizer.DENY_ALL, auditLog, runner);

        assertThrows(SecurityException.class,
                () -> controller.resolveApproval("appr-1", true, "alice"));
    }

    @Test
    void saveRequiresAuthorization() {
        var controller = new WorkflowController(store, ControlAuthorizer.DENY_ALL, auditLog);

        var manifest = WorkflowManifest.create(
                "wf1", "Workflow 1", null,
                List.of(new WorkflowManifest.Node("a", "agent", "A", Map.of())),
                List.of(), "alice");

        assertThrows(SecurityException.class,
                () -> controller.save(manifest, "alice"),
                "default-deny authorizer must reject saves");
        assertTrue(store.list().isEmpty(), "no manifest should be stored on denial");
    }

    @Test
    void saveAuditsSuccessfulWrite() {
        var controller = new WorkflowController(store, ControlAuthorizer.ALLOW_ALL, auditLog);

        var manifest = WorkflowManifest.create(
                "wf1", "Workflow 1", null,
                List.of(new WorkflowManifest.Node("a", "agent", "A", Map.of())),
                List.of(), "alice");

        var saved = controller.save(manifest, "alice");
        assertEquals(1, saved.version());
        assertEquals(1, store.list().size());

        var entries = auditLog.entries();
        assertEquals(1, entries.size());
        assertEquals("workflow.write", entries.get(0).action());
        assertEquals("alice", entries.get(0).principal());
        assertEquals("wf1", entries.get(0).target());
    }

    @Test
    void deleteRequiresAuthorization() {
        var controller = new WorkflowController(store, ControlAuthorizer.DENY_ALL, auditLog);
        store.save(WorkflowManifest.create("wf1", "Workflow 1", null,
                List.of(new WorkflowManifest.Node("a", "agent", "A", Map.of())),
                List.of(), "alice"));

        assertThrows(SecurityException.class,
                () -> controller.delete("wf1", "alice"));
        assertFalse(store.findById("wf1").isEmpty(),
                "denied delete must leave the manifest in place");
    }

    @Test
    void deleteIsIdempotent() {
        var controller = new WorkflowController(store, ControlAuthorizer.ALLOW_ALL, auditLog);
        controller.delete("does-not-exist", "alice");
        controller.delete("does-not-exist", "alice");
        // Audit log still recorded both attempts for accountability
        assertEquals(2, auditLog.entries().size());
    }

    @Test
    void requirePrincipalAuthorizerRejectsAnonymous() {
        var controller = new WorkflowController(
                store, ControlAuthorizer.REQUIRE_PRINCIPAL, auditLog);

        var manifest = WorkflowManifest.create(
                "wf1", "Workflow 1", null,
                List.of(new WorkflowManifest.Node("a", "agent", "A", Map.of())),
                List.of(), null);

        assertThrows(SecurityException.class,
                () -> controller.save(manifest, null),
                "anonymous principal must be rejected under REQUIRE_PRINCIPAL");
        assertThrows(SecurityException.class,
                () -> controller.save(manifest, "  "),
                "blank principal must be rejected under REQUIRE_PRINCIPAL");
    }

    @Test
    void listAndGetAreReadOnly() {
        var controller = new WorkflowController(store, ControlAuthorizer.DENY_ALL, auditLog);
        store.save(WorkflowManifest.create("wf1", "Workflow 1", null,
                List.of(new WorkflowManifest.Node("a", "agent", "A", Map.of())),
                List.of(), "alice"));

        assertEquals(1, controller.list().size(),
                "list() must not gate on the write-only authorizer");
        assertTrue(controller.get("wf1").isPresent(),
                "get() must not gate on the write-only authorizer");
        assertTrue(controller.get("nonexistent").isEmpty());
    }

    @Test
    void inMemoryStoreRejectsVersionConflict() {
        var first = WorkflowManifest.create("wf1", "Workflow 1", null,
                List.of(new WorkflowManifest.Node("a", "agent", "A", Map.of())),
                List.of(), "alice");
        store.save(first);

        // Caller skips a version — server should refuse
        var stale = first.withRevision(first.nodes(), first.edges())
                .withRevision(first.nodes(), first.edges());

        var ex = assertThrows(WorkflowStoreException.class, () -> store.save(stale));
        assertEquals(WorkflowStoreException.Kind.VERSION_CONFLICT, ex.kind());
    }

    // ── Engine selection, plan listing and verification ──

    private static WorkflowManifest conditionManifest() {
        return WorkflowManifest.create("routed", "Routed", null,
                List.of(new WorkflowManifest.Node("a", "agent", "A", Map.of()),
                        new WorkflowManifest.Node("gate", "condition", "Gate", Map.of()),
                        new WorkflowManifest.Node("b", "agent", "B", Map.of())),
                List.of(new WorkflowManifest.Edge("a", "gate", null),
                        new WorkflowManifest.Edge("gate", "b", "contains:spam")),
                "alice");
    }

    private static WorkflowManifest gatedManifest() {
        return WorkflowManifest.create("gated", "Gated", null,
                List.of(new WorkflowManifest.Node("approve", "approval", "Approve",
                                Map.of("message", "Deploy?", "timeoutSeconds", 30)),
                        new WorkflowManifest.Node("deploy", "agent", "Deploy", Map.of())),
                List.of(new WorkflowManifest.Edge("approve", "deploy", null)),
                "alice");
    }

    /** A fleet whose coordinator declared the plan {@code triage}. */
    private static AgentFleet fleetWithPlan(RecordingAgents agents) {
        var plan = Workflow.of("triage a ticket")
                .delegate("classifier", "classify", Map.of("input", Workflow.ref("input.input")), "label")
                .approve("Escalate?", java.time.Duration.ofMinutes(5))
                .build();
        return agents.fleet("classifier").withPlanSupport(PlanSupport.none()
                .withPlans(List.of(new NamedPlan("triage", plan, ControlFlowMode.LINEAR_ONLY))));
    }

    private static WorkflowEngine planEngine(AgentFleet fleet) {
        return WorkflowEngines.create(WorkflowEngine.PLAN, () -> Map.of("ops", fleet));
    }

    @Test
    void savingAnUnfitManifestUnderThePlanEngineIsRefusedNamingTheNode() {
        try (var engine = planEngine(new RecordingAgents().fleet("a", "b"))) {
            var controller = new WorkflowController(store, ControlAuthorizer.ALLOW_ALL, auditLog, engine);

            var refused = assertThrows(ManifestCodecException.class,
                    () -> controller.save(conditionManifest(), "alice"));

            assertEquals("gate", refused.nodeId());
            assertTrue(refused.getMessage().contains("node 'gate'"), refused.getMessage());
            assertTrue(refused.getMessage().contains("contains:spam"), refused.getMessage());
            assertTrue(refused.getMessage().contains("atmosphere.admin.workflow.engine=graph"), refused.getMessage());
            assertTrue(store.list().isEmpty(), "a refused manifest is not stored");
            assertTrue(auditLog.entries().isEmpty(), "a refused save is not audited as a write");
        }
    }

    @Test
    void savingTheSameManifestUnderTheGraphEngineSucceeds() {
        try (var engine = WorkflowEngines.create(WorkflowEngine.GRAPH, Map::of)) {
            var controller = new WorkflowController(store, ControlAuthorizer.ALLOW_ALL, auditLog, engine);

            assertEquals(1, controller.save(conditionManifest(), "alice").version());
            assertEquals(1, store.list().size());
        }
    }

    @Test
    void runningAnUnfitStoredManifestUnderThePlanEngineIsRefused() {
        var agents = new RecordingAgents().respond("a", input -> "A").respond("b", input -> "B");
        store.save(conditionManifest());
        try (var engine = planEngine(agents.fleet("a", "b"))) {
            var controller = new WorkflowController(store, ControlAuthorizer.ALLOW_ALL, auditLog, engine);

            var refused = assertThrows(IllegalArgumentException.class,
                    () -> controller.run("routed", "ops", Map.of(), "alice"));

            assertInstanceOf(ManifestCodecException.class, refused);
            assertTrue(refused.getMessage().contains("atmosphere.admin.workflow.engine=graph"), refused.getMessage());
            assertTrue(agents.dispatched.isEmpty(), "a refused run dispatches nothing");
            assertTrue(auditLog.entries().isEmpty(), "a refused run is not audited as executed");
        }
    }

    @Test
    void orchestrationsListThePlansTheCoordinatorsDeclared() {
        try (var engine = planEngine(fleetWithPlan(new RecordingAgents()))) {
            var controller = new WorkflowController(store, ControlAuthorizer.DENY_ALL, auditLog, engine);

            var plans = controller.orchestrations();

            assertEquals(1, plans.size(), "listing is read-only: the deny-all authorizer does not gate it");
            var triage = plans.get(0);
            assertEquals("ops", triage.coordinator());
            assertEquals("triage", triage.name());
            assertEquals("triage a ticket", triage.goal());
            assertEquals("LINEAR_ONLY", triage.controlFlow());
            assertEquals(List.of(
                    Map.of("path", "label", "kind", "delegate", "detail", "classifier.classify"),
                    Map.of("path", "step-2", "kind", "human-gate", "detail", "Escalate?")), triage.steps());
            assertNull(triage.manifestRefusal(), "the plan reads @input.input then its upstream: a manifest states it");
        }
    }

    @Test
    void verifyPlanRunsTheVerifierOverANamedPlanWithoutRunningIt() {
        var agents = new RecordingAgents().respond("classifier", input -> "bug");
        try (var engine = planEngine(fleetWithPlan(agents))) {
            var controller = new WorkflowController(store, ControlAuthorizer.DENY_ALL, auditLog, engine);

            var verified = controller.verifyPlan("ops", "triage").orElseThrow();

            assertTrue(verified.verified(), verified.findings().toString());
            assertTrue(verified.findings().isEmpty());
            assertEquals("triage", verified.subject());
            assertTrue(controller.verifyPlan("ops", "nope").isEmpty());
            assertTrue(controller.verifyPlan("ghost", "triage").isEmpty());
            assertTrue(agents.dispatched.isEmpty(), "verification dispatches nothing");
        }
    }

    @Test
    void verifyReportsAnUnfitNodeAndVerifierFindingsWithoutRunning() {
        var agents = new RecordingAgents().respond("a", input -> "A");
        try (var engine = planEngine(agents.fleet("a"))) {
            var controller = new WorkflowController(store, ControlAuthorizer.ALLOW_ALL, auditLog, engine);

            var unfit = controller.verify(conditionManifest(), "ops", "alice");
            assertFalse(unfit.verified());
            assertEquals(1, unfit.findings().size());
            assertTrue(unfit.findings().get(0).startsWith("node 'gate': "), unfit.findings().toString());

            var outsider = WorkflowManifest.create("outsider", "Outsider", null,
                    List.of(new WorkflowManifest.Node("ghost", "agent", "Ghost", Map.of())), List.of(), "alice");
            var refused = controller.verify(outsider, null, "alice");
            assertFalse(refused.verified());
            assertEquals("ops", refused.coordinator(), "the single registered fleet is the default");
            assertTrue(refused.findings().stream().anyMatch(f -> f.contains("not an agent of this fleet")),
                    refused.findings().toString());

            var fit = WorkflowManifest.create("fit", "Fit", null,
                    List.of(new WorkflowManifest.Node("a", "agent", "A", Map.of())), List.of(), "alice");
            assertTrue(controller.verify(fit, "ops", "alice").verified());
            assertTrue(agents.dispatched.isEmpty(), "verification dispatches nothing");
            assertTrue(store.list().isEmpty(), "verification stores nothing");
        }
    }

    @Test
    void verifyRequiresWorkflowWriteAuthorization() {
        try (var engine = planEngine(new RecordingAgents().fleet("a"))) {
            var controller = new WorkflowController(store, ControlAuthorizer.DENY_ALL, auditLog, engine);

            assertThrows(SecurityException.class,
                    () -> controller.verify(conditionManifest(), "ops", "alice"));
        }
    }

    @Test
    void planListingAndVerificationFailLoudlyWithoutAnEngine() {
        var controller = new WorkflowController(store, ControlAuthorizer.ALLOW_ALL, auditLog);

        assertThrows(IllegalStateException.class, controller::orchestrations);
        assertThrows(IllegalStateException.class, () -> controller.verifyPlan("ops", "triage"));
        assertThrows(IllegalStateException.class, controller::pendingApprovals);
    }

    private static WorkflowRun runGated(WorkflowController controller, boolean approve) throws Exception {
        var result = new AtomicReference<WorkflowRun>();
        var run = Thread.ofVirtual().start(() -> result.set(controller.run("gated", "ops", Map.of("input", "v3"),
                "alice")));
        List<org.atmosphere.ai.approval.PendingApproval> pending = List.of();
        for (int i = 0; i < 400 && pending.isEmpty(); i++) {
            TimeUnit.MILLISECONDS.sleep(25);
            pending = controller.pendingApprovals();
        }
        assertEquals(1, pending.size(), "the waiting gate is listed");
        assertEquals("Deploy?", pending.get(0).message());
        assertEquals("workflow:gated:approve", pending.get(0).toolName());
        assertTrue(controller.resolveApproval(pending.get(0).approvalId(), approve, "bob"));
        run.join(TimeUnit.SECONDS.toMillis(10));
        assertFalse(run.isAlive(), "the run ends once its gate is answered");
        assertFalse(controller.resolveApproval(pending.get(0).approvalId(), approve, "bob"),
                "an answered gate cannot be answered again");
        assertTrue(controller.pendingApprovals().isEmpty());
        return result.get();
    }

    @Test
    void anApprovalThroughThePlanEngineOpensTheGate() throws Exception {
        var agents = new RecordingAgents().respond("deploy", input -> "deployed:" + input);
        store.save(gatedManifest());
        try (var engine = planEngine(agents.fleet("deploy"))) {
            var controller = new WorkflowController(store, ControlAuthorizer.ALLOW_ALL, auditLog, engine);

            var run = runGated(controller, true);

            assertEquals(WorkflowRun.Status.SUCCEEDED, run.status());
            assertEquals("deployed:v3", run.output());
            assertTrue(auditLog.entries().stream().anyMatch(e -> e.action().equals("workflow.approve")
                    && "bob".equals(e.principal())));
        }
    }

    @Test
    void aDenialThroughThePlanEngineFailsTheGateClosed() throws Exception {
        var agents = new RecordingAgents().respond("deploy", input -> "deployed:" + input);
        store.save(gatedManifest());
        try (var engine = planEngine(agents.fleet("deploy"))) {
            var controller = new WorkflowController(store, ControlAuthorizer.ALLOW_ALL, auditLog, engine);

            var run = runGated(controller, false);

            assertEquals(WorkflowRun.Status.FAILED, run.status());
            assertEquals(WorkflowRun.NodeStatus.FAILED, run.nodeResults().get(0).status());
            assertEquals(WorkflowRun.NodeStatus.SKIPPED, run.nodeResults().get(1).status());
            assertTrue(agents.dispatched.isEmpty(), "nothing behind a denied gate runs");
        }
    }
}
