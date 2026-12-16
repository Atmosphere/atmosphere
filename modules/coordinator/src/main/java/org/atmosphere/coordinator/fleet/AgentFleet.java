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

import org.atmosphere.coordinator.evaluation.Evaluation;
import org.atmosphere.coordinator.evaluation.ResultEvaluator;
import org.atmosphere.coordinator.journal.CoordinationJournal;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Fleet abstraction injected into {@code @Prompt} methods of {@code @Coordinator}
 * classes. Provides agent discovery and delegation capabilities.
 */
public interface AgentFleet extends org.atmosphere.ai.TurnScoped {

    /** Get a proxy to a named agent in this fleet. Throws if not found. */
    AgentProxy agent(String name);

    /** All agents in this fleet (declared via @Fleet). */
    List<AgentProxy> agents();

    /** All currently available agents (filters out unavailable optional agents). */
    List<AgentProxy> available();

    /** Build a call spec (does not execute). */
    AgentCall call(String agentName, String skill, Map<String, Object> args);

    /** Execute calls in parallel. Returns results keyed by agent name. */
    Map<String, AgentResult> parallel(AgentCall... calls);

    /** Execute calls sequentially. Returns the final result. */
    AgentResult pipeline(AgentCall... calls);

    /**
     * Consensus dispatch — runs every supplied call in parallel and returns
     * the {@link AgentResult} whose normalized text is shared by the most
     * peers (the "majority answer"). Ties are broken by insertion order:
     * the first agent whose vote belongs to a top-tier cohort wins.
     *
     * <p>Normalization for the count is {@code text.strip().toLowerCase(Locale.ROOT)}
     * so trivial whitespace / capitalisation differences across providers
     * collapse to the same vote. The returned result is the original,
     * un-normalised {@link AgentResult} — text and metadata preserved.</p>
     *
     * <p>When every dispatched call fails, returns a synthetic failure
     * result attributed to {@code "vote"} so callers do not have to
     * separately null-check or scan the input list.</p>
     *
     * @param calls the calls to fan out — typically the same prompt across
     *              different model bindings (e.g. one sub-agent per model)
     * @return the winning result, or a synthetic failure if every peer failed
     */
    default AgentResult vote(AgentCall... calls) {
        if (calls == null || calls.length == 0) {
            return AgentResult.failure("vote", "",
                    "vote() requires at least one AgentCall",
                    java.time.Duration.ZERO);
        }
        var results = parallel(calls);
        var successful = results.values().stream()
                .filter(AgentResult::success)
                .toList();
        if (successful.isEmpty()) {
            return AgentResult.failure("vote", "",
                    "All " + results.size() + " peer(s) failed",
                    java.time.Duration.ZERO);
        }
        // Tally normalised text → count. LinkedHashMap preserves the
        // first-seen order so the tie-breaker remains deterministic.
        var tally = new java.util.LinkedHashMap<String, Integer>();
        for (var r : successful) {
            tally.merge(normaliseForVote(r.text()), 1, Integer::sum);
        }
        var maxVotes = tally.values().stream().max(Integer::compare).orElse(0);
        for (var r : successful) {
            if (tally.get(normaliseForVote(r.text())) == maxVotes) {
                return r;
            }
        }
        // Unreachable: maxVotes came from this same set. Defensive return.
        return successful.get(0);
    }

