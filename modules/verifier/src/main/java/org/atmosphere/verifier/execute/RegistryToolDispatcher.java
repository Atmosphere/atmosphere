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

import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.tool.ToolDefinition;
import org.atmosphere.ai.tool.ToolExecutionHelper;
import org.atmosphere.ai.tool.ToolNotExecutedException;
import org.atmosphere.ai.tool.ToolRegistry;

import java.lang.reflect.InvocationTargetException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Default {@link ToolDispatcher}: looks the tool up in a {@link ToolRegistry}
 * and runs it through the gates a tool call passes outside a model's turn
 * ({@link ToolExecutionHelper#executeOutsideTurn(ToolDefinition, Map, boolean, List)}):
 * argument validation, {@code @Authorize}, the tool permission policy,
 * {@code @RequiresApproval} and the execution time limit. A refused or failed
 * call is raised as a {@link ToolDispatchException} so the executor can wrap
 * it with partial-environment context.
 *
 * <p>A plan has no caller to read roles from and no approver, so a tool that
 * requires a role or a permission is refused, and so is a tool that needs an
 * approval, unless a {@link GatedToolDispatcher} in front of this dispatcher
 * obtained the approval ({@link #dispatchApproved}). {@link GatedToolDispatcher}
 * is the sibling that inserts a human-in-the-loop {@link ApprovalGate} ahead of
 * dispatch; the two are interchangeable through this interface, so an
 * application picks its execution posture at wiring time.</p>
 *
 * <p>Governance policies admit a plan's tool calls only when they are given
 * to {@link #RegistryToolDispatcher(ToolRegistry, List)}: a dispatcher built
 * from a registry alone knows no application to read them from, and the
 * plan's own verifiers are then the only policy on a tool's name.</p>
 *
 * <p>A plan binds the result of a step as text. An argument bound that way is
 * passed as the number or boolean its parameter declares when the text reads
 * as one, and a number or boolean literal is passed as text to a parameter
 * that declares a string.</p>
 */
public final class RegistryToolDispatcher implements ToolDispatcher {

    private final ToolRegistry registry;
    private final List<GovernancePolicy> policies;

    public RegistryToolDispatcher(ToolRegistry registry) {
        this(registry, List.of());
    }

    /**
     * @param registry the tools a plan may call
     * @param policies the application's governance policies, which admit each
     *                 call before it runs; empty for none
     */
    public RegistryToolDispatcher(ToolRegistry registry, List<GovernancePolicy> policies) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.policies = List.copyOf(Objects.requireNonNull(policies, "policies"));
    }

    @Override
    public String dispatch(String toolName, Map<String, Object> args) {
        return run(toolName, args, false);
    }

    @Override
    public String dispatchApproved(String toolName, Map<String, Object> args) {
        return run(toolName, args, true);
    }

    private String run(String toolName, Map<String, Object> args, boolean approved) {
        var tool = registry.getTool(toolName)
                .orElseThrow(() -> new ToolDispatchException(toolName, "Unknown tool: " + toolName));
        try {
            var value = ToolExecutionHelper.executeOutsideTurn(tool, asDeclared(tool, args), approved, policies);
            return value != null ? value.toString() : "null";
        } catch (ToolNotExecutedException e) {
            throw new ToolDispatchException(toolName, e.getMessage());
        } catch (InvocationTargetException e) {
            var cause = e.getCause() != null ? e.getCause() : e;
            throw new ToolDispatchException(toolName, cause.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ToolDispatchException(toolName, "interrupted");
        } catch (Exception e) {
            throw new ToolDispatchException(toolName, e.getMessage());
        }
    }

    /**
     * The arguments with each scalar in the type its parameter declares, where
     * the value reads as one. Anything else is left for validation to refuse.
     */
    private static Map<String, Object> asDeclared(ToolDefinition tool, Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return Map.of();
        }
        var typed = new LinkedHashMap<String, Object>(args);
        for (var parameter : tool.parameters()) {
            var value = typed.get(parameter.name());
            if (value == null || parameter.type() == null) {
                continue;
            }
            typed.put(parameter.name(), switch (parameter.type()) {
                case "integer" -> value instanceof String text ? integer(text) : value;
                case "number" -> value instanceof String text ? number(text) : value;
                case "boolean" -> value instanceof String text ? bool(text) : value;
                case "string" -> value instanceof Number || value instanceof Boolean ? value.toString() : value;
                default -> value;
            });
        }
        return typed;
    }

    private static Object integer(String text) {
        try {
            var parsed = Long.parseLong(text.trim());
            return parsed >= Integer.MIN_VALUE && parsed <= Integer.MAX_VALUE ? (Object) (int) parsed : parsed;
        } catch (NumberFormatException e) {
            return text;
        }
    }

    private static Object number(String text) {
        var whole = integer(text);
        if (whole != text) {
            return whole;
        }
        try {
            var parsed = Double.parseDouble(text.trim());
            return Double.isFinite(parsed) ? (Object) parsed : text;
        } catch (NumberFormatException e) {
            return text;
        }
    }

    private static Object bool(String text) {
        var trimmed = text.trim();
        if (trimmed.equalsIgnoreCase("true")) {
            return Boolean.TRUE;
        }
        return trimmed.equalsIgnoreCase("false") ? Boolean.FALSE : text;
    }
}
