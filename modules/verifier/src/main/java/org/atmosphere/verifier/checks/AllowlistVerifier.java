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
package org.atmosphere.verifier.checks;

import org.atmosphere.ai.tool.ToolRegistry;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.policy.CallNames;
import org.atmosphere.verifier.policy.Policy;
import org.atmosphere.verifier.spi.PlanVerifier;
import org.atmosphere.verifier.spi.VerificationResult;
import org.atmosphere.verifier.spi.Violation;

import java.util.ArrayList;
import java.util.List;

/**
 * Asserts every {@link org.atmosphere.verifier.ast.ToolCallNode} in the
 * workflow — including those nested in conditional branches — names a tool
 * that (a) appears in {@link Policy#allowedTools()} and (b) is actually
 * registered with the supplied {@link ToolRegistry}.
 *
 * <p>A {@link org.atmosphere.verifier.ast.DelegateNode}, standalone or as a
 * fan-out branch, is allowed when {@link Policy#allowedTools()} lists
 * {@code agent.skill} or {@code agent.*}. It is not looked up in the
 * {@link ToolRegistry}: it names a fleet agent, not a tool. The
 * {@code agent.*} wildcard admits delegates only; a tool call is always
 * matched on its exact name.</p>
 *
 * <p>The dual check matters: the policy might allow {@code send_email}
 * even though no implementation is registered (deployment drift), or a
 * tool might be registered but absent from the policy (drift the other
 * way). Both surface as violations — distinct categories, same family.</p>
 *
 * <p>Priority 10 — runs first (after the structural gate) so downstream
 * verifiers don't waste effort on a plan that already names disallowed or
 * missing tools.</p>
 */
public final class AllowlistVerifier implements PlanVerifier {

    static final String CATEGORY = "allowlist";

    @Override
    public String name() {
        return "allowlist";
    }

    @Override
    public int priority() {
        return 10;
    }

    @Override
    public VerificationResult verify(Workflow workflow, Policy policy, ToolRegistry registry) {
        List<Violation> violations = new ArrayList<>();
        PlanWalk.forEachCall(workflow.steps(),
                (call, stepPath) -> checkOneCall(call, stepPath, policy, registry, violations));
        return VerificationResult.of(violations);
    }

    private void checkOneCall(PlanWalk.Call call,
                              String stepPath,
                              Policy policy,
                              ToolRegistry registry,
                              List<Violation> out) {
        String toolName = call.toolName();
        if (call.delegate()) {
            String agentWildcard = CallNames.agentWildcard(toolName);
            if (!policy.allowedTools().contains(toolName)
                    && !policy.allowedTools().contains(agentWildcard)) {
                out.add(new Violation(
                        CATEGORY,
                        "Delegate '" + toolName + "' is not in policy allowlist "
                                + policy.allowedTools() + " (allow '" + toolName
                                + "' or '" + agentWildcard + "')",
                        stepPath + call.nameField()));
            }
            return;
        }
        if (!policy.allowedTools().contains(toolName)) {
            out.add(new Violation(
                    CATEGORY,
                    "Tool '" + toolName + "' is not in policy allowlist "
                            + policy.allowedTools(),
                    stepPath + ".toolName"));
            return;
        }
        if (registry.getTool(toolName).isEmpty()) {
            out.add(new Violation(
                    CATEGORY,
                    "Tool '" + toolName
                            + "' is allowed by policy but not registered "
                            + "with the ToolRegistry",
                    stepPath + ".toolName"));
        }
    }
}
