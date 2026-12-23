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

import org.atmosphere.verifier.ast.ConditionalNode;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.SymRef;
import org.atmosphere.verifier.ast.SymRefPath;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;
import org.atmosphere.verifier.policy.Condition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Runs a verified {@link Workflow} step-by-step. Resolves
 * {@link SymRef} arguments against the run environment of bound results
 * and dispatches each step's tool call through a pluggable
 * {@link ToolDispatcher}.
 *
 * <p><strong>Scope</strong> — synchronous, single-threaded execution
 * with deep SymRef resolution (top-level and nested values inside
 * {@code Map} / {@code List}). Async dispatch is additive via a sibling
 * {@code runAsync()} method that submits to a caller-supplied executor
 * without changing this class's signature (correctness invariant #7 —
 * mode parity).</p>
 *
 * <p>A {@link SymRef} that is a path ({@code @risk.score}, see
 * {@link SymRefPath}) reads into the bound value, parsing it first when it is
 * JSON text.</p>
 *
 * <p><strong>Fleet-only kinds</strong> — {@link DelegateNode},
 * {@link FanOutNode} and {@link HumanGateNode} run through
 * {@code AgentFleet.execute} in {@code atmosphere-coordinator}. This executor
 * refuses a plan that holds one, in any arm, with a
 * {@link WorkflowExecutionException} before it dispatches anything, so a
 * plan is never half-run.</p>
 *
 * <p><strong>Ownership</strong> (correctness invariant #1) — the
 * executor never closes the {@link ToolDispatcher} it was given;
 * lifecycle is the caller's.</p>
 *
 * <p><strong>Terminal-path completeness</strong> (correctness invariant
 * #2) — every exit path leaves a defined env state:</p>
 * <ul>
 *   <li>Success → returns the full env.</li>
 *   <li>Tool failure → throws {@link WorkflowExecutionException} whose
 *       {@code partialEnv()} contains every binding produced before the
 *       failing step.</li>
 *   <li>Unresolved SymRef → throws {@link UnresolvedSymRefException}
 *       (typed; never NPE).</li>
 * </ul>
 */
public final class WorkflowExecutor {

    private static final Logger logger = LoggerFactory.getLogger(WorkflowExecutor.class);

    private final ToolDispatcher dispatcher;

    public WorkflowExecutor(ToolDispatcher dispatcher) {
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    }

    /**
     * Execute {@code workflow}. Returns an immutable snapshot of the
     * environment containing every binding produced by every successful
     * step.
     *
     * @param workflow   the verified plan to run.
     * @param initialEnv pre-populated bindings (e.g. user input). May be
     *                   empty; never null. Defensive copy is taken. The
     *                   caller's input is bound under
     *                   {@value Workflow#INPUT_BINDING}; when it holds no
     *                   such entry an empty map is bound there, since the
     *                   verifier holds {@code input} always in scope.
     * @return immutable map of all bindings produced (initial, the
     *         {@value Workflow#INPUT_BINDING} binding, and per-step).
     * @throws WorkflowExecutionException on tool failure; carries the
     *         partial env up to the failing step.
     * @throws UnresolvedSymRefException  when a SymRef cannot be resolved:
     *         a field of the caller's input it did not give, or a path into
     *         a result that does not hold it.
     */
    public Map<String, Object> run(Workflow workflow, Map<String, Object> initialEnv) {
        Objects.requireNonNull(workflow, "workflow");
        Objects.requireNonNull(initialEnv, "initialEnv");

        Map<String, Object> env = new LinkedHashMap<>(initialEnv);
        // The verifier holds `input` always in scope: bind it, so a plan
        // reading a field of it the caller did not give fails as an
        // unresolved reference.
        env.putIfAbsent(Workflow.INPUT_BINDING, Map.of());
        refuseFleetOnlySteps(workflow.steps(), env);
        executeSteps(workflow.steps(), env);
        return Map.copyOf(env);
    }

    private void executeSteps(List<WorkflowStep> steps, Map<String, Object> env) {
        for (int i = 0; i < steps.size(); i++) {
            executeStep(steps.get(i), i, env);
        }
    }

    private void executeStep(WorkflowStep step, int index, Map<String, Object> env) {
        switch (step.node()) {
            case ToolCallNode call -> executeToolCall(call, step.label(), index, env);
            case ConditionalNode cond -> executeConditional(cond, step.label(), index, env);
            case DelegateNode delegate -> throw fleetOnly(step, "delegate", delegate.resultBinding(), index, env);
            case FanOutNode fanOut -> throw fleetOnly(step, "fan-out", fanOut.resultBinding(), index, env);
            case HumanGateNode gate -> throw fleetOnly(step, "human gate", null, index, env);
        }
    }

    /**
     * Refuse the plan up front when any step, in any arm, is fleet-only, so
     * no tool runs for a plan this executor cannot finish.
     */
    private void refuseFleetOnlySteps(List<WorkflowStep> steps, Map<String, Object> env) {
        for (int i = 0; i < steps.size(); i++) {
            WorkflowStep step = steps.get(i);
            switch (step.node()) {
                case ToolCallNode call -> {
                    // Runs here.
                }
                case ConditionalNode cond -> {
                    refuseFleetOnlySteps(cond.thenSteps(), env);
                    refuseFleetOnlySteps(cond.elseSteps(), env);
                }
                case DelegateNode delegate -> throw fleetOnly(step, "delegate", delegate.resultBinding(), i, env);
                case FanOutNode fanOut -> throw fleetOnly(step, "fan-out", fanOut.resultBinding(), i, env);
                case HumanGateNode gate -> throw fleetOnly(step, "human gate", null, i, env);
            }
        }
    }

    private static WorkflowExecutionException fleetOnly(WorkflowStep step,
                                                        String kind,
                                                        String binding,
                                                        int index,
                                                        Map<String, Object> env) {
        return new WorkflowExecutionException(
                "Workflow refused at step " + index + " ('" + step.label() + "') — a "
                        + kind + " step runs only through AgentFleet.execute "
                        + "(atmosphere-coordinator); WorkflowExecutor runs tool calls "
                        + "and conditionals",
                env,
                binding,
                step.label(),
                index,
                null);
    }

    private void executeConditional(ConditionalNode cond,
                                    String stepLabel,
                                    int stepIndex,
                                    Map<String, Object> env) {
        boolean taken;
        try {
            taken = Condition.parse(cond.predicate()).evaluate(env);
        } catch (RuntimeException ex) {
            // A predicate that references an unbound variable (or is
            // malformed) is a verifier-contract breach; surface it as a
            // typed terminal path carrying the env produced so far rather
            // than a bare NPE (Correctness Invariant #2).
            throw new WorkflowExecutionException(
                    "Workflow aborted at step " + stepIndex + " ('" + stepLabel
                            + "') — conditional predicate '" + cond.predicate()
                            + "' could not be evaluated: " + ex.getMessage(),
                    env,
                    null,
                    stepLabel,
                    stepIndex,
                    ex);
        }
        executeSteps(taken ? cond.thenSteps() : cond.elseSteps(), env);
    }

    private void executeToolCall(ToolCallNode call,
                                 String stepLabel,
                                 int stepIndex,
                                 Map<String, Object> env) {
        Map<String, Object> resolved = resolveArguments(call, stepIndex, env);
        String result;
        try {
            result = dispatcher.dispatch(call.toolName(), resolved);
        } catch (RuntimeException ex) {
            // Snapshot env BEFORE this step's binding lands so the
            // caller can audit which bindings successfully landed.
            throw new WorkflowExecutionException(
                    "Workflow aborted at step " + stepIndex
                            + " ('" + stepLabel + "') — tool '"
                            + call.toolName() + "' failed: " + ex.getMessage(),
                    env,
                    call.resultBinding(),
                    stepLabel,
                    stepIndex,
                    ex);
        }
        if (call.hasResultBinding()) {
            env.put(call.resultBinding(), result);
        } else if (logger.isTraceEnabled()) {
            logger.trace("Step {} ('{}') discarded result from '{}' (no binding)",
                    stepIndex, stepLabel, call.toolName());
        }
    }

    /**
     * Resolve {@link SymRef} values in the argument map against
     * {@code env}, descending into nested {@link Map} and {@link List}
     * values. Mirrors the Python reference implementation's
     * {@code _normalize_refs} traversal: every SymRef encountered at any
     * depth is replaced with its bound value, while non-SymRef leaves
     * pass through unchanged.
     */
    private Map<String, Object> resolveArguments(ToolCallNode call,
                                                 int stepIndex,
                                                 Map<String, Object> env) {
        Map<String, Object> resolved = new LinkedHashMap<>(call.arguments().size());
        for (var entry : call.arguments().entrySet()) {
            resolved.put(entry.getKey(), resolveValue(entry.getValue(), stepIndex, env));
        }
        return resolved;
    }

    private Object resolveValue(Object value, int stepIndex, Map<String, Object> env) {
        if (value instanceof SymRef ref) {
            if (env.containsKey(ref.ref())) {
                return env.get(ref.ref());
            }
            if (SymRefPath.hasTail(ref.ref())) {
                return SymRefPath.resolve(env, ref.ref())
                        .orElseThrow(() -> new UnresolvedSymRefException(ref.ref(), stepIndex));
            }
            throw new UnresolvedSymRefException(ref.ref(), stepIndex);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>(map.size());
            for (var e : map.entrySet()) {
                out.put(String.valueOf(e.getKey()), resolveValue(e.getValue(), stepIndex, env));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object element : list) {
                out.add(resolveValue(element, stepIndex, env));
            }
            return out;
        }
        return value;
    }
}
