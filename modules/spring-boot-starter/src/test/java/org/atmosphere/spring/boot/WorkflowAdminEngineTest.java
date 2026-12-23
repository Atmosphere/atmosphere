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
package org.atmosphere.spring.boot;

import org.atmosphere.admin.AtmosphereAdmin;
import org.atmosphere.admin.ControlAuditLog;
import org.atmosphere.admin.ControlAuthorizer;
import org.atmosphere.admin.coordinator.CoordinatorController;
import org.atmosphere.admin.workflow.InMemoryWorkflowStore;
import org.atmosphere.admin.workflow.PlanWorkflowEngine;
import org.atmosphere.admin.workflow.WorkflowController;
import org.atmosphere.admin.workflow.WorkflowEngine;
import org.atmosphere.admin.workflow.WorkflowEngines;
import org.atmosphere.admin.workflow.WorkflowManifest;
import org.atmosphere.admin.workflow.WorkflowRunner;
import org.atmosphere.admin.workflow.WorkflowStore;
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
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.Principal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The admin workflow engine on Spring Boot: {@code atmosphere.admin.workflow.engine}
 * selects it (the plan engine by default, an unknown value fails the wiring),
 * the plan engine refuses an unfit manifest with {@code 400} on save and run,
 * and the plan listing and verification endpoints answer behind the read gate
 * and the write guard.
 */
class WorkflowAdminEngineTest {

    private static final String ROUTED = """
            {"id":"routed","name":"Routed","description":"","createdBy":"alice",
             "createdAt":"2026-12-17T00:00:00Z","updatedAt":"2026-12-17T00:00:00Z","version":1,
             "nodes":[{"id":"a","type":"agent","label":"A","config":{}},
                      {"id":"gate","type":"condition","label":"Gate","config":{}},
                      {"id":"b","type":"agent","label":"B","config":{}}],
             "edges":[{"from":"a","to":"gate","condition":null},
                      {"from":"gate","to":"b","condition":"contains:spam"}]}
            """;

    private static final String FIT = """
            {"id":"fit","name":"Fit","description":"","createdBy":"alice",
             "createdAt":"2026-12-17T00:00:00Z","updatedAt":"2026-12-17T00:00:00Z","version":1,
             "nodes":[{"id":"classifier","type":"agent","label":"Classify","config":{}}],
             "edges":[]}
            """;

