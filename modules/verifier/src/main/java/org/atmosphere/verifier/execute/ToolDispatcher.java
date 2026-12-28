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
package org.atmosphere.verifier.execute;

import java.util.Map;

/**
 * Pluggable strategy for dispatching a single tool call after SymRef
 * resolution. The default implementation
 * ({@link RegistryToolDispatcher}) runs the registry's tool through the
 * gates a tool call passes outside a model's turn;
 * {@link GatedToolDispatcher} wraps any dispatcher with an
 * {@link ApprovalGate} so each call clears human-in-the-loop approval
 * before it fires. The two are drop-in interchangeable.
 *
 * <p>Returns the tool's result as a String — matching the JSON-string
 * return convention of {@link org.atmosphere.ai.tool.ToolResult#result()}.
 * Failures must be raised as exceptions; the executor wraps them in a
 * {@link WorkflowExecutionException} that carries the partial environment.
 * </p>
 */
@FunctionalInterface
public interface ToolDispatcher {

    /**
     * Invoke a tool with already-resolved arguments.
     *
     * @param toolName the tool name; matches a registered
     *                 {@link org.atmosphere.ai.tool.ToolDefinition}.
     * @param args     argument map with all SymRefs already resolved to
     *                 their bound values.
     * @return the tool's result, conventionally a JSON string.
     * @throws RuntimeException if the tool fails; the executor wraps it.
     */
    String dispatch(String toolName, Map<String, Object> args);

    /**
     * Invoke a tool for which an {@link ApprovalGate} gave its approval:
     * {@link GatedToolDispatcher} calls this after its gate said yes. A
     * dispatcher that refuses tools needing an approval, as
     * {@link RegistryToolDispatcher} does, runs them here.
     *
     * <p>The default is {@link #dispatch}, which keeps the refusal: a
     * dispatcher that wraps another one (to log, to measure) must forward
     * this method to it, or a tool its gate approved is still refused.</p>
     *
     * @param toolName the tool name
     * @param args     the resolved arguments
     * @return the tool's result
     * @throws RuntimeException if the tool fails or is refused
     */
    default String dispatchApproved(String toolName, Map<String, Object> args) {
        return dispatch(toolName, args);
    }
}
