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

import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.MsAgentOsPolicy;
import org.atmosphere.ai.tool.DefaultToolRegistry;
import org.atmosphere.ai.tool.ToolAuthorization;
import org.atmosphere.ai.tool.ToolAuthorizationRegistry;
import org.atmosphere.ai.tool.ToolDefinition;
import org.atmosphere.ai.tool.ToolRegistry;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;
import org.atmosphere.verifier.execute.GatedToolDispatcher;
import org.atmosphere.verifier.execute.RegistryToolDispatcher;
import org.atmosphere.verifier.execute.ToolDispatchException;
import org.atmosphere.verifier.execute.ToolDispatcher;
import org.atmosphere.verifier.execute.WorkflowExecutionException;
import org.atmosphere.verifier.execute.WorkflowExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tool a plan calls passes the gates of a tool a model calls: a plan has
 * nobody to ask and no caller, so a tool that needs an approval or a role does
 * not run, unless an approval gate in front of the dispatcher approved it.
 */
class RegistryToolDispatcherGateTest {

    private static final String WIPE = "wipe_mailbox";
    private static final String PURGE = "purge_account";
    private static final String COUNT = "repeat";

    private final List<Map<String, Object>> runs = new ArrayList<>();

    @AfterEach
    void forgetAuthorizations() {
        ToolAuthorizationRegistry.unregister(PURGE);
    }

    private ToolRegistry registry() {
        var registry = new DefaultToolRegistry();
        registry.register(recording(WIPE).requiresApproval("Wipe the mailbox?").build());
        registry.register(recording(PURGE).build());
        ToolAuthorizationRegistry.register(PURGE, new ToolAuthorization(java.util.Set.of("admin"), java.util.Set.of()));
        registry.register(recording("lookup").build());
        registry.register(ToolDefinition.builder(COUNT, "test tool")
                .parameter("times", "how many", "integer", true)
                .parameter("loud", "whether", "boolean", true)
                .parameter("label", "a label", "string", true)
                .executor(args -> {
                    runs.add(Map.copyOf(args));
                    return args.get("times");
                })
                .build());
        registry.register(ToolDefinition.builder("slow", "test tool")
                .executionTimeout(1)
                .executor(args -> {
                    Thread.sleep(5_000);
                    return "never";
                })
                .build());
        registry.register(ToolDefinition.builder("nothing", "test tool").executor(args -> null).build());
        return registry;
    }

    private ToolDefinition.Builder recording(String name) {
        return ToolDefinition.builder(name, "test tool")
                .parameter("id", "an id", "string", true)
                .executor(args -> {
                    runs.add(Map.copyOf(args));
                    return "ran-" + name;
                });
    }

    @Test
    void aToolThatNeedsAnApprovalDoesNotRunInAPlan() {
        var refused = assertThrows(ToolDispatchException.class,
                () -> new RegistryToolDispatcher(registry()).dispatch(WIPE, Map.of("id", "A-1")));

        assertEquals(WIPE, refused.toolName());
        assertTrue(runs.isEmpty(), "the tool must not have run");
    }

    @Test
    void aToolThatRequiresARoleDoesNotRunInAPlan() {
        assertThrows(ToolDispatchException.class,
                () -> new RegistryToolDispatcher(registry()).dispatch(PURGE, Map.of("id", "A-1")));

        assertTrue(runs.isEmpty(), "the tool must not have run");
    }

    @Test
    void aCallWithInvalidArgumentsDoesNotRun() {
        var refused = assertThrows(ToolDispatchException.class,
                () -> new RegistryToolDispatcher(registry()).dispatch("lookup", Map.of()));

        assertTrue(refused.getMessage().contains("id"), refused.getMessage());
        assertTrue(runs.isEmpty(), "the tool must not have run");
    }

    @Test
    void aToolStoppedAtItsTimeLimitFailsTheCall() {
        var refused = assertThrows(ToolDispatchException.class,
                () -> new RegistryToolDispatcher(registry()).dispatch("slow", Map.of()));

        assertTrue(refused.getMessage().contains("deadline"), refused.getMessage());
    }

    @Test
    void anUngatedToolReturnsItsValueAsText() {
        var dispatcher = new RegistryToolDispatcher(registry());

        assertEquals("ran-lookup", dispatcher.dispatch("lookup", Map.of("id", "A-1")));
        assertEquals("null", dispatcher.dispatch("nothing", Map.of()));
        assertEquals("Tool 'absent' failed: Unknown tool: absent",
                assertThrows(ToolDispatchException.class, () -> dispatcher.dispatch("absent", Map.of())).getMessage());
    }

