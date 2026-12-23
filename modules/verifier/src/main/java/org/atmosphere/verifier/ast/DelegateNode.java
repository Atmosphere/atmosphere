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
package org.atmosphere.verifier.ast;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Delegates one skill to an agent of the fleet: the orchestration
 * counterpart of {@link ToolCallNode}. Argument values are literals or
 * {@link SymRef}s at any depth, exactly like a tool call's.
 *
 * <p>Every verifier sees a delegate as a call named
 * {@link #toolName() agent.skill}: the allowlist admits it when the policy
 * lists {@code agent.skill} or {@code agent.*} (a fleet agent is not a
 * registered tool, so no {@code ToolRegistry} lookup applies), and the
 * capability, taint, automaton and SMT checks apply a rule keyed on that
 * name or on {@code agent.*} alike
 * ({@link org.atmosphere.verifier.policy.CallNames}).</p>
 *
 * <p>The {@code WorkflowExecutor} does not run delegates; a plan holding one
 * runs through {@code AgentFleet.execute} in {@code atmosphere-coordinator}.
 * The value bound under {@code resultBinding} is the agent's output text.</p>
 *
 * @param agent         name of the fleet agent; non-blank, no {@code '.'}.
 * @param skill         skill to invoke on it; non-blank, no {@code '.'}.
 * @param arguments     argument map; values are literals or {@link SymRef}.
 * @param resultBinding optional name under which the output is bound for
 *                      later steps; may be {@code null} or blank.
 * @param outputType    optional fully-qualified class name of the agent's
 *                      typed output; {@code null} when the output is text.
 */
public record DelegateNode(String agent,
                           String skill,
                           Map<String, Object> arguments,
                           String resultBinding,
                           String outputType) implements PlanNode {

    public DelegateNode {
        requireName(agent, "agent");
        requireName(skill, "skill");
        Objects.requireNonNull(arguments, "arguments");
        arguments = Map.copyOf(new LinkedHashMap<>(arguments));
        if (outputType != null && outputType.isBlank()) {
            outputType = null;
        }
    }

    /** Delegate with no typed output. */
    public DelegateNode(String agent, String skill, Map<String, Object> arguments, String resultBinding) {
        this(agent, skill, arguments, resultBinding, null);
    }

    /** The name verifiers and policies use for this delegate: {@code agent.skill}. */
    public String toolName() {
        return agent + "." + skill;
    }

    /** Whether this delegate binds its output for downstream steps. */
    public boolean hasResultBinding() {
        return resultBinding != null && !resultBinding.isBlank();
    }

    private static void requireName(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        if (value.indexOf('.') >= 0) {
            throw new IllegalArgumentException(field + " '" + value + "' must not contain '.'");
        }
    }
}
