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

import org.atmosphere.verifier.ast.ConditionalNode;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.WorkflowStep;

import java.util.List;
import java.util.Map;

/**
 * Shared, order-insensitive traversal of every call in a step list: each
 * {@link ToolCallNode}, each {@link DelegateNode} and each branch of a
 * {@link FanOutNode}, descending into both arms of every
 * {@link ConditionalNode}. Used by the verifiers whose check is per-call and
 * independent of control flow (allowlist, capability); the scope- and
 * state-sensitive verifiers (well-formedness, taint, automaton) recurse
 * themselves so they can fork and merge branch context.
 *
 * <p>The {@code stepPath} handed to the visitor is the AST path of the
 * call (e.g. {@code "steps[1]"}, {@code "steps[1].then[0]"} or
 * {@code "steps[2].branches[0]"}), so callers append {@code ".toolName"} or
 * {@code ".arguments.<name>"} to point a {@code Violation} at the exact
 * offending node.</p>
 */
final class PlanWalk {

    /**
     * A call as the verifiers see it: a tool call, or a delegate named
     * {@code agent.skill}.
     *
     * @param toolName      the tool name, or {@code agent.skill} for a delegate.
     * @param arguments     the call's arguments.
     * @param resultBinding the binding, or {@code null}/blank when none.
     * @param delegate      whether the call delegates to a fleet agent.
     */
    record Call(String toolName, Map<String, Object> arguments, String resultBinding, boolean delegate) {

        static Call of(ToolCallNode call) {
            return new Call(call.toolName(), call.arguments(), call.resultBinding(), false);
        }

        static Call of(DelegateNode delegate) {
            return new Call(delegate.toolName(), delegate.arguments(), delegate.resultBinding(), true);
        }

        boolean hasResultBinding() {
            return resultBinding != null && !resultBinding.isBlank();
        }

        /** The path suffix naming the callee: {@code .toolName} or {@code .agent}. */
        String nameField() {
            return delegate ? ".agent" : ".toolName";
        }
    }

    @FunctionalInterface
    interface CallVisitor {
        void visit(Call call, String stepPath);
    }

    private PlanWalk() {
    }

    static void forEachCall(List<WorkflowStep> steps, CallVisitor visitor) {
        walk(steps, "steps", visitor);
    }

    /** AST path of branch {@code j} of the fan-out at {@code stepPath}. */
    static String branchPath(String stepPath, int j) {
        return stepPath + ".branches[" + j + "]";
    }

    private static void walk(List<WorkflowStep> steps, String prefix, CallVisitor visitor) {
        for (int i = 0; i < steps.size(); i++) {
            String stepPath = prefix + "[" + i + "]";
            switch (steps.get(i).node()) {
                case ToolCallNode call -> visitor.visit(Call.of(call), stepPath);
                case DelegateNode delegate -> visitor.visit(Call.of(delegate), stepPath);
                case FanOutNode fanOut -> {
                    for (int j = 0; j < fanOut.branches().size(); j++) {
                        visitor.visit(Call.of(fanOut.branches().get(j)), branchPath(stepPath, j));
                    }
                }
                case ConditionalNode cond -> {
                    walk(cond.thenSteps(), stepPath + ".then", visitor);
                    walk(cond.elseSteps(), stepPath + ".otherwise", visitor);
                }
                case HumanGateNode gate -> {
                    // A gate calls nothing.
                }
            }
        }
    }
}
