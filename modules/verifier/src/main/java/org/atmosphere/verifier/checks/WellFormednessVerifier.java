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
import org.atmosphere.verifier.ast.ConditionalNode;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.SymRefPath;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;
import org.atmosphere.verifier.policy.Condition;
import org.atmosphere.verifier.policy.Policy;
import org.atmosphere.verifier.spi.PlanVerifier;
import org.atmosphere.verifier.spi.VerificationResult;
import org.atmosphere.verifier.spi.Violation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Asserts every {@link org.atmosphere.verifier.ast.SymRef} in the workflow
 * — at any argument depth — points at a binding produced by an earlier
 * step, and that every conditional predicate references only bound
 * variables. Forward references and dangling refs both fail with a
 * {@code "well-formed"} violation, keyed to the offending node's AST path.
 *
 * <p>This is the contract the {@link org.atmosphere.verifier.execute.WorkflowExecutor}
 * relies on — well-formed plans never trigger
 * {@link org.atmosphere.verifier.execute.UnresolvedSymRefException} at
 * runtime.</p>
 *
 * <h3>Paths and the caller's input</h3>
 * <p>A reference may be a path ({@link SymRefPath}); scope is checked on its
 * head, so {@code @risk.score} needs an earlier {@code risk} binding. The
 * head {@value Workflow#INPUT_BINDING} names the caller's input and is
 * always in scope. A binding name must be a plain name: no step may bind
 * {@value Workflow#INPUT_BINDING} or a name holding {@code .} or {@code [},
 * so the verifier and the executor always agree on what a path reads.</p>
 *
 * <h3>Conditional scoping</h3>
 * <p>A {@link ConditionalNode}'s predicate is checked against the scope at
 * the branch point. Each arm is then verified in its own copy of that
 * scope, so a binding produced inside one arm is not visible in the other.
 * Only bindings produced on <em>both</em> arms survive past the conditional
 * — anything bound on a single path could be undefined at run time
 * depending on which arm the predicate selects.</p>
 *
 * <h3>Delegates, fan-outs and gates</h3>
 * <p>A {@link DelegateNode} is checked like a tool call. Every branch of a
 * {@link FanOutNode} is checked against the scope in force before the
 * fan-out; branch bindings do not enter scope, only the fan-out's own
 * binding does, and a dotted read of it ({@code @research.market}) must name
 * one of its branch keys: a key no branch binds is a violation. A {@code firstWhere} rule's condition may read only a
 * branch outcome's names
 * ({@link FanOutNode.Rule.FirstWhere#OUTCOME_NAMES}). A
 * {@link HumanGateNode} binds nothing.</p>
 *
 * <p>Priority 20 — runs after the allowlist check so dangling refs are
 * only reported on otherwise-permitted plans.</p>
 */
public final class WellFormednessVerifier implements PlanVerifier {

    static final String CATEGORY = "well-formed";

    @Override
    public String name() {
        return "well-formed";
    }

    @Override
    public int priority() {
        return 20;
    }

    @Override
    public VerificationResult verify(Workflow workflow, Policy policy, ToolRegistry registry) {
        List<Violation> violations = new ArrayList<>();
        verifySteps(workflow.steps(), new Scope(new HashSet<>(), new HashMap<>()), "steps", violations);
        return VerificationResult.of(violations);
    }

    /**
     * The bindings in scope at a point of the plan, and for each one a
     * fan-out bound, the keys of its branches.
     */
    private record Scope(Set<String> names, Map<String, Set<String>> fanOutKeys) {

        Scope copy() {
            return new Scope(new HashSet<>(names), new HashMap<>(fanOutKeys));
        }

        /**
         * What is guaranteed after a conditional: the bindings both arms
         * produce, and for a fan-out binding both arms produce, the keys of
         * either arm (a binding one arm leaves to something other than a
         * fan-out has no known keys).
         */
        static Scope merge(Scope then, Scope otherwise) {
            var names = new HashSet<>(then.names);
            names.retainAll(otherwise.names);
            var keys = new HashMap<String, Set<String>>();
            for (String name : names) {
                var a = then.fanOutKeys.get(name);
                var b = otherwise.fanOutKeys.get(name);
                if (a != null && b != null) {
                    var union = new HashSet<>(a);
                    union.addAll(b);
                    keys.put(name, union);
                }
            }
            return new Scope(names, keys);
        }
    }

    /**
     * Verify a step list, returning the scope guaranteed after it runs.
     */
    private Scope verifySteps(List<WorkflowStep> steps,
                              Scope scopeIn,
                              String prefix,
                              List<Violation> out) {
        Scope scope = scopeIn.copy();
        for (int i = 0; i < steps.size(); i++) {
            WorkflowStep step = steps.get(i);
            String stepPath = prefix + "[" + i + "]";
            switch (step.node()) {
                case ToolCallNode call -> {
                    checkRefsInScope(call.arguments(), stepPath, scope, out);
                    if (call.hasResultBinding()) {
                        bind(call.resultBinding(), null, stepPath, scope, out);
                    }
                }
                case DelegateNode delegate -> {
                    checkRefsInScope(delegate.arguments(), stepPath, scope, out);
                    if (delegate.hasResultBinding()) {
                        bind(delegate.resultBinding(), null, stepPath, scope, out);
                    }
                }
                case FanOutNode fanOut -> {
                    checkGatherRule(fanOut.rule(), stepPath, out);
                    var keys = new HashSet<String>();
                    for (int j = 0; j < fanOut.branches().size(); j++) {
                        DelegateNode branch = fanOut.branches().get(j);
                        String branchPath = PlanWalk.branchPath(stepPath, j);
                        checkRefsInScope(branch.arguments(), branchPath, scope, out);
                        // A branch binding is the branch key: it never
                        // enters scope, but it obeys the binding-name rules.
                        checkBindingName(branch.resultBinding(), branchPath, out);
                        keys.add(branch.resultBinding());
                    }
                    bind(fanOut.resultBinding(), keys, stepPath, scope, out);
                }
                case ConditionalNode cond -> {
                    checkPredicateInScope(cond, stepPath, scope, out);
                    Scope thenOut = verifySteps(
                            cond.thenSteps(), scope, stepPath + ".then", out);
                    Scope elseOut = verifySteps(
                            cond.elseSteps(), scope, stepPath + ".otherwise", out);
                    // Only bindings produced on both arms are guaranteed past
                    // the branch; the predicate decides which arm runs.
                    scope = Scope.merge(thenOut, elseOut);
                }
                case HumanGateNode gate -> {
                    // A gate binds nothing and reads no binding.
                }
            }
        }
        return scope;
    }

    /** Bind {@code binding}; {@code keys} are its branch keys when a fan-out binds it, else {@code null}. */
    private void bind(String binding, Set<String> keys, String stepPath, Scope scope, List<Violation> out) {
        if (checkBindingName(binding, stepPath, out)) {
            scope.names().add(binding);
            if (keys != null) {
                scope.fanOutKeys().put(binding, keys);
            } else {
                scope.fanOutKeys().remove(binding);
            }
        }
    }

    private boolean checkBindingName(String binding, String stepPath, List<Violation> out) {
        if (Workflow.INPUT_BINDING.equals(binding)) {
            out.add(new Violation(
                    CATEGORY,
                    "Binding '" + binding + "' at " + stepPath
                            + " is reserved for the caller's input",
                    stepPath + ".resultBinding"));
            return false;
        }
        if (binding.indexOf('.') >= 0 || binding.indexOf('[') >= 0) {
            out.add(new Violation(
                    CATEGORY,
                    "Binding '" + binding + "' at " + stepPath
                            + " must be a plain name (no '.' or '[')",
                    stepPath + ".resultBinding"));
            return false;
        }
        return true;
    }

    private static boolean inScope(String name, Scope scope) {
        String head = SymRefPath.head(name);
        return Workflow.INPUT_BINDING.equals(head) || scope.names().contains(head);
    }

    /**
     * Why {@code name}, a well-formed path in scope, reads no branch of the
     * fan-out its head is bound to; {@code null} when it does, or when its
     * head is not a fan-out's binding or is read whole.
     */
    private static String fanOutKeyProblem(String name, Scope scope) {
        String head = SymRefPath.head(name);
        Set<String> keys = scope.fanOutKeys().get(head);
        if (keys == null || !SymRefPath.hasTail(name)) {
            return null;
        }
        String tail = name.substring(head.length());
        if (tail.charAt(0) == '.') {
            int end = 1;
            while (end < tail.length() && tail.charAt(end) != '.' && tail.charAt(end) != '[') {
                end++;
            }
            if (keys.contains(tail.substring(1, end))) {
                return null;
            }
        }
        return "reads '" + name + "', but the fan-out bound to '" + head + "' binds only the branch keys "
                + new TreeSet<>(keys);
    }

    private void checkRefsInScope(Map<String, Object> arguments,
                                  String stepPath,
                                  Scope scope,
                                  List<Violation> out) {
        for (var entry : arguments.entrySet()) {
            String basePath = stepPath + ".arguments." + entry.getKey();
            SymRefs.forEach(entry.getValue(), basePath, (ref, path) -> {
                if (!SymRefPath.isWellFormed(ref.ref())) {
                    out.add(new Violation(
                            CATEGORY,
                            "SymRef '" + ref.ref() + "' at " + stepPath
                                    + " is not a well-formed path (head(.name | [index])*)",
                            path));
                } else if (!inScope(ref.ref(), scope)) {
                    out.add(new Violation(
                            CATEGORY,
                            "SymRef '" + ref.ref() + "' is not in scope at "
                                    + stepPath + " (only "
                                    + (scope.names().isEmpty() ? "no" : scope.names())
                                    + " bindings are bound earlier)",
                            path));
                } else {
                    String problem = fanOutKeyProblem(ref.ref(), scope);
                    if (problem != null) {
                        out.add(new Violation(CATEGORY, "SymRef at " + stepPath + " " + problem, path));
                    }
                }
            });
        }
    }

    private void checkPredicateInScope(ConditionalNode cond,
                                       String stepPath,
                                       Scope scope,
                                       List<Violation> out) {
        Set<String> names;
        try {
            names = Condition.parse(cond.predicate()).referencedNames();
        } catch (IllegalArgumentException ex) {
            out.add(new Violation(
                    CATEGORY,
                    "Malformed conditional predicate at " + stepPath + ": "
                            + ex.getMessage(),
                    stepPath + ".predicate"));
            return;
        }
        for (String n : names) {
            if (!SymRefPath.isWellFormed(n)) {
                out.add(new Violation(
                        CATEGORY,
                        "Predicate variable '" + n + "' at " + stepPath
                                + " is not a well-formed path (head(.name | [index])*)",
                        stepPath + ".predicate"));
            } else if (!inScope(n, scope)) {
                out.add(new Violation(
                        CATEGORY,
                        "Predicate variable '" + n + "' is not in scope at "
                                + stepPath + " (only "
                                + (scope.names().isEmpty() ? "no" : scope.names())
                                + " bindings are bound earlier)",
                        stepPath + ".predicate"));
            } else {
                String problem = fanOutKeyProblem(n, scope);
                if (problem != null) {
                    out.add(new Violation(CATEGORY, "Predicate at " + stepPath + " " + problem,
                            stepPath + ".predicate"));
                }
            }
        }
    }

    private void checkGatherRule(FanOutNode.Rule rule, String stepPath, List<Violation> out) {
        if (!(rule instanceof FanOutNode.Rule.FirstWhere firstWhere)) {
            return;
        }
        // The constructor already parsed the condition.
        for (String n : Condition.parse(firstWhere.condition()).referencedNames()) {
            if (!SymRefPath.isWellFormed(n)
                    || !FanOutNode.Rule.FirstWhere.OUTCOME_NAMES.contains(SymRefPath.head(n))) {
                out.add(new Violation(
                        CATEGORY,
                        "firstWhere condition '" + firstWhere.condition() + "' at " + stepPath
                                + " reads '" + n + "'; it may read only "
                                + FanOutNode.Rule.FirstWhere.OUTCOME_NAMES
                                + " of a branch outcome",
                        stepPath + ".rule.condition"));
            }
        }
    }
}
