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
package org.atmosphere.coordinator.plan;

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.tool.DefaultToolRegistry;
import org.atmosphere.verifier.ast.ConditionalNode;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;
import org.atmosphere.verifier.checks.AllowlistVerifier;
import org.atmosphere.verifier.checks.AutomatonVerifier;
import org.atmosphere.verifier.checks.CapabilityVerifier;
import org.atmosphere.verifier.checks.SmtVerifier;
import org.atmosphere.verifier.checks.StructureVerifier;
import org.atmosphere.verifier.checks.TaintVerifier;
import org.atmosphere.verifier.checks.WellFormednessVerifier;
import org.atmosphere.verifier.policy.Policy;
import org.atmosphere.verifier.spi.PlanVerifier;
import org.atmosphere.verifier.spi.VerificationResult;
import org.atmosphere.verifier.spi.Violation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What a fleet's {@code AgentFleet.execute} needs from the application that
 * owns the fleet: the coordination id its step events are journaled under,
 * the application's plan {@link Policy} (if it published one), the
 * {@link PlanVerifier} chain, and the application's {@link HumanDesk} for the
 * plan's human gates, and the plans its coordinator declared
 * ({@code @Orchestration}), which the fleet runs by name.
 *
 * <p>The coordinator processor builds one per coordinator; a fleet built any
 * other way answers {@link #none()}. A fleet bound to a turn carries the
 * desk bound to that turn ({@link #forTurn}, {@link #forPromptTurn}); only
 * the desk bound on the turn's {@code @Prompt} thread may park the turn's
 * durable run on a gate. Nothing here is process-wide: each instance holds
 * what one application gave it.</p>
 */
public final class PlanSupport {

    private static final Logger logger = LoggerFactory.getLogger(PlanSupport.class);

    /**
     * Most calls one run of a plan dispatches through {@code AgentFleet.execute},
     * each delegate step and each fan-out branch counting as one: bounds the
     * work an (LLM-written) plan can start. A run that would go over it stops
     * at the step that crosses it, after the earlier steps ran, so a caller
     * that builds plans refuses a larger one before running it.
     */
    public static final int MAX_DISPATCHES = 256;

    private final String coordinationId;
    private final Policy applicationPolicy;
    private final HumanDesk applicationDesk;
    private final HumanDesk turnDesk;
    /** Whether this support is bound to a turn, with or without a desk. */
    private final boolean turnBound;
    private final Supplier<List<PlanVerifier>> verifiers;
    /** The plans the fleet runs by name, by name. */
    private final Map<String, NamedPlan> plans;

    private PlanSupport(String coordinationId, Policy applicationPolicy, HumanDesk applicationDesk,
                        HumanDesk turnDesk, boolean turnBound, Supplier<List<PlanVerifier>> verifiers,
                        Map<String, NamedPlan> plans) {
        this.coordinationId = coordinationId;
        this.applicationPolicy = applicationPolicy;
        this.applicationDesk = applicationDesk;
        this.turnDesk = turnDesk;
        this.turnBound = turnBound;
        this.verifiers = verifiers;
        this.plans = plans;
    }

    /**
     * No application: no coordination id, no application policy, no desk
     * (every human gate fails closed); the verifier chain is discovered
     * through {@link ServiceLoader} when a plan is verified, the verifier
     * module's built-in chain when it finds none.
     */
    public static PlanSupport none() {
        return new PlanSupport(null, null, null, null, false, PlanSupport::discoverVerifiers, Map.of());
    }

    /**
     * What one application gives its coordinator's fleet.
     *
     * @param coordinationId    the id step events are journaled under (the
     *                          coordinator's name), or {@code null}
     * @param applicationPolicy the application's plan policy, or {@code null}
     * @param applicationDesk   the application's desk, bound to no turn: a
     *                          fleet bound to a turn asks its gates through
     *                          this desk bound to the turn; or {@code null}
     * @return the support; its verifier chain is discovered once, on first use
     */
    public static PlanSupport of(String coordinationId, Policy applicationPolicy, HumanDesk applicationDesk) {
        return new PlanSupport(coordinationId, applicationPolicy, applicationDesk, null, false,
                memoized(PlanSupport::discoverVerifiers), Map.of());
    }

    /**
     * This support with {@code verifiers} as its chain, for a caller that
     * picks its verifiers; an empty chain refuses every plan.
     */
    public PlanSupport withVerifiers(List<PlanVerifier> verifiers) {
        var sorted = sortByPriority(verifiers);
        return new PlanSupport(coordinationId, applicationPolicy, applicationDesk, turnDesk, turnBound,
                () -> sorted, plans);
    }

    /**
     * This support asking its gates through {@code desk}, a desk already
     * bound to the turn (the {@code HumanDesk} a {@code @Prompt} method
     * received), or through none when {@code null}. A non-null desk binds
     * this support to the turn ({@link #boundToTurn()}).
     */
    public PlanSupport withTurnDesk(HumanDesk desk) {
        var bound = turnBound || desk != null;
        return desk == turnDesk && bound == turnBound ? this
                : new PlanSupport(coordinationId, applicationPolicy, applicationDesk, desk, bound, verifiers, plans);
    }

    /**
     * This support bound to the turn of {@code session}, with the
     * application's desk bound to it when there is one; that desk never
     * parks the turn.
     */
    public PlanSupport forTurn(StreamingSession session) {
        if (session == null) {
            return this;
        }
        return applicationDesk == null ? boundWithoutDesk() : withTurnDesk(applicationDesk.forTurn(session));
    }

    /**
     * This support bound to the turn of {@code session} on the calling
     * thread, the turn's {@code @Prompt} thread, with the application's desk
     * bound to it when there is one: a gate asked on it may park the turn's
     * durable run.
     */
    public PlanSupport forPromptTurn(StreamingSession session) {
        if (session == null) {
            return this;
        }
        return applicationDesk == null ? boundWithoutDesk()
                : withTurnDesk(applicationDesk.forPromptTurn(session));
    }

    private PlanSupport boundWithoutDesk() {
        return turnBound ? this
                : new PlanSupport(coordinationId, applicationPolicy, applicationDesk, turnDesk, true, verifiers, plans);
    }

    /**
     * Whether this support is bound to a turn ({@link #forTurn},
     * {@link #forPromptTurn}, or a desk given to {@link #withTurnDesk}),
     * so a fleet carrying it runs its plans on that turn.
     */
    public boolean boundToTurn() {
        return turnBound;
    }

    /**
     * Whether the plans of a fleet carrying this support can ask a human:
     * the application gave a desk, or one is bound to the turn.
     */
    public boolean hasDesk() {
        return applicationDesk != null || turnDesk != null;
    }

    /** This support journaling the plan's step events under {@code coordinationId}. */
    public PlanSupport withCoordinationId(String coordinationId) {
        return Objects.equals(coordinationId, this.coordinationId) ? this
                : new PlanSupport(coordinationId, applicationPolicy, applicationDesk, turnDesk, turnBound,
                verifiers, plans);
    }

    /**
     * This support with {@code plans} as the plans the fleet runs by name,
     * in place of the ones it had.
     *
     * @throws IllegalArgumentException when two plans have one name
     */
    public PlanSupport withPlans(Collection<NamedPlan> plans) {
        Objects.requireNonNull(plans, "plans");
        var byName = new LinkedHashMap<String, NamedPlan>();
        for (var plan : plans) {
            if (byName.putIfAbsent(plan.name(), plan) != null) {
                throw new IllegalArgumentException("two plans are named '" + plan.name() + "'");
            }
        }
        return new PlanSupport(coordinationId, applicationPolicy, applicationDesk, turnDesk, turnBound, verifiers,
                Collections.unmodifiableMap(byName));
    }

    /** The plan the fleet runs under {@code name}, or empty. */
    public Optional<NamedPlan> plan(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(plans.get(name));
    }

    /** The names of the plans the fleet runs by name, in declaration order. */
    public Set<String> planNames() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(plans.keySet()));
    }

    /**
     * The policy a plan run on a fleet whose agents are {@code roster} is
     * verified against when its caller names none. With no application
     * policy: {@code agent.*} for each agent of the roster, in
     * {@link org.atmosphere.verifier.policy.ControlFlowMode#LINEAR_ONLY}.
     * With one, the application's policy as it is: its allowlist narrows the
     * roster, so a delegate is allowed only when the application allows
     * {@code agent.skill} or {@code agent.*}, and {@link #refusals} still
     * refuses an agent outside the roster; an application policy that
     * allows no skill of an agent admits no plan that delegates to it.
     *
     * @param roster the names of the fleet's agents, optional ones included
     * @return the policy
     */
    public Policy policyFor(Set<String> roster) {
        if (applicationPolicy != null) {
            return applicationPolicy;
        }
        var allowed = new LinkedHashSet<String>();
        for (var name : roster) {
            allowed.add(name + ".*");
        }
        return new Policy("fleet-roster", allowed, List.of(), List.of());
    }

    /**
     * Why a fleet whose agents are {@code roster} refuses to run
     * {@code plan} under {@code policy}: a delegate naming an agent that is
     * not in the roster, a tool call (which {@code WorkflowExecutor} runs,
     * not a fleet), an empty verifier chain, and every violation the
     * verifier chain reports.
     *
     * @return the reasons, empty when the plan may run
     */
    public List<String> refusals(Workflow plan, Set<String> roster, Policy policy) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(roster, "roster");
        Objects.requireNonNull(policy, "policy");
        var problems = new ArrayList<String>();
        preflight(plan.steps(), "", roster, problems);
        var chain = verifiers();
        if (chain.isEmpty()) {
            problems.add("the verifier chain is empty: no PlanVerifier is on the class path, so no plan is run");
            return problems;
        }
        var registry = new DefaultToolRegistry();
        var result = VerificationResult.ok();
        for (var verifier : chain) {
            result = result.merge(verifier.verify(plan, policy, registry));
        }
        for (Violation violation : result.violations()) {
            problems.add(violation.category() + ": " + violation.message()
                    + (violation.astPath() != null ? " (" + violation.astPath() + ")" : ""));
        }
        return problems;
    }

    private static void preflight(List<WorkflowStep> steps, String prefix, Set<String> roster,
                                  List<String> problems) {
        for (var step : steps) {
            var path = prefix.isEmpty() ? step.label() : prefix + "/" + step.label();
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

    /** The id the plan's step events are journaled under, or {@code null}. */
    public String coordinationId() {
        return coordinationId;
    }

    /** The application's plan policy, or {@code null} when it published none. */
    public Policy applicationPolicy() {
        return applicationPolicy;
    }

    /**
     * The desk the plan's gates ask: the application's desk bound to the
     * turn, or {@code null} when this support is bound to no turn.
     */
    public HumanDesk desk() {
        return turnDesk;
    }

    /** The verifier chain, in priority order. */
    public List<PlanVerifier> verifiers() {
        return verifiers.get();
    }

    private static List<PlanVerifier> discoverVerifiers() {
        var found = new ArrayList<PlanVerifier>();
        for (PlanVerifier verifier : ServiceLoader.load(PlanVerifier.class)) {
            found.add(verifier);
        }
        return withBuiltInFallback(found, PlanSupport::builtInVerifiers);
    }

    /**
     * {@code loaded}, the verifiers {@link ServiceLoader} found, in priority
     * order; when it found none (a native image built without the verifier
     * module's service file, for instance), the verifier module's built-in
     * chain instead, so a plan is never run, nor refused, for want of a
     * service file. Empty only when even the built-ins cannot be built.
     */
    static List<PlanVerifier> withBuiltInFallback(List<PlanVerifier> loaded,
                                                  Supplier<List<PlanVerifier>> builtIns) {
        if (!loaded.isEmpty()) {
            return sortByPriority(loaded);
        }
        List<PlanVerifier> fallback;
        try {
            fallback = builtIns.get();
        } catch (RuntimeException | LinkageError e) {
            logger.warn("No PlanVerifier found through ServiceLoader and the built-in verifiers cannot be "
                    + "built; the verifier chain is empty, so every plan is refused", e);
            return List.of();
        }
        logger.info("No PlanVerifier found through ServiceLoader; using the {} built-in verifiers of "
                + "atmosphere-verifier", fallback.size());
        return sortByPriority(fallback);
    }

    /**
     * The verifiers {@code atmosphere-verifier} registers in its service
     * file, built directly.
     */
    static List<PlanVerifier> builtInVerifiers() {
        return List.of(new StructureVerifier(), new AllowlistVerifier(), new WellFormednessVerifier(),
                new CapabilityVerifier(), new TaintVerifier(), new AutomatonVerifier(), new SmtVerifier());
    }

    private static List<PlanVerifier> sortByPriority(List<PlanVerifier> verifiers) {
        var copy = new ArrayList<>(verifiers);
        copy.sort(Comparator.comparingInt(PlanVerifier::priority));
        return List.copyOf(copy);
    }

    private static Supplier<List<PlanVerifier>> memoized(Supplier<List<PlanVerifier>> source) {
        return new Supplier<>() {
            private volatile List<PlanVerifier> value;

            @Override
            public List<PlanVerifier> get() {
                var current = value;
                if (current == null) {
                    current = source.get();
                    value = current;
                }
                return current;
            }
        };
    }
}