    /** Normalisation used by {@link #vote} so trivial whitespace / case
     *  differences across providers do not split the vote.
     *
     *  @param text raw response text; may be null
     *  @return trimmed, lower-cased text suitable for equality comparison
     */
    private static String normaliseForVote(String text) {
        return text == null ? "" : text.strip().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Route based on a previous agent result. Evaluates conditions in the
     * routing spec in order; the first match wins. If no condition matches,
     * the {@code otherwise} fallback runs, or a failure result is returned.
     *
     * <pre>{@code
     * var weather = fleet.agent("weather").call("forecast", Map.of("city", city));
     * var result = fleet.route(weather,
     *     route -> route
     *         .when(r -> r.success() && r.text().contains("sunny"),
     *               then -> then.agent("activity").call("outdoor", Map.of()))
     *         .when(r -> r.success(),
     *               then -> then.agent("indoor").call("suggest", Map.of()))
     *         .otherwise(then -> AgentResult.failure("router", "route",
     *               "Weather unavailable", Duration.ZERO))
     * );
     * }</pre>
     *
     * @param input the result to route on
     * @param spec  consumer that builds the routing conditions
     * @return the result from the matched route
     */
    AgentResult route(AgentResult input, Consumer<RoutingSpec> spec);

    /**
     * Evaluate an agent result using all registered {@link ResultEvaluator}s.
     * Returns an empty list if no evaluators are registered.
     */
    default List<Evaluation> evaluate(AgentResult result, AgentCall originalCall) {
        return List.of();
    }

    /**
     * Well-known {@link AgentCall} argument key under which {@link #refineUntil}
     * injects the aggregated evaluator feedback from the previous attempt so the
     * worker agent can correct its next response. Mirrors the {@code
     * _previous_result} key {@link #pipeline} uses to chain steps.
     */
    String REFINE_FEEDBACK_KEY = "_refine_feedback";

    /**
     * Safety cap on refinement turns applied by {@link #refineUntil} when the
     * worker agent's configured {@link AgentLimits#maxTurns()} is unbounded
     * ({@link Integer#MAX_VALUE} — the default when {@code @AgentRef(maxTurns=...)}
     * is not set). Guarantees the supervisor loop always terminates even with no
     * explicit budget (Correctness Invariant #2/#3 — bounded work, no unbounded
     * growth). Explicit finite budgets are honoured as the caller's choice.
     */
    int DEFAULT_MAX_REFINE_TURNS = 8;

    /**
     * Evaluator-driven refinement (supervisor / reflection) loop. Dispatches the
     * worker {@code call}, runs the registered {@link ResultEvaluator}s via
     * {@link #evaluate}, and — while any evaluator FAILS — re-dispatches the same
     * skill with the aggregated evaluator feedback merged into the call args
     * under {@link #REFINE_FEEDBACK_KEY}, until an evaluator verdict passes or the
     * turn budget is exhausted. Returns the first passing result, or (on
     * exhaustion / cancellation) the best-scoring attempt seen.
     *
     * <p>The turn budget is the worker agent's configured
     * {@link AgentProxy#maxTurns()} (sourced from {@code @AgentRef(maxTurns=...)}
     * → {@link AgentLimits#maxTurns()}). See {@link #refineUntil(AgentCall, int)}
     * for the exact bounding, cancellation, and terminal-path semantics.</p>
     *
     * @param call the worker call to dispatch and refine; must not be {@code null}
     * @return the passing result, or the best/last attempt on exhaustion
     */
    default AgentResult refineUntil(AgentCall call) {
        if (call == null) {
            return AgentResult.failure("refine", "",
                    "refineUntil() requires a non-null AgentCall",
                    java.time.Duration.ZERO);
        }
        return refineUntil(call, agent(call.agentName()).maxTurns());
    }

    /**
     * Evaluator-driven refinement loop with an explicit turn budget. Behaves as
     * {@link #refineUntil(AgentCall)} but bounds the loop to {@code maxTurns}
     * total dispatches instead of reading the worker agent's configured limit.
     *
     * <p><b>Bounding.</b> The loop runs at most {@code min(maxTurns, }
     * effective{@code )} total dispatches. An unbounded budget
     * ({@link Integer#MAX_VALUE}) is clamped to {@link #DEFAULT_MAX_REFINE_TURNS}
     * so the loop always terminates; explicit finite budgets are honoured as-is
     * (Correctness Invariant #3 — no unbounded growth).</p>
     *
     * <p><b>Verdict.</b> After each dispatch the registered evaluators run via
     * {@link #evaluate}. An empty evaluator set means "nothing to refine
     * against" — the first result is returned immediately. Otherwise the attempt
     * passes only when every evaluation {@link Evaluation#passed() passed}; on
     * failure the aggregated failing {@link Evaluation#reason() reasons} are
     * merged into the next call's args under {@link #REFINE_FEEDBACK_KEY}.</p>
     *
     * <p><b>Terminal paths.</b> On a passing verdict the passing result is
     * returned. On budget exhaustion the highest-scoring attempt is returned
     * (a successful result outranks a failed one at equal score), never a
     * half-completed state (Correctness Invariant #2). Cooperative cancellation
     * is honoured: an interrupt on the coordinating thread stops the loop at the
     * next turn boundary and returns the best attempt gathered so far.</p>
     *
     * <p>Implemented in terms of {@link #agent} and {@link #evaluate}, so
     * journaling / interception / governance decorators apply to every turn and
     * behaviour is identical across fleet wrappings (Correctness Invariant #7 —
     * Mode Parity).</p>
     *
     * @param call     the worker call to dispatch and refine; must not be {@code null}
     * @param maxTurns maximum total dispatch attempts; must be {@code >= 1}
     * @return the passing result, or the best/last attempt on exhaustion
     * @throws IllegalArgumentException if {@code maxTurns < 1}
     */
    default AgentResult refineUntil(AgentCall call, int maxTurns) {
        if (call == null) {
            return AgentResult.failure("refine", "",
                    "refineUntil() requires a non-null AgentCall",
                    java.time.Duration.ZERO);
        }
        if (maxTurns < 1) {
            throw new IllegalArgumentException("maxTurns must be >= 1, got: " + maxTurns);
        }
        // Clamp the unbounded sentinel to a concrete cap so the loop always
        // terminates; honour explicit finite budgets as the caller's choice.
        var budget = maxTurns == Integer.MAX_VALUE ? DEFAULT_MAX_REFINE_TURNS : maxTurns;

        var current = call;
        AgentResult best = null;
        var bestScore = Double.NEGATIVE_INFINITY;

        for (var turn = 1; turn <= budget; turn++) {
            // Cooperative cancellation — a caller that interrupts the
            // coordinating thread stops the loop at a turn boundary and returns
            // the best result gathered so far (Correctness Invariant #2).
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            var result = agent(current.agentName()).call(current.skill(), current.args());
            var evaluations = evaluate(result, current);

            // No evaluators registered — nothing to refine against, the first
            // dispatch is the answer.
            if (evaluations.isEmpty() || evaluations.stream().allMatch(Evaluation::passed)) {
                return result;
            }
            // Track the best-scoring attempt so an exhausted budget still returns
            // the closest result. Ties favour the later (more-refined) attempt,
            // unless doing so would downgrade a successful result to a failed one.
            var score = aggregateScore(evaluations);
            if (best == null || score > bestScore
                    || (score == bestScore && (result.success() || !best.success()))) {
                best = result;
                bestScore = score;
            }
            // Feed the aggregated failing feedback into the next attempt.
            current = withRefineFeedback(current, feedbackFrom(evaluations));
        }
        // Budget exhausted (or cancelled) with no passing verdict — return the
        // best attempt. `best` is only null if we were cancelled before the
        // first dispatch, in which case a synthetic failure is the terminal state.
        return best != null ? best
                : AgentResult.failure(call.agentName(), call.skill(),
                        "refineUntil() produced no result (cancelled before first dispatch)",
                        java.time.Duration.ZERO);
    }

    /** Mean evaluation score used to rank refinement attempts. */
    private static double aggregateScore(List<Evaluation> evaluations) {
        return evaluations.stream().mapToDouble(Evaluation::score).average().orElse(0.0);
    }

    /** Join the failing evaluations' reasons into a single feedback string. */
    private static String feedbackFrom(List<Evaluation> evaluations) {
        var sb = new StringBuilder();
        for (var eval : evaluations) {
            if (eval.passed()) {
                continue;
            }
            var reason = eval.reason();
            if (reason == null || reason.isBlank()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append("; ");
            }
            sb.append(reason);
        }
        return sb.toString();
    }

    /** Return a copy of {@code call} with {@code feedback} under {@link #REFINE_FEEDBACK_KEY}. */
    private static AgentCall withRefineFeedback(AgentCall call, String feedback) {
        var merged = new java.util.LinkedHashMap<>(call.args());
        merged.put(REFINE_FEEDBACK_KEY, feedback);
        return new AgentCall(call.agentName(), call.skill(), merged);
    }

    /**
     * Access the coordination journal for querying past events.
     * Returns {@link CoordinationJournal#NOOP} if journaling is not active.
     */
    default CoordinationJournal journal() {
        return CoordinationJournal.NOOP;
    }

    /**
     * Execute calls in parallel and return cancellable execution handles.
     * Unlike {@link #parallel}, this does not block — callers control when
     * to join and can cancel individual executions.
     *
     * <p>The map holds one handle per call, in call order, keyed by the
     * calls as given ({@code agent}, {@code agent#2}, ...). A fleet that decorates another one
     * forwards this method to it, so the decorated fleet's dispatch permits
     * and its own decoration apply, and cancelling a handle reaches the
     * worker running the call.</p>
     *
     * @param calls the calls to dispatch
     * @return map of agent name to execution handle
     */
    default Map<String, AgentExecution> parallelCancellable(AgentCall... calls) {
        var results = new java.util.LinkedHashMap<String, AgentExecution>();
        var nameCount = new java.util.HashMap<String, Integer>();
        for (var agentCall : calls) {
            var name = agentCall.agentName();
            var count = nameCount.merge(name, 1, Integer::sum);
            var key = count == 1 ? name : name + "#" + count;
            var proxy = agent(name);
            results.put(key, proxy.callWithHandle(agentCall.skill(), agentCall.args()));
        }
        return results;
    }

    /**
     * Fan out {@code calls} and return as soon as {@code rule} is satisfied or
     * can no longer be, cancelling every branch still running at that point:
     *
     * <pre>{@code
     * var g = fleet.parallel(Gather.first().within(Duration.ofSeconds(20)),
     *         fleet.call("fast-analyst", "assess", Map.of("q", q)),
     *         fleet.call("deep-analyst", "assess", Map.of("q", q)));
     * if (g.satisfied()) {
     *     session.send(g.accepted().getFirst().text());
     * }
     * }</pre>
     *
     * <p>Branches are dispatched through {@link #parallelCancellable}, so a
     * governed, journaled or permit-bounded fleet applies its interceptors,
     * journal and {@code maxParallel} permits to every branch; an interceptor's
     * deny is a failed branch. The gather owns the executions it starts and
     * cancels only those. A cancelled branch's worker is interrupted, which
     * stops a dispatch waiting on its transport; a runtime that ignores the
     * interrupt may finish in the background, but its result is discarded and
     * the branch is reported as superseded.</p>
     *
     * <p>The returned {@link Gathered} settles every branch. It is unsatisfied
     * when the rule became unsatisfiable (e.g. {@code AtLeast(3)} of three once
     * one branch failed), the rule's deadline expired, the run was cancelled
     * ({@link #isCancelled()}, e.g. the {@code @Prompt} turn of a
     * {@link #forTurn} fleet), or the calling thread was interrupted (its
     * interrupt flag is restored). A run already cancelled dispatches nothing.
     * {@link AgentProxy#stream} is never used by a gather.</p>
     *
     * @param rule  when the fan-out is done
     * @param calls the calls to fan out; at least one
     * @return the settled outcome
     * @throws IllegalArgumentException if {@code calls} is empty or holds
     *         {@code null}, names an unknown agent, or {@code rule} is an
     *         {@link Gather.AtLeast} asking more than {@code calls.length}
     */
    default Gathered parallel(Gather rule, AgentCall... calls) {
        return GatherRun.gather(this, rule, calls);
    }

    /**
     * Whether the run this fleet works for was cancelled: a fleet given a
     * cancellation through {@link #withCancellation} (or {@link #forTurn})
     * answers it here. Default {@code false}; a fleet that decorates another
     * one answers for it.
     *
     * @return whether nothing more may be delegated for this run
     */
    default boolean isCancelled() {
        return false;
    }

    /**
     * Returns a snapshot of fleet health — agent availability, circuit breaker
     * state, and recent failure counts. Streamable to clients for live dashboards.
     *
     * @return current fleet health snapshot
     */
    default FleetHealth health() {
        var agents = new java.util.LinkedHashMap<String, FleetHealth.AgentHealth>();
        for (var proxy : agents()) {
            var circuitState = proxy instanceof ResilientAgentProxy rp
                    ? rp.circuitBreaker().state() : null;
            agents.put(proxy.name(), new FleetHealth.AgentHealth(
                    proxy.name(), proxy.isAvailable(), circuitState, 0));
        }
        return new FleetHealth(agents, java.time.Instant.now());
    }

    /**
     * Returns a new fleet instance with an additional {@link AgentActivityListener}.
     * Use this in {@code @Prompt} methods to wire per-session streaming:
     *
     * <pre>{@code
     * @Prompt
     * public void onPrompt(String message, AgentFleet fleet, StreamingSession session) {
     *     var liveFleet = fleet.withActivityListener(new StreamingActivityListener(session));
     *     var result = liveFleet.agent("weather").call("forecast", Map.of("city", "Montreal"));
     *     session.send(result.text());
     *     session.complete();
     * }
     * }</pre>
     *
     * @param listener the additional listener for this scope
     * @return a new fleet instance with the listener added
     */
    default AgentFleet withActivityListener(AgentActivityListener listener) {
        return this;
    }

    /**
     * Returns a fleet view whose child dispatches carry {@code parentRunId} as
     * the coordinator's tape run id ({@code atmosphere.tape.parentRunId}) on
     * each outgoing wire message. The dispatched agent's tape run records it as
     * its parent run, so the whole multi-agent coordination can be replayed as
     * a tree. Call it in a {@code @Prompt} with the coordinator's own run id:
     *
     * <pre>{@code
     * var teamFleet = fleet.withParentRun(session.runId().orElse(null));
     * var results = teamFleet.parallel(...);
     * }</pre>
     *
     * <p>A {@code null}/blank id returns {@code this}. Default returns
     * {@code this} for fleets that don't propagate a parent run.</p>
     *
     * @param parentRunId the coordinator's tape run id, or {@code null}
     * @return a fleet view that stamps the parent run on each dispatch
     */
    default AgentFleet withParentRun(String parentRunId) {
        return this;
    }

    /**
     * Returns a view of this fleet that delegates nothing once
     * {@code cancelled} answers {@code true}: every later call, parallel
     * fan-out, pipeline step or route answers failed {@link AgentResult}s
     * without dispatching. Default returns {@code this}.
     *
     * @param cancelled whether the run this fleet works for was cancelled
     * @return the cancellable view
     */
    default AgentFleet withCancellation(java.util.function.BooleanSupplier cancelled) {
        return this;
    }

    /**
     * The fleet one {@code @Prompt} turn receives: this fleet, delegating
     * nothing once the turn is cancelled
     * ({@link org.atmosphere.ai.StreamingSession#isTurnCancelled()}) — an
     * operator's cancel, the prompter gone, the idle sweep.
     *
     * <p>When the turn belongs to a durable run (its session carries a
     * {@link org.atmosphere.ai.resume.DurableRunContext} over a real
     * {@link org.atmosphere.ai.resume.EffectJournal}), each call the fleet
     * delegates — {@link AgentProxy#call}, {@link AgentProxy#callAsync},
     * {@link AgentProxy#callWithHandle} and each branch of {@link #parallel},
     * {@link #parallelCancellable}, a gather, {@link #pipeline} and
     * {@link #route} — is recorded as a step of the run, and a resumed turn
     * takes a step already committed from the journal instead of calling the
     * agent again. {@link AgentProxy#stream} and the evaluators stay live.</p>
     *
     * <p>The human gates of a plan this view {@link #execute executes} ask the
     * application's desk bound to the turn; that desk never parks the turn's
     * durable run, which only the view {@link #forPromptTurn} returns may.</p>
     */
    @Override
    default AgentFleet forTurn(org.atmosphere.ai.StreamingSession session) {
        return bindTurn(session, false);
    }

    /**
     * {@link #forTurn}, bound on the turn's {@code @Prompt} thread: what the
     * {@code @Prompt} parameter binding passes. The human gates of a plan this
     * view {@link #execute executes} on that thread may park the turn's
     * durable run.
     */
    @Override
    default AgentFleet forPromptTurn(org.atmosphere.ai.StreamingSession session) {
        return bindTurn(session, true);
    }

    private AgentFleet bindTurn(org.atmosphere.ai.StreamingSession session, boolean promptThread) {
        if (session == null) {
            return this;
        }
        var base = withCancellation(session::isTurnCancelled);
        var support = base.planSupport();
        var bound = promptThread ? support.forPromptTurn(session) : support.forTurn(session);
        if (bound != support) {
            base = base.withPlanSupport(bound);
        }
        return DurableTurnFleet.forTurn(base, session);
    }

    /**
     * What {@link #execute} needs from the application that owns this fleet:
     * its plan policy, its verifier chain and its human desk. A fleet built by
     * the coordinator processor answers its application's; a fleet that
     * decorates another one answers the decorated fleet's. Default
     * {@link org.atmosphere.coordinator.plan.PlanSupport#none()}.
     *
     * @return the plan support, never {@code null}
     */
    default org.atmosphere.coordinator.plan.PlanSupport planSupport() {
        return org.atmosphere.coordinator.plan.PlanSupport.none();
    }

    /**
     * A view of this fleet whose {@link #planSupport()} is {@code support};
     * a fleet that decorates another one keeps its decoration. Default
     * returns {@code this}: a fleet that keeps no plan support ignores it.
     *
     * @param support the plan support
     * @return the view
     */
    default AgentFleet withPlanSupport(org.atmosphere.coordinator.plan.PlanSupport support) {
        return this;
    }

    /**
     * Verify {@code plan} and run it on this fleet, with this fleet's
     * application policy: {@link #execute(org.atmosphere.verifier.ast.Workflow, Map,
     * org.atmosphere.ai.StreamingSession, org.atmosphere.verifier.policy.Policy)}
     * with the policy the application published, if any, whose allowlist
     * narrows this fleet's agents: a delegate is allowed only when that
     * policy allows {@code agent.skill} or {@code agent.*} and the agent is
     * one of {@link #agents()}. With no application policy, every agent of
     * this fleet is allowed ({@code agent.*} for each name of
     * {@link #agents()}, an optional agent that is absent included) and the
     * control flow is
     * {@link org.atmosphere.verifier.policy.ControlFlowMode#LINEAR_ONLY}, so a
     * plan with a conditional is refused; pass a policy to admit one.
     *
     * @param plan    the plan
     * @param input   the caller's input, the plan's {@code input} binding
     * @param session the turn's session, or {@code null}
     * @return how the plan ended
     */
    default org.atmosphere.coordinator.plan.PlanOutcome execute(
            org.atmosphere.verifier.ast.Workflow plan, Map<String, Object> input,
            org.atmosphere.ai.StreamingSession session) {
        return execute(plan, input, session, FleetPlanExecutor.defaultPolicy(this, planSupport()));
    }

    /**
     * Run the plan this fleet's coordinator declared under {@code name} (an
     * {@code @Orchestration} method, verified when the coordinator
     * registered): {@link #execute(org.atmosphere.verifier.ast.Workflow, Map,
     * org.atmosphere.ai.StreamingSession, org.atmosphere.verifier.policy.Policy)}
     * with this fleet's default policy in the plan's control-flow mode. The
     * plan is verified again before anything is dispatched. A name this fleet
     * has no plan for dispatches nothing and ends not completed, with
     * {@code failedStep == null}.
     *
     * @param name    the plan's name
     * @param input   the caller's input, the plan's {@code input} binding
     * @param session the turn's session, or {@code null}
     * @return how the plan ended
     */
    default org.atmosphere.coordinator.plan.PlanOutcome execute(
            String name, Map<String, Object> input, org.atmosphere.ai.StreamingSession session) {
        return FleetPlanExecutor.runNamed(this, name, input, session);
    }

    /**
     * Verify {@code plan} against {@code policy} and run it on this fleet.
     *
     * <p>The plan is verified before anything is dispatched, on every call,
     * by the verifier chain of {@link #planSupport()} (the
     * {@link org.atmosphere.verifier.spi.PlanVerifier}s on the class path);
     * an empty chain refuses every plan. A refused plan, a plan naming an
     * agent that is not in this fleet, or a plan holding a tool call (which
     * {@code WorkflowExecutor} runs, not a fleet) dispatches nothing and ends
     * not completed, with {@code failedStep == null} and the reasons in
     * {@code reason}.</p>
     *
     * <p>The steps then run in order on this fleet, the outermost one the
     * {@code @Prompt} method received, so its governance interceptors,
     * journal, {@code maxParallel} permits, turn cancellation and durable
     * steps apply to each dispatch:</p>
     * <ul>
     *   <li>a delegate is {@code agent(name).call(skill, args)}, its
     *       {@link org.atmosphere.verifier.ast.SymRef} arguments resolved
     *       against the bindings so far; it binds the result text, and a
     *       failed result stops the plan. An agent that is not available
     *       stops the plan without being called ({@code agent x unavailable}),
     *       unless the call is a step an earlier drive of the durable run
     *       committed, which replays;</li>
     *   <li>a fan-out is {@link #parallel(Gather, AgentCall...)} with the
     *       matching rule; a {@code firstWhere} condition reads
     *       {@code success}, {@code text}, {@code agent}, {@code skill} and,
     *       when the text is JSON, {@code text.<field>}, and a condition that
     *       cannot be evaluated is not satisfied. It binds a map of each
     *       accepted branch's binding to its text, in branch order; an
     *       unsatisfied gather stops the plan. The branch of an agent that is
     *       not available is not dispatched and counts as failed: the others
     *       run unless it already leaves the rule unsatisfiable. In a durable
     *       run every branch is gathered on every drive, so a committed
     *       branch replays even when its agent is no longer available, and
     *       only a branch that would be dispatched live fails for it;</li>
     *   <li>a conditional evaluates its predicate over the bindings and runs
     *       one arm;</li>
     *   <li>a human gate asks the desk bound to the turn a yes/no question
     *       keyed after the step's label path; only a {@code true} answer goes
     *       on. A refusal, a declined, expired or withdrawn question, or no
     *       desk at all stops the plan: a gate fails closed. On the desk the
     *       {@code @Prompt} thread received, a long question may park the
     *       turn's durable run; the turn's body then runs again from its
     *       start, and every step before the gate is replayed from the run's
     *       journal.</li>
     * </ul>
     *
     * <p>At most 256 calls are dispatched
     * per run of a plan, each fan-out branch counting as one; the step that
     * would dispatch more stops the plan before dispatching any of them.</p>
     *
     * <p>Each step records {@code StepEntered} when it starts and
     * {@code StepSettled} when it ends in {@link #journal()}. In a durable run,
     * each attempt at a step is also marked in the run's effect journal
     * ({@link org.atmosphere.ai.resume.EffectKind#PLAN_STEP}), pending once
     * its {@code StepEntered} is journaled, so a drive of the run that runs
     * the step again journals only what no earlier drive did: nothing for a
     * step an earlier drive settled, only the {@code StepSettled} of an
     * attempt an earlier drive entered and never settled (a gate that parked
     * the run), and a new attempt, with both events, for a step an earlier
     * drive settled failed or that a crash stopped before its marker was
     * written. A step whose marker cannot be written (the run's lease lost, a
     * full journal) is journaled as if the run were not durable.</p>
     *
     * <p>A run whose turn is cancelled runs no step live: a step an earlier
     * drive of the durable run committed still replays, and the first step
     * that would run live stops the plan ({@code the run was cancelled}).</p>
     *
     * @param plan    the plan
     * @param input   the caller's input, the plan's {@code input} binding
     * @param session the turn's session, or {@code null}: a fleet already
     *                bound to a turn ({@link #forTurn}, {@link #forPromptTurn})
     *                runs the plan on that turn; one bound to none is bound to
     *                this session's turn with {@link #forTurn} (its
     *                cancellation, its durable run, the desk bound to it, which
     *                never parks the turn) before the plan runs
     * @param policy  the policy the plan is verified against
     * @return how the plan ended; never throws for a step that fails
     */
    default org.atmosphere.coordinator.plan.PlanOutcome execute(
            org.atmosphere.verifier.ast.Workflow plan, Map<String, Object> input,
            org.atmosphere.ai.StreamingSession session, org.atmosphere.verifier.policy.Policy policy) {
        return FleetPlanExecutor.run(this, plan, input, session, policy);
    }

    /**
     * The fleet a durable turn receives ({@link #forTurn}) records each call
     * it delegates as an {@link org.atmosphere.ai.resume.EffectKind#AGENT_CALL}
     * step, and each step of a plan it {@link #execute executes} as an
     * {@link org.atmosphere.ai.resume.EffectKind#PLAN_STEP} marker; when its
     * {@link #planSupport()} has a desk, the answer to each human gate of a
     * plan is a {@link org.atmosphere.ai.resume.EffectKind#HUMAN_INPUT} step.
     */
    @Override
    default java.util.Set<org.atmosphere.ai.resume.EffectKind> durableSteps() {
        if (planSupport().hasDesk()) {
            return java.util.Set.of(org.atmosphere.ai.resume.EffectKind.AGENT_CALL,
                    org.atmosphere.ai.resume.EffectKind.PLAN_STEP,
                    org.atmosphere.ai.resume.EffectKind.HUMAN_INPUT);
        }
        return java.util.Set.of(org.atmosphere.ai.resume.EffectKind.AGENT_CALL,
                org.atmosphere.ai.resume.EffectKind.PLAN_STEP);
    }

    /**
     * Wrap this fleet with a {@link FleetInterceptor} that evaluates every
     * dispatch before it leaves the coordinator. Multiple interceptors
     * compose through chained calls — the most recently added runs last,
     * and any non-{@code Proceed} decision short-circuits the chain.
     *
     * <p>Governance wiring example — scope check at the agent-to-agent
     * boundary:</p>
     * <pre>{@code
     * var governed = fleet
     *     .withInterceptor(call -> policy.evaluate(
     *             PolicyContext.preAdmission(
     *                     new AiRequest(call.skill() + " " + call.args(), ...)))
     *         instanceof PolicyDecision.Deny deny
     *             ? FleetInterceptor.Decision.deny(deny.reason())
     *             : FleetInterceptor.Decision.proceed());
     * var result = governed.agent("research").call("web_search", args);
     * }</pre>
     *
     * @param interceptor the per-dispatch gate; denial yields a synthetic
     *                    failed {@link AgentResult}, rewrite forwards a
     *                    modified call, proceed admits unchanged
     * @return a new fleet instance with the interceptor added
     */
    default AgentFleet withInterceptor(FleetInterceptor interceptor) {
        if (interceptor == null) {
            throw new IllegalArgumentException("interceptor must not be null");
        }
        if (this instanceof InterceptingAgentFleet existing) {
            var combined = new java.util.ArrayList<>(existing.interceptors());
            combined.add(interceptor);
            return new InterceptingAgentFleet(existing.unwrap(), combined);
        }
        return new InterceptingAgentFleet(this, java.util.List.of(interceptor));
    }
}
