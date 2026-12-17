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
package org.atmosphere.quarkus.admin.runtime;

import jakarta.ws.rs.core.SecurityContext;
import org.atmosphere.admin.AtmosphereAdmin;
import org.atmosphere.admin.ControlAuthorizer;
import org.atmosphere.admin.coordinator.CoordinatorController;
import org.atmosphere.admin.workflow.OrchestrationPlan;
import org.atmosphere.admin.workflow.PlanVerification;
import org.atmosphere.admin.workflow.PlanWorkflowEngine;
import org.atmosphere.admin.workflow.WorkflowEngine;
import org.atmosphere.admin.workflow.WorkflowManifest;
import org.atmosphere.admin.workflow.WorkflowRun;
import org.atmosphere.admin.workflow.WorkflowRunner;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.coordinator.fleet.AgentProxy;
import org.atmosphere.coordinator.fleet.AgentResult;
import org.atmosphere.coordinator.fleet.DefaultAgentFleet;
import org.atmosphere.coordinator.fleet.DefaultAgentProxy;
import org.atmosphere.coordinator.plan.NamedPlan;
import org.atmosphere.coordinator.plan.PlanSupport;
import org.atmosphere.coordinator.transport.AgentTransport;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.policy.ControlFlowMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.security.Principal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The admin workflow engine on Quarkus: {@code atmosphere.admin.workflow.engine}
 * selects it (the plan engine by default, an unknown value fails the wiring),
 * the plan engine refuses an unfit manifest with {@code 400}, and the plan
 * listing and verification endpoints answer behind the read gate and the
 * write guard (parity with the Spring Boot starter).
 */
class WorkflowAdminEngineTest {

