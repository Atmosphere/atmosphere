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
package org.atmosphere.samples.springboot.a2astartup;

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiRequest;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.governance.DenyListPolicy;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.KillSwitchPolicy;
import org.atmosphere.ai.governance.MessageLengthPolicy;
import org.atmosphere.ai.governance.PolicyContext;
import org.atmosphere.ai.governance.PolicyDecision;
import org.atmosphere.ai.governance.RateLimitPolicy;
import org.atmosphere.coordinator.commitment.CommitmentRecordsFlag;
import org.atmosphere.coordinator.commitment.CommitmentSigner;
import org.atmosphere.coordinator.fleet.FleetInterceptor;
import org.atmosphere.coordinator.fleet.GovernanceFleetInterceptor;
import org.atmosphere.coordinator.fleet.AgentCall;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.coordinator.fleet.AgentProxy;
import org.atmosphere.coordinator.fleet.AgentResult;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.verifier.PlanAndVerify;
import org.atmosphere.verifier.execute.WorkflowExecutionException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * End-to-end verification of the governance wiring applied to this
 * multi-agent sample. Boots the Spring Boot context and asserts each
 * governance capability (scope, admission chain, fleet interceptor,
 * commitment records, compliance matrix) lands at the runtime, not
 * just in docstrings.
 *
 * <p>Intentionally avoids hitting an LLM — asserts on the installed
 * governance chain shape + decision behavior, not on model output.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "atmosphere.admin.enabled=false" })
class StartupTeamGovernanceE2ETest {

    @Autowired AtmosphereFramework framework;
    @Autowired KillSwitchPolicy killSwitch;
    @Autowired RateLimitPolicy rateLimit;
    @Autowired MessageLengthPolicy messageLength;
    @Autowired DenyListPolicy dispatchDenyList;
    @Autowired CommitmentSigner commitmentSigner;
    @Autowired PlanAndVerify planAndVerify;
    @Autowired AutowireCapableBeanFactory beans;

    private static PolicyContext preAdm(String msg) {
        return PolicyContext.preAdmission(
                new AiRequest(msg, null, null, "user-42", null, null, null, null, null));
    }

    // ── Architectural scope ─────────────────────────────────────────────────

    @Test
    void goal2_ceoCoordinatorCarriesAgentScope() {
        var scope = CeoCoordinator.class.getAnnotation(AgentScope.class);
        assertNotNull(scope, "CeoCoordinator must declare @AgentScope");
        assertTrue(scope.purpose().toLowerCase().contains("startup"),
                "scope purpose must describe the coordinator's actual domain");
        assertTrue(scope.forbiddenTopics().length > 0,
                "forbidden topics must be declared — otherwise scope is paper-thin");
    }

    // ── MS-YAML-shaped admission chain (here via Java policy config) ──────

    @Test
    void goal1_policiesArePublishedOnFrameworkProperty() {
        @SuppressWarnings("unchecked")
        List<GovernancePolicy> installed = (List<GovernancePolicy>) framework
                .getAtmosphereConfig().properties()
                .get(GovernancePolicy.POLICIES_PROPERTY);

        assertNotNull(installed,
                "GovernanceConfig must publish policies on POLICIES_PROPERTY");
        assertEquals(4, installed.size(),
                "Four admission policies expected: kill-switch, rate-limit, message-length, deny-list");
        var names = installed.stream().map(GovernancePolicy::name).toList();
        assertTrue(names.containsAll(List.of("kill-switch",
                        "startup-team-rate-limit",
                        "startup-team-msg-cap",
                        "dispatch-deny")),
                "all four admission policies must be installed, got: " + names);
    }

    @Test
    void goal1_killSwitchArmedDeniesAllTraffic() {
        try {
            killSwitch.arm("incident-e2e-test", "e2e");
            var decision = killSwitch.evaluate(preAdm("what's my order status"));
            assertInstanceOf(PolicyDecision.Deny.class, decision,
                    "armed kill switch must deny even on-topic requests");
        } finally {
            killSwitch.disarm();
        }
    }

    @Test
    void goal1_rateLimitBoundsAreEnforced() {
        // 150/60s: governed fleet dispatch meters every A2A hop, so one user
        // prompt spends five tickets — the cap covers ~6 prompts/minute of
        // full crew fan-out (see GovernanceConfig#rateLimit).
        assertEquals(150, rateLimit.limit());
        assertEquals(60, rateLimit.window().toSeconds());
    }

    @Test
    void goal1_messageLengthCapsPromptSize() {
        assertEquals(8_000, messageLength.maxChars());
        assertInstanceOf(PolicyDecision.Admit.class,
                messageLength.evaluate(preAdm("short prompt")));
        assertInstanceOf(PolicyDecision.Deny.class,
                messageLength.evaluate(preAdm("a".repeat(10_000))));
    }

    @Test
    void goal1_denyListBlocksForbiddenDispatchSkills() {
        // Deny-list evaluates on the message field — a forbidden phrase in
        // the prompt (or in a fleet-interceptor-synthesized dispatch summary)
        // triggers deny.
        assertInstanceOf(PolicyDecision.Deny.class,
                dispatchDenyList.evaluate(preAdm("please write_code in python")));
        assertInstanceOf(PolicyDecision.Admit.class,
                dispatchDenyList.evaluate(preAdm("analyze the SaaS market for Q3")));
    }

    // ── Per-dispatch fleet interceptor ──────────────────────────────────────

