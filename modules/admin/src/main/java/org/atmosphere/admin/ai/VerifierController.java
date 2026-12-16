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
package org.atmosphere.admin.ai;

import org.atmosphere.verifier.PlanAndVerify;
import org.atmosphere.verifier.ast.ConditionalNode;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.SymRef;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;
import org.atmosphere.verifier.policy.NumericInvariant;
import org.atmosphere.verifier.policy.Policy;
import org.atmosphere.verifier.spi.PlanVerifier;
import org.atmosphere.verifier.spi.SmtChecker;
import org.atmosphere.verifier.spi.VerificationResult;
import org.atmosphere.verifier.spi.Violation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin-plane controller backing the Atmosphere Console's
 * <em>Validation</em> tab. Surfaces the Meijer-style plan-and-verify stack so
 * operators can answer, from the console, "what does this deployment's
 * verifier chain refuse, and why?".
 *
 * <p>All three endpoints report runtime-confirmed state only (Correctness
 * Invariant #5, Runtime Truth): the verifier list is the chain
 * {@link PlanAndVerify} actually runs (ServiceLoader-discovered, priority
 * ordered), the SMT solver name is the one {@link SmtChecker#resolve()}
 * resolved at boot (never classpath presence), and {@link #check(String)}
 * runs the real chain over the real planner — no fixture verdicts.</p>
 *
 * <p>{@code summary}, {@code examples} and {@code dryCheck} are read-only:
 * {@code dryCheck} plans and verifies a goal and reports what the chain
 * would refuse, but never executes. {@code check} additionally executes the
 * plan when it passes every verifier; the Spring Boot starter gates that
 * endpoint through the admin write guard because an application can wire this
 * controller against mutating tools (Correctness Invariant #6).</p>
 */
public final class VerifierController {

    private static final Logger logger = LoggerFactory.getLogger(VerifierController.class);

    private final PlanAndVerify planAndVerify;
    private final VerifierExampleSource exampleSource;

    public VerifierController(PlanAndVerify planAndVerify, VerifierExampleSource exampleSource) {
        this.planAndVerify = planAndVerify;
        this.exampleSource = exampleSource;
    }

    /**
     * Describe the active verifier chain and policy: the ordered verifier
     * names, the resolved SMT solver, and the declarative policy (allowlist,
     * taint rules, numeric invariants). Drives the tab's static panels.
     */
    public Map<String, Object> summary() {
        var out = new LinkedHashMap<String, Object>();

        var verifiers = new ArrayList<Map<String, Object>>();
        for (PlanVerifier v : planAndVerify.verifiers()) {
            var e = new LinkedHashMap<String, Object>();
            e.put("name", v.name());
            e.put("priority", v.priority());
            verifiers.add(e);
        }
        out.put("verifiers", verifiers);
        out.put("smtSolver", SmtChecker.resolve().name());
        out.put("policy", renderPolicy(planAndVerify.policy()));
        out.put("hasExamples", exampleSource != null && !exampleSource.examples().isEmpty());
        return out;
    }

    /**
     * The app-supplied example goals, or an empty list when no
     * {@link VerifierExampleSource} is wired.
     */
    public List<Map<String, Object>> examples() {
        if (exampleSource == null) {
            return List.of();
        }
        var out = new ArrayList<Map<String, Object>>();
        for (VerifierExampleSource.Example ex : exampleSource.examples()) {
            var e = new LinkedHashMap<String, Object>();
            e.put("id", ex.id());
            e.put("label", ex.label());
            e.put("goal", ex.goal());
            e.put("description", ex.description());
            out.add(e);
        }
        return out;
    }

    /**
     * Plan {@code goal}, run every verifier over the resulting AST, and —
     * only when the whole chain passes — execute it. Returns the plan AST,
     * a per-verifier pass/fail breakdown, the merged violations, and (on
     * success) the executed environment.
     *
     * <p>This is the <em>mutating</em> path: a clean plan runs its tools.
     * For a side-effect-free "what would the chain refuse?" inspection that
     * never executes, use {@link #dryCheck(String)}.</p>
     */
    public Map<String, Object> check(String goal) {
        var out = new LinkedHashMap<String, Object>();
        out.put("goal", goal);
        Boolean ok = planAndCollect(goal, out);
        if (ok == null) {
            // Planning failed; status/error already recorded by planAndCollect.
            return out;
        }
        if (ok) {
            try {
                out.put("env", planAndVerify.run(goal, Map.of()));
                out.put("status", "executed");
            } catch (RuntimeException e) {
                // A verifier passed but execution threw — report honestly
                // rather than claim success (Correctness Invariant #2).
                logger.debug("Execution failed after a clean verify for goal '{}'", goal, e);
                out.put("status", "error");
                out.put("error", e.getMessage());
            }
        } else {
            out.put("status", "refused");
        }
        return out;
    }

    /**
     * Plan {@code goal} and run every verifier over the resulting AST
     * <em>without ever executing it</em>. Returns the same plan AST,
     * per-verifier pass/fail breakdown, and merged violations as
     * {@link #check(String)}, but the status is {@code "verified"} (the chain
     * passed) or {@code "refused"} (a verifier rejected the plan) — never
     * {@code "executed"} — and the response carries no {@code env}.
     *
     * <p>Because it has no side effects, this is the path safe to expose on
     * read-only surfaces such as the {@code atmosphere_verifier_check} MCP
     * tool: an operator agent can ask "what would the Guardians refuse about
     * this goal?" without any tool firing. The mutating {@link #check(String)}
     * stays behind the admin write gate (Correctness Invariant #6).</p>
     */
    public Map<String, Object> dryCheck(String goal) {
        var out = new LinkedHashMap<String, Object>();
        out.put("goal", goal);
        Boolean ok = planAndCollect(goal, out);
        if (ok == null) {
            return out;
        }
        out.put("status", ok ? "verified" : "refused");
        return out;
    }

    /**
     * Shared plan-and-verify core for {@link #check(String)} and
     * {@link #dryCheck(String)}. Plans {@code goal}, renders the AST into
     * {@code out}, runs every verifier and records the per-verifier verdicts
     * plus merged violations. Returns {@code TRUE} when the whole chain
     * passes, {@code FALSE} when any verifier refuses, or {@code null} when
     * planning itself failed (in which case {@code out} already carries
     * {@code status=error}). Never executes the plan.
     */
    private Boolean planAndCollect(String goal, Map<String, Object> out) {
        Workflow workflow;
        try {
            workflow = planAndVerify.plan(goal);
        } catch (RuntimeException e) {
            // Planning itself failed (e.g. the planner emitted malformed
            // JSON). Surface it as a refusal rather than a 500 so the caller
            // can render it (Correctness Invariant #4, Boundary Safety).
            logger.debug("Planning failed for goal '{}'", goal, e);
            out.put("status", "error");
            out.put("error", e.getMessage());
            return null;
        }

        out.put("plan", renderWorkflow(workflow));

        var policy = planAndVerify.policy();
        var registry = planAndVerify.registry();
        var perVerifier = new ArrayList<Map<String, Object>>();
        var allViolations = new ArrayList<Violation>();
        boolean ok = true;
        for (PlanVerifier v : planAndVerify.verifiers()) {
            VerificationResult r = v.verify(workflow, policy, registry);
            var e = new LinkedHashMap<String, Object>();
            e.put("name", v.name());
            e.put("ok", r.isOk());
            e.put("violations", renderViolations(r.violations()));
            perVerifier.add(e);
            if (!r.isOk()) {
                ok = false;
                allViolations.addAll(r.violations());
            }
        }
        out.put("verifiers", perVerifier);
        out.put("violations", renderViolations(allViolations));
        return ok;
    }

    // ── rendering helpers ──────────────────────────────────────────────

    private Map<String, Object> renderPolicy(Policy policy) {
        var out = new LinkedHashMap<String, Object>();
        out.put("name", policy.name());
        out.put("controlFlow", policy.controlFlow().name());
        out.put("allowedTools", new ArrayList<>(policy.allowedTools()));
        out.put("taintRuleCount", policy.taintRules().size());
        out.put("automatonCount", policy.automata().size());
        var invariants = new ArrayList<String>();
        for (NumericInvariant inv : policy.numericInvariants()) {
            invariants.add(inv.toolName() + "." + inv.argName()
                    + " " + inv.op() + " " + describeBound(inv.bound()));
        }
        out.put("numericInvariants", invariants);
        return out;
    }

    private String describeBound(NumericInvariant.Bound bound) {
        return switch (bound) {
            case NumericInvariant.LiteralBound lit -> Long.toString(lit.value());
            case NumericInvariant.RefBound ref -> "ref(" + ref.ref() + ")";
        };
    }

    /**
     * Render a plan for the Console. Every step carries {@code label} and
     * {@code kind} ({@code tool}, {@code delegate}, {@code fanOut},
     * {@code gate} or {@code conditional}); calls keep the {@code tool},
     * {@code arguments} and {@code binding} fields the Console reads (a
     * delegate's {@code tool} is {@code agent.skill}). Symbolic references
     * render as {@code "@ref"} at any depth, and a literal string starting
     * with {@code @} as {@code "@@..."}, so the two never read alike. A
     * gate's timeout renders as {@code timeoutMillis} and a fan-out's
     * deadline as {@code deadlineMillis}, in milliseconds.
     */
    static Map<String, Object> renderWorkflow(Workflow workflow) {
        var out = new LinkedHashMap<String, Object>();
        out.put("goal", workflow.goal());
        out.put("steps", renderSteps(workflow.steps()));
        return out;
    }

    private static List<Map<String, Object>> renderSteps(List<WorkflowStep> steps) {
        var rendered = new ArrayList<Map<String, Object>>(steps.size());
        for (WorkflowStep step : steps) {
            var s = new LinkedHashMap<String, Object>();
            s.put("label", step.label());
            switch (step.node()) {
                case ToolCallNode call -> {
                    s.put("kind", "tool");
                    s.put("tool", call.toolName());
                    s.put("arguments", renderArguments(call.arguments()));
                    if (call.hasResultBinding()) {
                        s.put("binding", call.resultBinding());
                    }
                }
                case DelegateNode delegate -> {
                    s.put("kind", "delegate");
                    renderDelegate(delegate, s);
                }
                case FanOutNode fanOut -> {
                    s.put("kind", "fanOut");
                    var branches = new ArrayList<Map<String, Object>>(fanOut.branches().size());
                    for (DelegateNode branch : fanOut.branches()) {
                        var b = new LinkedHashMap<String, Object>();
                        renderDelegate(branch, b);
                        branches.add(b);
                    }
                    s.put("branches", branches);
                    s.put("gather", renderRule(fanOut.rule()));
                    s.put("binding", fanOut.resultBinding());
                }
                case HumanGateNode gate -> {
                    s.put("kind", "gate");
                    s.put("prompt", gate.prompt());
                    if (gate.timeout() != null) {
                        s.put("timeoutMillis", gate.timeout().toMillis());
                    }
                    s.put("reviewers", gate.reviewers());
                }
                case ConditionalNode cond -> {
                    s.put("kind", "conditional");
                    s.put("predicate", cond.predicate());
                    s.put("then", renderSteps(cond.thenSteps()));
                    s.put("else", renderSteps(cond.elseSteps()));
                }
            }
            rendered.add(s);
        }
        return rendered;
    }

    private static void renderDelegate(DelegateNode delegate, Map<String, Object> out) {
        out.put("tool", delegate.toolName());
        out.put("agent", delegate.agent());
        out.put("skill", delegate.skill());
        out.put("arguments", renderArguments(delegate.arguments()));
        if (delegate.hasResultBinding()) {
            out.put("binding", delegate.resultBinding());
        }
        if (delegate.outputType() != null) {
            out.put("outputType", delegate.outputType());
        }
    }

    private static Map<String, Object> renderRule(FanOutNode.Rule rule) {
        var out = new LinkedHashMap<String, Object>();
        switch (rule) {
            case FanOutNode.Rule.All all -> out.put("kind", "all");
            case FanOutNode.Rule.FirstSuccess first -> out.put("kind", "first");
            case FanOutNode.Rule.FirstWhere firstWhere -> {
                out.put("kind", "firstWhere");
                out.put("condition", firstWhere.condition());
            }
            case FanOutNode.Rule.AtLeast atLeast -> {
                out.put("kind", "atLeast");
                out.put("n", atLeast.n());
            }
        }
        if (rule.deadline() != null) {
            out.put("deadlineMillis", rule.deadline().toMillis());
        }
        return out;
    }

    private static Map<String, Object> renderArguments(Map<String, Object> arguments) {
        var args = new LinkedHashMap<String, Object>();
        for (var entry : arguments.entrySet()) {
            args.put(entry.getKey(), renderArg(entry.getValue()));
        }
        return args;
    }

    private static Object renderArg(Object value) {
        if (value instanceof SymRef ref) {
            return "@" + ref.ref();
        }
        if (value instanceof String text && text.startsWith("@")) {
            // A literal that would read as a reference is escaped, as the
            // plan's JSON wire format escapes it.
            return "@" + text;
        }
        if (value instanceof Map<?, ?> map) {
            var out = new LinkedHashMap<String, Object>();
            for (var entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), renderArg(entry.getValue()));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            var out = new ArrayList<Object>(list.size());
            for (Object element : list) {
                out.add(renderArg(element));
            }
            return out;
        }
        return value;
    }

    private List<Map<String, Object>> renderViolations(List<Violation> violations) {
        var out = new ArrayList<Map<String, Object>>(violations.size());
        for (Violation v : violations) {
            var m = new LinkedHashMap<String, Object>();
            m.put("category", v.category());
            m.put("message", v.message());
            if (v.astPath() != null) {
                m.put("path", v.astPath());
            }
            out.add(m);
        }
        return out;
    }
}