    private AtmosphereFramework framework;
    private AtmosphereAdmin admin;
    private AgentFleet fleet;
    private final List<String> dispatched = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        framework = new AtmosphereFramework()
                .addInitParameter(ApplicationConfig.WEBSOCKET_SUPPRESS_JSR356, "true");
        framework.init();
        AgentTransport transport = new AgentTransport() {
            @Override
            public AgentResult send(String agentName, String skill, Map<String, Object> args) {
                dispatched.add(agentName);
                return new AgentResult(agentName, skill, "bug", Map.of(), Duration.ZERO, true);
            }

            @Override
            public void stream(String agentName, String skill, Map<String, Object> args,
                               Consumer<String> onToken, Runnable onComplete) {
                throw new UnsupportedOperationException("never streamed");
            }

            @Override
            public boolean isAvailable() {
                return true;
            }
        };
        var proxies = new LinkedHashMap<String, AgentProxy>();
        proxies.put("classifier", new DefaultAgentProxy("classifier", "1.0.0", 1, true, transport));
        var plan = Workflow.of("triage a ticket")
                .delegate("classifier", "classify", Map.of("input", Workflow.ref("input.input")), "label")
                .build();
        fleet = new DefaultAgentFleet(proxies).withPlanSupport(PlanSupport.none()
                .withPlans(List.of(new NamedPlan("triage", plan, ControlFlowMode.LINEAR_ONLY))));
        // What CoordinatorProcessor publishes at endpoint registration.
        framework.getAtmosphereConfig().properties()
                .put(CoordinatorController.FLEETS_PROPERTY, Map.of("ops", fleet));
        admin = new AtmosphereAdmin(framework, 16);
    }

    @AfterEach
    void tearDown() {
        framework.destroy();
    }

    @Test
    void thePlanEngineIsWiredByDefault() {
        WorkflowAdminWiring.install(admin, framework, null);

        assertInstanceOf(PlanWorkflowEngine.class, admin.workflowController().engine());
    }

    @Test
    void theGraphEngineIsWiredOnRequest() {
        WorkflowAdminWiring.install(admin, framework, "graph");

        assertInstanceOf(WorkflowRunner.class, admin.workflowController().engine());
    }

    @Test
    void anUnknownEngineFailsTheWiring() {
        var refused = assertThrows(IllegalArgumentException.class,
                () -> WorkflowAdminWiring.install(admin, framework, "dag"));

        assertTrue(refused.getMessage().contains(WorkflowEngine.PROPERTY + "=dag"), refused.getMessage());
    }

    @Test
    void anEngineWiredOnceTheFrameworkIsDestroyedIsClosedAtOnce() {
        framework.destroy();
        // Destroying the framework clears its properties: the roster is put back for the run below.
        framework.getAtmosphereConfig().properties().put(CoordinatorController.FLEETS_PROPERTY, Map.of("ops", fleet));

        WorkflowAdminWiring.install(admin, framework, "graph");
        var engine = admin.workflowController().engine();
        var gated = WorkflowManifest.create("gated", "Gated", null,
                List.of(new WorkflowManifest.Node("gate", "approval", "Gate", Map.of("timeoutSeconds", 3600)),
                        new WorkflowManifest.Node("classifier", "agent", "Classify", Map.of())),
                List.of(new WorkflowManifest.Edge("gate", "classifier", null)), "alice");

        // The shutdown hook never runs; an engine left open would park this gate for an hour.
        var run = assertTimeoutPreemptively(Duration.ofSeconds(30), () -> engine.run(gated, "ops", Map.of()));

        assertEquals(WorkflowRun.Status.FAILED, run.status());
        assertTrue(dispatched.isEmpty(), "nothing behind the denied gate runs");
    }

    // ── HTTP ──

    private AdminResource resource(boolean writeEnabled) {
        WorkflowAdminWiring.install(admin, framework, null);
        var resource = new AdminResource();
        resource.admin = admin;
        resource.writeEnabledOverride = writeEnabled;
        return resource;
    }

    private static SecurityContext securityContextFor(String name) {
        var ctx = Mockito.mock(SecurityContext.class);
        Principal p = () -> name;
        Mockito.when(ctx.getUserPrincipal()).thenReturn(p);
        return ctx;
    }

    private static WorkflowManifest routed() {
        return WorkflowManifest.create("routed", "Routed", null,
                List.of(new WorkflowManifest.Node("classifier", "agent", "Classify", Map.of()),
                        new WorkflowManifest.Node("gate", "condition", "Gate", Map.of())),
                List.of(new WorkflowManifest.Edge("classifier", "gate", null)), "alice");
    }

    @Test
    void savingAnUnfitManifestUnderThePlanEngineAnswers400NamingTheNode() {
        admin.setAuthorizer(ControlAuthorizer.REQUIRE_PRINCIPAL);
        var response = resource(true).saveWorkflow(securityContextFor("alice"), routed());

        assertEquals(400, response.getStatus());
        var error = String.valueOf(((Map<?, ?>) response.getEntity()).get("error"));
        assertTrue(error.contains("node 'gate'"), error);
        assertTrue(error.contains("atmosphere.admin.workflow.engine=graph"), error);
        assertTrue(admin.workflowController().list().isEmpty(), "a refused manifest is not stored");
    }

    @Test
    void thePlanListingAndANamedPlanVerificationAreReads() {
        var resource = resource(false);

        var plans = resource.listOrchestrationPlans();
        assertEquals(200, plans.getStatus());
        var listed = (List<?>) plans.getEntity();
        var triage = (OrchestrationPlan) listed.get(0);
        assertEquals("ops", triage.coordinator());
        assertEquals("triage", triage.name());

        var verified = resource.verifyOrchestrationPlan("ops", "triage");
        assertEquals(200, verified.getStatus());
        assertTrue(((PlanVerification) verified.getEntity()).verified());
        assertEquals(404, resource.verifyOrchestrationPlan("ops", "nope").getStatus());
        assertTrue(dispatched.isEmpty(), "verification dispatches nothing");
    }

    @Test
    void verifyingAPostedManifestIsGuardedAsAWrite() {
        admin.setAuthorizer(ControlAuthorizer.REQUIRE_PRINCIPAL);

        assertEquals(403, resource(false).verifyWorkflow(securityContextFor("alice"), null, routed()).getStatus());
    }

    @Test
    void aPostedManifestIsVerifiedWithoutRunning() {
        admin.setAuthorizer(ControlAuthorizer.REQUIRE_PRINCIPAL);
        var resource = resource(true);

        var unfit = resource.verifyWorkflow(securityContextFor("alice"), "ops", routed());
        assertEquals(200, unfit.getStatus());
        var report = (PlanVerification) unfit.getEntity();
        assertFalse(report.verified());
        assertTrue(report.findings().get(0).startsWith("node 'gate': "), report.findings().toString());
        assertTrue(dispatched.isEmpty(), "verification dispatches nothing");
    }

    @Test
    void aMissingManifestBodyAnswers400() {
        admin.setAuthorizer(ControlAuthorizer.REQUIRE_PRINCIPAL);
        var resource = resource(true);

        assertEquals(400, resource.saveWorkflow(securityContextFor("alice"), null).getStatus());
        assertEquals(400, resource.verifyWorkflow(securityContextFor("alice"), "ops", null).getStatus());
        assertEquals(401, resource.saveWorkflow(null, null).getStatus(),
                "an anonymous caller is refused before the body is read");
    }

    @Test
    void approvalsAreListedThroughTheEngine() {
        var response = resource(false).listWorkflowApprovals();

        assertEquals(200, response.getStatus());
        assertEquals(List.of(), response.getEntity());
    }
}