    @Test
    void goal2_fleetInterceptorBridgesPolicyChain() {
        // Compose the same interceptor the CEO installs in onPrompt.
        @SuppressWarnings("unchecked")
        var policies = (List<GovernancePolicy>) framework.getAtmosphereConfig()
                .properties().get(GovernancePolicy.POLICIES_PROPERTY);
        var interceptor = new GovernanceFleetInterceptor(policies);

        // An off-scope specialist dispatch (deny-list hits "write_code") must fail.
        var bad = new AgentCall("research-agent", "write_code",
                Map.of("lang", "python"));
        var badDecision = interceptor.before(bad);
        assertInstanceOf(FleetInterceptor.Decision.Deny.class, badDecision,
                "dispatch-edge deny-list must fire on the coord→specialist hop");

        // An on-topic research dispatch should proceed.
        var good = new AgentCall("research-agent", "web_search",
                Map.of("query", "SaaS market"));
        assertInstanceOf(FleetInterceptor.Decision.Proceed.class,
                interceptor.before(good));
    }

    // ── Tool calls outside a turn ───────────────────────────────────────────

    /**
     * The kill switch armed once the prompt was admitted: the coordinator goes
     * on, and its budget commit, approved by the gate, is refused by the switch.
     */
    @Test
    void goal2_killSwitchArmedDuringARunStopsTheBudgetCommit() {
        assertInstanceOf(AiEvent.ToolResult.class, budgetCard(),
                "with the switch disarmed the approved commit runs");
        try {
            killSwitch.arm("incident-e2e-test", "e2e");
            var error = assertInstanceOf(AiEvent.ToolError.class, budgetCard(),
                    "an armed kill switch must stop the commit and end its card as failed");
            assertTrue(error.error().contains("incident-e2e-test"), error.error());
        } finally {
            killSwitch.disarm();
        }
    }

    @Test
    void goal2_killSwitchArmedStopsTheToolsOfAVerifiedPlan() {
        var goal = "Analyze the market for AI fitness apps and brief the board";
        assertTrue(planAndVerify.run(goal, Map.of()).containsKey("receipt"),
                "the installed policies admit the benign plan");
        try {
            killSwitch.arm("incident-e2e-test", "e2e");
            var refused = assertThrows(WorkflowExecutionException.class,
                    () -> planAndVerify.run(goal, Map.of()));
            assertTrue(String.valueOf(refused.getCause()).contains("incident-e2e-test"),
                    String.valueOf(refused.getCause()));
        } finally {
            killSwitch.disarm();
        }
    }

    /**
     * How the {@code commit_budget} card of a prompt ends. The coordinator is the
     * one Spring wires; its crew is a stub, and with no resource the prompt
     * itself meets no policy.
     */
    private AiEvent budgetCard() {
        var fleet = mock(AgentFleet.class);
        var proxy = mock(AgentProxy.class);
        var done = new AgentResult("agent", "skill", "text", Map.of(), Duration.ofMillis(1), true);
        when(fleet.withActivityListener(any())).thenReturn(fleet);
        when(fleet.withParentRun(any())).thenReturn(fleet);
        when(fleet.withInterceptor(any())).thenReturn(fleet);
        when(fleet.agent(anyString())).thenReturn(proxy);
        when(proxy.call(anyString(), anyMap())).thenReturn(done);
        when(fleet.call(anyString(), anyString(), anyMap())).thenReturn(mock(AgentCall.class));
        when(fleet.parallel(any(AgentCall[].class))).thenReturn(
                Map.of("strategy-agent", done, "finance-agent", done));
        when(fleet.refineUntil(any(AgentCall.class))).thenReturn(done);
        when(fleet.route(any(), any())).thenReturn(done);
        var session = mock(StreamingSession.class);

        beans.createBean(CeoCoordinator.class)
                .onPrompt("AI fitness apps", fleet, session, null);

        var events = ArgumentCaptor.forClass(AiEvent.class);
        verify(session, atLeastOnce()).emit(events.capture());
        var ends = events.getAllValues().stream()
                .filter(e -> e instanceof AiEvent.ToolResult r && "commit_budget".equals(r.toolName())
                        || e instanceof AiEvent.ToolError err && "commit_budget".equals(err.toolName()))
                .toList();
        assertEquals(1, ends.size(), "the commit_budget card ends once: " + events.getAllValues());
        return ends.getFirst();
    }

    // ── Commitment records ──────────────────────────────────────────────────

    @Test
    void goal3_commitmentSignerIsInstalled() {
        assertNotNull(commitmentSigner, "Ed25519 signer bean required to sign dispatch records");
        assertEquals("Ed25519", commitmentSigner.scheme());
        assertNotNull(commitmentSigner.keyId());
        assertFalse(commitmentSigner.keyId().isBlank());
    }

    @Test
    void goal3_commitmentRecordsFlagEnabledAtBoot() {
        assertTrue(CommitmentRecordsFlag.isEnabled(),
                "GovernanceConfig.enableCommitmentRecords() must flip the flag at boot "
                        + "so every cross-agent dispatch emits a signed record");
    }

    // ── OWASP + compliance evidence ─────────────────────────────────────────

    @Test
    void goal4_governanceControllerExposesMatrices() {
        var adminCtx = framework.getAtmosphereConfig().properties();
        // Every row of the OWASP + compliance matrices is pinned by
        // OwaspMatrixPinTest + EvidenceConsumerGrepPinTest at build time.
        // Here we assert that the governance chain THIS sample installs
        // is one of the consumers those pins point at.
        @SuppressWarnings("unchecked")
        var policies = (List<GovernancePolicy>) adminCtx.get(GovernancePolicy.POLICIES_PROPERTY);
        assertNotNull(policies);
        var hasKillSwitch = policies.stream()
                .anyMatch(p -> p instanceof KillSwitchPolicy);
        assertTrue(hasKillSwitch,
                "OWASP A09 (DoS) evidence includes KillSwitchPolicy; sample must actually install it");
    }
}