    /** A plan binds the result of a step as text, whatever the next tool declares. */
    @Test
    void aBoundTextIsPassedAsTheTypeTheParameterDeclares() {
        var dispatcher = new RegistryToolDispatcher(registry());

        assertEquals("3", dispatcher.dispatch(COUNT, Map.of("times", "3", "loud", "true", "label", 15)));
        assertEquals(Map.of("times", 3, "loud", true, "label", "15"), runs.get(0));

        var refused = assertThrows(ToolDispatchException.class,
                () -> dispatcher.dispatch(COUNT, Map.of("times", "three", "loud", "true", "label", "x")));
        assertTrue(refused.getMessage().contains("times"), refused.getMessage());
        assertEquals(1, runs.size(), "a text that is not a number must not reach the tool");
    }

    @Test
    void theApprovalGateInFrontRunsAToolThatNeedsAnApproval() {
        var approving = new GatedToolDispatcher(new RegistryToolDispatcher(registry()), (name, args) -> true);

        assertEquals("ran-" + WIPE, approving.dispatch(WIPE, Map.of("id", "A-1")));
        assertEquals(1, runs.size());

        var denying = new GatedToolDispatcher(new RegistryToolDispatcher(registry()), (name, args) -> false);
        assertThrows(RuntimeException.class, () -> denying.dispatch(WIPE, Map.of("id", "A-1")));
        assertEquals(1, runs.size(), "a denied call must not run");
    }

    /** An approver stands in for the approval a tool asks for, not for a role. */
    @Test
    void theApprovalGateDoesNotStandInForARole() {
        var approving = new GatedToolDispatcher(new RegistryToolDispatcher(registry()), (name, args) -> true);

        assertThrows(ToolDispatchException.class, () -> approving.dispatch(PURGE, Map.of("id", "A-1")));
        assertTrue(runs.isEmpty(), "the tool must not have run");
    }

    /**
     * A dispatcher between the gate and the registry that forwards only
     * {@code dispatch} loses the approval: the call is refused, and the
     * refusal says an approval is what is missing.
     */
    @Test
    void aWrapperThatDoesNotForwardTheApprovalKeepsTheRefusal() {
        var registry = new RegistryToolDispatcher(registry());
        ToolDispatcher wrapper = registry::dispatch;
        var approving = new GatedToolDispatcher(wrapper, (name, args) -> true);

        var refused = assertThrows(ToolDispatchException.class,
                () -> approving.dispatch(WIPE, Map.of("id", "A-1")));

        assertTrue(refused.getMessage().toLowerCase().contains("approval"), refused.getMessage());
        assertTrue(runs.isEmpty(), "the tool must not have run");
    }

    @Test
    void theApplicationsGovernancePoliciesAdmitAPlansToolCalls() {
        List<GovernancePolicy> policies = List.of(new MsAgentOsPolicy(
                "block-lookup", "yaml:test", "1.0",
                List.of(new MsAgentOsPolicy.Rule("deny-lookup", "tool_name", MsAgentOsPolicy.Operator.EQ,
                        "lookup", 100, "Lookups are not allowed", MsAgentOsPolicy.Action.DENY, null)),
                MsAgentOsPolicy.Action.ALLOW));
        var dispatcher = new RegistryToolDispatcher(registry(), policies);

        var refused = assertThrows(ToolDispatchException.class,
                () -> dispatcher.dispatch("lookup", Map.of("id", "A-1")));

        assertTrue(refused.getMessage().contains("block-lookup"), refused.getMessage());
        assertTrue(runs.isEmpty(), "the tool must not have run");
        assertEquals("null", dispatcher.dispatch("nothing", Map.of()), "a tool no rule names still runs");
    }

    @Test
    void aVerifiedPlanThatCallsAToolNeedingAnApprovalStopsThere() {
        var executor = new WorkflowExecutor(new RegistryToolDispatcher(registry()));
        var plan = new Workflow("lookup then wipe", List.of(
                new WorkflowStep("lookup", new ToolCallNode("lookup", Map.of("id", "A-1"), "found")),
                new WorkflowStep("wipe", new ToolCallNode(WIPE, Map.of("id", "A-1"), null))));

        var stopped = assertThrows(WorkflowExecutionException.class, () -> executor.run(plan, Map.of()));

        assertInstanceOf(ToolDispatchException.class, stopped.getCause());
        assertEquals("ran-lookup", stopped.partialEnv().get("found"));
        assertEquals(1, runs.size(), "only the first step ran");
    }
}