    private AtmosphereFramework framework;
    private final List<String> dispatched = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        framework = new AtmosphereFramework()
                .addInitParameter(ApplicationConfig.WEBSOCKET_SUPPRESS_JSR356, "true");
        framework.init();
    }

    @AfterEach
    void tearDown() {
        framework.destroy();
    }

    /** A fleet of the agent {@code classifier} whose coordinator declared the plan {@code triage}. */
    private AgentFleet fleet() {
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
        return new DefaultAgentFleet(proxies).withPlanSupport(PlanSupport.none()
                .withPlans(List.of(new NamedPlan("triage", plan, ControlFlowMode.LINEAR_ONLY))));
    }

    private WorkflowController wire(MockEnvironment env) {
        framework.getAtmosphereConfig().properties()
                .put(CoordinatorController.FLEETS_PROPERTY, Map.of("ops", fleet()));
        var noStore = new StaticListableBeanFactory().getBeanProvider(WorkflowStore.class);
        return new AtmosphereAdminAutoConfiguration.CoordinatorAdminConfiguration()
                .atmosphereAdminWorkflowController(new AtmosphereAdmin(framework, 16), framework, noStore, env);
    }

    @Test
    void thePlanEngineIsWiredByDefault() {
        var controller = wire(new MockEnvironment());

        assertInstanceOf(PlanWorkflowEngine.class, controller.engine());
    }

    @Test
    void theGraphEngineIsWiredOnRequest() {
        var controller = wire(new MockEnvironment().withProperty(WorkflowEngine.PROPERTY, "graph"));

        assertInstanceOf(WorkflowRunner.class, controller.engine());
    }

    @Test
    void anUnknownEngineFailsTheWiring() {
        var env = new MockEnvironment().withProperty(WorkflowEngine.PROPERTY, "dag");

        var refused = assertThrows(IllegalArgumentException.class, () -> wire(env));

        assertTrue(refused.getMessage().contains("atmosphere.admin.workflow.engine=dag"), refused.getMessage());
    }

    // ── HTTP ──

    private MockMvc mvc(WorkflowEngine engine, WorkflowStore store, boolean writeEnabled) {
        var admin = Mockito.mock(AtmosphereAdmin.class);
        Mockito.when(admin.auditLog()).thenReturn(new ControlAuditLog(100));
        Mockito.when(admin.authorizer()).thenReturn(ControlAuthorizer.REQUIRE_PRINCIPAL);
        Mockito.when(admin.workflowController()).thenReturn(new WorkflowController(
                store, ControlAuthorizer.REQUIRE_PRINCIPAL, new ControlAuditLog(100), engine));
        var env = new MockEnvironment().withProperty("atmosphere.admin.http-write-enabled",
                String.valueOf(writeEnabled));
        return MockMvcBuilders.standaloneSetup(new AtmosphereAdminEndpoint(admin, env)).build();
    }

    private WorkflowEngine planEngine() {
        var fleet = fleet();
        return WorkflowEngines.create(null, () -> Map.of("ops", fleet));
    }

    @Test
    void savingAnUnfitManifestUnderThePlanEngineAnswers400NamingTheNode() throws Exception {
        var store = new InMemoryWorkflowStore();
        Principal alice = () -> "alice";
        try (var engine = planEngine()) {
            mvc(engine, store, true).perform(post("/api/admin/workflow").principal(alice)
                            .contentType(MediaType.APPLICATION_JSON).content(ROUTED))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error", containsString("node 'gate'")))
                    .andExpect(jsonPath("$.error", containsString("contains:spam")))
                    .andExpect(jsonPath("$.error", containsString("atmosphere.admin.workflow.engine=graph")));
        }
        assertTrue(store.list().isEmpty(), "a refused manifest is not stored");
    }

    @Test
    void runningAnUnfitStoredManifestUnderThePlanEngineAnswers400() throws Exception {
        var store = new InMemoryWorkflowStore();
        store.save(WorkflowManifest.create("routed", "Routed", null,
                List.of(new WorkflowManifest.Node("a", "agent", "A", Map.of()),
                        new WorkflowManifest.Node("gate", "condition", "Gate", Map.of())),
                List.of(new WorkflowManifest.Edge("a", "gate", null)), "alice"));
        Principal alice = () -> "alice";
        try (var engine = planEngine()) {
            mvc(engine, store, true).perform(post("/api/admin/workflow/routed/run").principal(alice)
                            .param("coordinator", "ops")
                            .contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error", containsString("node 'gate'")))
                    .andExpect(jsonPath("$.error", containsString("atmosphere.admin.workflow.engine=graph")));
        }
        assertTrue(dispatched.isEmpty(), "a refused run dispatches nothing");
    }

    @Test
    void theGraphEngineSavesTheSameManifest() throws Exception {
        var store = new InMemoryWorkflowStore();
        Principal alice = () -> "alice";
        try (var engine = WorkflowEngines.create("graph", Map::of)) {
            mvc(engine, store, true).perform(post("/api/admin/workflow").principal(alice)
                            .contentType(MediaType.APPLICATION_JSON).content(ROUTED))
                    .andExpect(status().isOk());
        }
        assertTrue(store.findById("routed").isPresent());
    }

    @Test
    void thePlanListingIsARead() throws Exception {
        try (var engine = planEngine()) {
            mvc(engine, new InMemoryWorkflowStore(), false).perform(get("/api/admin/workflow/plans"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].coordinator").value("ops"))
                    .andExpect(jsonPath("$[0].name").value("triage"))
                    .andExpect(jsonPath("$[0].controlFlow").value("LINEAR_ONLY"))
                    .andExpect(jsonPath("$[0].steps[0].detail").value("classifier.classify"));
        }
    }

    @Test
    void aNamedPlanIsVerifiedWithoutRunning() throws Exception {
        try (var engine = planEngine()) {
            var mvc = mvc(engine, new InMemoryWorkflowStore(), false);
            mvc.perform(get("/api/admin/workflow/plans/ops/triage/verify"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.verified").value(true))
                    .andExpect(jsonPath("$.subject").value("triage"));
            mvc.perform(get("/api/admin/workflow/plans/ops/nope/verify"))
                    .andExpect(status().isNotFound());
        }
        assertTrue(dispatched.isEmpty(), "verification dispatches nothing");
    }

    @Test
    void verifyingAPostedManifestIsGuardedAsAWrite() throws Exception {
        try (var engine = planEngine()) {
            mvc(engine, new InMemoryWorkflowStore(), false).perform(post("/api/admin/workflow/verify")
                            .principal(() -> "alice")
                            .contentType(MediaType.APPLICATION_JSON).content(FIT))
                    .andExpect(status().isForbidden());
            mvc(engine, new InMemoryWorkflowStore(), true).perform(post("/api/admin/workflow/verify")
                            .contentType(MediaType.APPLICATION_JSON).content(FIT))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    void aPostedManifestIsVerifiedWithoutRunning() throws Exception {
        Principal alice = () -> "alice";
        try (var engine = planEngine()) {
            var mvc = mvc(engine, new InMemoryWorkflowStore(), true);
            mvc.perform(post("/api/admin/workflow/verify").principal(alice)
                            .contentType(MediaType.APPLICATION_JSON).content(FIT))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.verified").value(true))
                    .andExpect(jsonPath("$.coordinator").value("ops"));
            mvc.perform(post("/api/admin/workflow/verify").principal(alice)
                            .contentType(MediaType.APPLICATION_JSON).content(ROUTED))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.verified").value(false))
                    .andExpect(jsonPath("$.findings[0]", containsString("node 'gate'")));
        }
        assertTrue(dispatched.isEmpty(), "verification dispatches nothing");
    }
}
