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
package org.atmosphere.coordinator.fleet;

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanQuestion;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.tool.DefaultToolRegistry;
import org.atmosphere.coordinator.journal.CoordinationEvent;
import org.atmosphere.coordinator.journal.CoordinationJournal;
import org.atmosphere.coordinator.plan.PlanOutcome;
import org.atmosphere.coordinator.plan.PlanSupport;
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
import org.atmosphere.verifier.policy.Policy;
import org.atmosphere.verifier.spi.PlanVerifier;
import org.atmosphere.verifier.spi.VerificationResult;
import org.atmosphere.verifier.spi.Violation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Runs a verified plan on a fleet: the body of {@link AgentFleet#execute}.
 * Internal: it is reached only through {@code execute}, on the fleet the
 * caller holds (the outermost decoration of a turn), so every dispatch goes
 * through that fleet's layers.
 */
final class FleetPlanExecutor {

    private static final Logger logger = LoggerFactory.getLogger(FleetPlanExecutor.class);

    /**
     * Most calls one run of a plan dispatches, each fan-out branch counting
     * as one: bounds the work an (LLM-written) plan can start.
     */
    static final int MAX_DISPATCHES = 256;

    static final String DELEGATE = "delegate";
    static final String FAN_OUT = "fan-out";
    static final String CONDITIONAL = "conditional";
    static final String HUMAN_GATE = "human-gate";

    /** The question keys a desk accepts. */
    private static final Pattern QUESTION_KEY = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    private FleetPlanExecutor() {
    }

    /**
     * The policy {@link AgentFleet#execute(Workflow, Map, StreamingSession)}
     * verifies against: every agent of {@code fleet} allowed ({@code agent.*}),
     * merged with the application's policy when it published one.
     */
    static Policy defaultPolicy(AgentFleet fleet, PlanSupport support) {
        var allowed = new LinkedHashSet<String>();
        for (var name : roster(fleet)) {
            allowed.add(name + ".*");
        }
        var application = support.applicationPolicy();
        if (application == null) {
            return new Policy("fleet-roster", allowed, List.of(), List.of());
        }
        allowed.addAll(application.allowedTools());
        return new Policy(application.name(), allowed, application.taintRules(), application.automata(),
                application.grantedCapabilities(), application.toolCapabilityRequirements(),
                application.numericInvariants(), application.controlFlow());
    }

    static PlanOutcome run(AgentFleet fleet, Workflow plan, Map<String, Object> input,
                           StreamingSession session, Policy policy) {
        Objects.requireNonNull(fleet, "fleet");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(policy, "policy");
        var support = fleet.planSupport();
        var problems = new ArrayList<String>();
        preflight(plan.steps(), "", roster(fleet), problems);
        problems.addAll(verify(plan, policy, support.verifiers()));
        if (!problems.isEmpty()) {
            logger.debug("Plan '{}' refused: {}", plan.goal(), problems);
            return PlanOutcome.failed(Map.of(), null, "plan refused: " + String.join("; ", problems));
        }
        return new Run(fleet, support, input == null ? Map.of() : input).run(plan);
    }

    private static Set<String> roster(AgentFleet fleet) {
        var names = new LinkedHashSet<String>();
        for (var proxy : fleet.agents()) {
            names.add(proxy.name());
        }
        return names;
    }

    /**
     * What no verifier checks but a fleet needs: every delegate names an
     * agent of the fleet, and the plan holds no tool call.
     */
    private static void preflight(List<WorkflowStep> steps, String prefix, Set<String> roster,
                                  List<String> problems) {
        for (var step : steps) {
            var path = path(prefix, step.label());
            switch (step.node()) {
                case ToolCallNode call -> problems.add("step '" + path + "' calls the tool '"
                        + call.toolName() + "': a fleet runs delegates, fan-outs, conditionals and "
                        + "human gates, WorkflowExecutor runs tool calls");
                case DelegateNode delegate -> requireAgent(delegate, path, roster, problems);
                case FanOutNode fanOut -> {
                    for (var branch : fanOut.branches()) {
                        requireAgent(branch, path, roster, problems);
                    }
                }
                case ConditionalNode conditional -> {
                    preflight(conditional.thenSteps(), path + "/then", roster, problems);
                    preflight(conditional.elseSteps(), path + "/else", roster, problems);
                }
                case HumanGateNode gate -> {
                    // Asked through the turn's desk.
                }
            }
        }
    }

    private static void requireAgent(DelegateNode delegate, String path, Set<String> roster,
                                     List<String> problems) {
        if (!roster.contains(delegate.agent())) {
            problems.add("step '" + path + "' delegates to '" + delegate.agent()
                    + "', which is not an agent of this fleet " + roster);
        }
    }

    private static List<String> verify(Workflow plan, Policy policy, List<PlanVerifier> verifiers) {
        if (verifiers.isEmpty()) {
            return List.of("the verifier chain is empty: no PlanVerifier is on the class path, "
                    + "so no plan is run");
        }
        var registry = new DefaultToolRegistry();
        var result = VerificationResult.ok();
        for (var verifier : verifiers) {
            result = result.merge(verifier.verify(plan, policy, registry));
        }
        var problems = new ArrayList<String>();
        for (Violation violation : result.violations()) {
            problems.add(violation.category() + ": " + violation.message()
                    + (violation.astPath() != null ? " (" + violation.astPath() + ")" : ""));
        }
        return problems;
    }

    static String path(String prefix, String label) {
        return prefix.isEmpty() ? label : prefix + "/" + label;
    }

    /**
     * The key of the question a gate at {@code stepPath} asks: {@code plan.}
     * and the path with {@code /} read as {@code .}, when that is a valid key
     * and the path holds no {@code .} of its own; otherwise {@code plan.} and
     * the first 32 hex characters of the path's SHA-256. The same step gets
     * the same key on every drive of a run.
     */
    static String questionKey(String stepPath) {
        var candidate = "plan." + stepPath.replace('/', '.');
        if (stepPath.indexOf('.') < 0 && QUESTION_KEY.matcher(candidate).matches()) {
            return candidate;
        }
        return "plan." + EffectKeys.sha256Hex("plan-gate", stepPath).substring(0, 32);
    }

    /** A step that stopped the plan. */
    private record Failure(String step, String reason) {
    }

    /** Arguments with their references resolved, or the failure of one that is not bound. */
    private record Arguments(Map<String, Object> values, Failure failure) {
    }

    /**
     * A step's marker in the run's effect journal: whether this drive journals
     * the step's {@code StepEntered} and {@code StepSettled}, and the marker
     * it settles when it does.
     */
    private record Marker(boolean enter, boolean settle, DurableRunContext durable, String key) {

        /** Off the durable path, or unmarkable: both events are journaled. */
        static final Marker UNRECORDED = new Marker(true, true, null, null);

        /** An earlier drive journaled both events. */
        static final Marker ALREADY_SETTLED = new Marker(false, false, null, null);

        void settled(boolean completed, String outcome) {
            if (key == null) {
                return;
            }
            try {
                if (completed) {
                    durable.journal().commit(durable.runId(), key, outcome);
                } else {
                    durable.journal().markFailed(durable.runId(), key, outcome);
                }
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: the marker of a plan step could not be settled ({})",
                        durable.runId(), e.toString());
            }
        }
    }

    /** One run of a plan. */
    private static final class Run {

        private final AgentFleet fleet;
        private final PlanSupport support;
        /** The durable scope of the turn's run, or {@code null} off the durable path. */
        private final DurableRunContext durable;
        /** The status of each step marker earlier drives of the run left, by key; loaded once. */
        private Map<String, EffectStatus> marked;
        private final CoordinationJournal journal;
        private final String coordinationId;
        private final Map<String, Object> env = new LinkedHashMap<>();
        private final Map<String, Object> bound = new LinkedHashMap<>();
        private int dispatches;

        Run(AgentFleet fleet, PlanSupport support, Map<String, Object> input) {
            this.fleet = fleet;
            this.support = support;
            var context = fleet instanceof DurableTurnFleet d ? d.context() : null;
            this.durable = context != null && context.journal() != EffectJournal.NOOP ? context : null;
            this.journal = fleet.journal();
            this.coordinationId = support.coordinationId() != null
                    ? support.coordinationId() : "plan-" + UUID.randomUUID();
            env.put(Workflow.INPUT_BINDING, input);
        }

        PlanOutcome run(Workflow plan) {
            var failure = steps(plan.steps(), "");
            return failure == null
                    ? PlanOutcome.completed(bound)
                    : PlanOutcome.failed(bound, failure.step(), failure.reason());
        }

        private Failure steps(List<WorkflowStep> steps, String prefix) {
            for (var step : steps) {
                var failure = step(step, path(prefix, step.label()));
                if (failure != null) {
                    return failure;
                }
            }
            return null;
        }

        /**
         * Runs one step and journals it. Nothing is settled in a
         * {@code finally}: a gate that parks the durable run throws an
         * {@link Error} that must leave the step entered and unsettled.
         */
        private Failure step(WorkflowStep step, String path) {
            var node = step.node();
            var kind = switch (node) {
                case DelegateNode ignored -> DELEGATE;
                case FanOutNode ignored -> FAN_OUT;
                case ConditionalNode ignored -> CONDITIONAL;
                case HumanGateNode ignored -> HUMAN_GATE;
                case ToolCallNode ignored -> throw new IllegalStateException("refused before the run");
            };
            var marker = marker(path);
            if (marker.enter()) {
                record(new CoordinationEvent.StepEntered(coordinationId, path, kind, Instant.now()));
            }
            Failure failure;
            String outcome;
            if (fleet.isCancelled()) {
                failure = new Failure(path, "the run was cancelled");
                outcome = "failed: " + failure.reason();
            } else {
                var arm = new String[1];
                try {
                    failure = switch (node) {
                        case DelegateNode delegate -> delegate(delegate, path);
                        case FanOutNode fanOut -> fanOut(fanOut, path);
                        case ConditionalNode conditional -> conditional(conditional, path, arm);
                        case HumanGateNode humanGate -> gate(humanGate, path);
                        case ToolCallNode ignored -> throw new IllegalStateException("refused before the run");
                    };
                } catch (RuntimeException e) {
                    logger.warn("Plan step '{}' failed", path, e);
                    failure = new Failure(path, "step failed: " + e);
                }
                if (failure == null) {
                    outcome = arm[0] != null ? arm[0] : node instanceof HumanGateNode ? "approved" : "completed";
                } else if (failure.step().equals(path)) {
                    outcome = "failed: " + failure.reason();
                } else {
                    // A step of the conditional's arm stopped the plan.
                    outcome = "failed: step '" + failure.step() + "' stopped the plan";
                }
            }
            if (marker.settle()) {
                record(new CoordinationEvent.StepSettled(coordinationId, path, outcome, Instant.now()));
                marker.settled(failure == null, outcome);
            }
            return failure;
        }

        /**
         * The step's marker in the run's effect journal, entered here when no
         * earlier drive entered the step (or it settled failed); a step off
         * the durable path, or whose marker cannot be written, journals both
         * events.
         */
        private Marker marker(String path) {
            if (durable == null) {
                return Marker.UNRECORDED;
            }
            var runId = durable.runId();
            var occurrence = durable.nextOccurrence(EffectKind.PLAN_STEP, path);
            var key = EffectKeys.step(runId, EffectKind.PLAN_STEP, path, occurrence);
            try {
                var earlier = marked().get(key);
                if (earlier == EffectStatus.COMMITTED) {
                    return Marker.ALREADY_SETTLED;
                }
                if (!durable.renewLease(durable.leaseTtl())) {
                    logger.warn("Durable run {}: its lease is held by another owner; plan step '{}' is "
                            + "journaled unmarked", runId, path);
                    return Marker.UNRECORDED;
                }
                durable.journal().appendPending(runId, EffectKind.PLAN_STEP, key,
                        EffectKeys.sha256Hex("plan-step", path));
                return new Marker(earlier != EffectStatus.PENDING, true, durable, key);
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: plan step '{}' could not be marked ({}); it is journaled unmarked",
                        runId, path, e.toString());
                return Marker.UNRECORDED;
            }
        }

        /** The markers earlier drives left, read once per run of the plan. */
        private Map<String, EffectStatus> marked() {
            if (marked == null) {
                var found = new HashMap<String, EffectStatus>();
                if (durable.replayMode()) {
                    for (var effect : durable.journal().fold(durable.runId())) {
                        if (effect.kind() == EffectKind.PLAN_STEP) {
                            found.put(effect.idempotencyKey(), effect.status());
                        }
                    }
                }
                marked = found;
            }
            return marked;
        }

        private void record(CoordinationEvent event) {
            try {
                journal.record(event);
            } catch (RuntimeException e) {
                logger.warn("Plan step event {} not journaled", event.toLogLine(), e);
            }
        }

        private Failure delegate(DelegateNode node, String path) {
            var args = arguments(node.arguments(), path);
            if (args.failure() != null) {
                return args.failure();
            }
            var proxy = fleet.agent(node.agent());
            if (!proxy.isAvailable()) {
                return new Failure(path, "agent " + node.agent() + " unavailable");
            }
            var bounded = reserve(1, path);
            if (bounded != null) {
                return bounded;
            }
            var result = proxy.call(node.skill(), args.values());
            if (!result.success()) {
                return new Failure(path, "agent " + node.agent() + " skill " + node.skill()
                        + " failed: " + result.text());
            }
            if (node.hasResultBinding()) {
                bind(node.resultBinding(), textOf(result));
            }
            return null;
        }

        private Failure fanOut(FanOutNode node, String path) {
            var present = new ArrayList<DelegateNode>();
            var absent = new ArrayList<String>();
            for (var branch : node.branches()) {
                if (fleet.agent(branch.agent()).isAvailable()) {
                    present.add(branch);
                } else {
                    absent.add(branch.agent());
                }
            }
            var needed = switch (node.rule()) {
                case FanOutNode.Rule.All ignored -> node.branches().size();
                case FanOutNode.Rule.FirstSuccess ignored -> 1;
                case FanOutNode.Rule.FirstWhere ignored -> 1;
                case FanOutNode.Rule.AtLeast atLeast -> atLeast.n();
            };
            if (present.size() < needed) {
                // The absent branches count as failed: the rule cannot be met, nothing is dispatched.
                return new Failure(path, "fan-out cannot be satisfied: agent(s) " + absent + " unavailable");
            }
            var calls = new AgentCall[present.size()];
            for (int i = 0; i < calls.length; i++) {
                var branch = present.get(i);
                var args = arguments(branch.arguments(), path);
                if (args.failure() != null) {
                    return args.failure();
                }
                calls[i] = fleet.call(branch.agent(), branch.skill(), args.values());
            }
            var bounded = reserve(calls.length, path);
            if (bounded != null) {
                return bounded;
            }
            var gathered = fleet.parallel(gather(node.rule()), calls);
            if (!gathered.satisfied()) {
                var failed = new ArrayList<String>();
                for (var entry : gathered.settled().entrySet()) {
                    if (!entry.getValue().success()) {
                        failed.add(entry.getKey() + ": " + entry.getValue().text());
                    }
                }
                for (var name : absent) {
                    failed.add(name + ": unavailable");
                }
                return new Failure(path, "fan-out not satisfied" + (failed.isEmpty() ? "" : " " + failed));
            }
            var accepted = Collections.newSetFromMap(new IdentityHashMap<AgentResult, Boolean>());
            accepted.addAll(gathered.accepted());
            var keys = new HashMap<String, Integer>();
            var value = new LinkedHashMap<String, Object>();
            for (var branch : present) {
                var count = keys.merge(branch.agent(), 1, Integer::sum);
                var key = count == 1 ? branch.agent() : branch.agent() + "#" + count;
                var result = gathered.settled().get(key);
                if (result != null && accepted.contains(result)) {
                    value.put(branch.resultBinding(), textOf(result));
                }
            }
            bind(node.resultBinding(), value);
            return null;
        }

        private Failure conditional(ConditionalNode node, String path, String[] arm) {
            boolean taken;
            try {
                taken = Condition.parse(node.predicate()).evaluate(env);
            } catch (RuntimeException e) {
                return new Failure(path, "predicate '" + node.predicate() + "' could not be evaluated: "
                        + e.getMessage());
            }
            arm[0] = taken ? "then" : "else";
            return steps(taken ? node.thenSteps() : node.elseSteps(), path + "/" + arm[0]);
        }

        private Failure gate(HumanGateNode node, String path) {
            var desk = support.desk();
            if (desk == null) {
                return new Failure(path, "no human desk: the fleet is bound to no turn");
            }
            var question = HumanQuestion.of(questionKey(path), node.prompt(), Boolean.class);
            if (node.timeout() != null) {
                question = question.timeout(node.timeout());
            }
            if (!node.reviewers().isEmpty()) {
                question = question.reviewers(node.reviewers().toArray(String[]::new));
            }
            HumanAnswer<Boolean> answer;
            try {
                answer = desk.ask(question);
            } catch (RuntimeException e) {
                // A full desk, an unbound one: the gate fails closed.
                return new Failure(path, "the human gate could not be asked: " + e.getMessage());
            }
            return switch (answer) {
                case HumanAnswer.Given<Boolean> given -> Boolean.TRUE.equals(given.answer()) ? null
                        : new Failure(path, "refused by " + given.answeredBy());
                case HumanAnswer.Declined<Boolean> declined -> new Failure(path,
                        "declined by " + declined.answeredBy()
                                + (declined.reason() != null ? ": " + declined.reason() : ""));
                case HumanAnswer.Expired<Boolean> expired -> new Failure(path,
                        "expired with no answer at " + expired.deadline());
                case HumanAnswer.Withdrawn<Boolean> withdrawn -> new Failure(path,
                        "withdrawn: " + withdrawn.reason());
            };
        }

        /** Reserves {@code calls} dispatches, or stops the plan when the run would exceed its bound. */
        private Failure reserve(int calls, String path) {
            if (dispatches + calls > MAX_DISPATCHES) {
                return new Failure(path, "the plan would dispatch more than " + MAX_DISPATCHES
                        + " calls (" + dispatches + " dispatched, this step needs " + calls + ")");
            }
            dispatches += calls;
            return null;
        }

        private void bind(String name, Object value) {
            env.put(name, value);
            bound.put(name, value);
        }

        private static String textOf(AgentResult result) {
            return result.text() != null ? result.text() : "";
        }

        /** The arguments with every {@link SymRef} resolved, or the failure of one that is not bound. */
        private Arguments arguments(Map<String, Object> arguments, String path) {
            var resolved = new LinkedHashMap<String, Object>(arguments.size());
            for (var entry : arguments.entrySet()) {
                var value = resolve(entry.getValue());
                if (value == null) {
                    return new Arguments(Map.of(), new Failure(path, "argument '" + entry.getKey() + "' reads "
                            + unresolved(entry.getValue()) + ", which is not bound"));
                }
                resolved.put(entry.getKey(), value);
            }
            return new Arguments(resolved, null);
        }

        /** The value with every reference resolved; {@code null} when a reference is not bound. */
        private Object resolve(Object value) {
            if (value instanceof SymRef ref) {
                if (env.containsKey(ref.ref())) {
                    return env.get(ref.ref());
                }
                return SymRefPath.hasTail(ref.ref()) ? SymRefPath.resolve(env, ref.ref()).orElse(null) : null;
            }
            if (value instanceof Map<?, ?> map) {
                var out = new LinkedHashMap<String, Object>(map.size());
                for (var e : map.entrySet()) {
                    var resolved = resolve(e.getValue());
                    if (resolved == null) {
                        return null;
                    }
                    out.put(String.valueOf(e.getKey()), resolved);
                }
                return out;
            }
            if (value instanceof List<?> list) {
                var out = new ArrayList<Object>(list.size());
                for (var element : list) {
                    var resolved = resolve(element);
                    if (resolved == null) {
                        return null;
                    }
                    out.add(resolved);
                }
                return out;
            }
            return value;
        }

        private static String unresolved(Object value) {
            if (value instanceof SymRef ref) {
                return "@" + ref.ref();
            }
            return "a reference";
        }
    }

    /** The coordinator gather a fan-out's rule asks for. */
    static Gather gather(FanOutNode.Rule rule) {
        var gather = switch (rule) {
            case FanOutNode.Rule.All ignored -> Gather.all();
            case FanOutNode.Rule.FirstSuccess ignored -> Gather.first();
            case FanOutNode.Rule.FirstWhere where -> Gather.firstWhere(outcomeCondition(where.condition()));
            case FanOutNode.Rule.AtLeast atLeast -> Gather.atLeast(atLeast.n());
        };
        return rule.deadline() != null ? gather.within(rule.deadline()) : gather;
    }

    /**
     * A {@code firstWhere} condition over one branch outcome: {@code success},
     * {@code text}, {@code agent}, {@code skill}, and {@code text.<field>} into
     * JSON text. A condition that throws is not satisfied (the gather counts a
     * throwing predicate as not passing).
     */
    static Predicate<AgentResult> outcomeCondition(String source) {
        var condition = Condition.parse(source);
        return result -> {
            var outcome = new HashMap<String, Object>();
            outcome.put("success", result.success());
            outcome.put("text", textOfResult(result));
            outcome.put("agent", result.agentName() != null ? result.agentName() : "");
            outcome.put("skill", result.skillId() != null ? result.skillId() : "");
            return condition.evaluate(outcome);
        };
    }

    private static String textOfResult(AgentResult result) {
        return result.text() != null ? result.text() : "";
    }
}
