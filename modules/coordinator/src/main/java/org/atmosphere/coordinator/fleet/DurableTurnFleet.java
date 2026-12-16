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

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.coordinator.evaluation.Evaluation;
import org.atmosphere.coordinator.journal.CoordinationJournal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The fleet a {@code @Prompt} turn of a durable run receives
 * ({@link AgentFleet#forTurn}): every call it delegates to an agent is a step
 * of the run, recorded in the run's {@link EffectJournal} as an
 * {@link EffectKind#AGENT_CALL} effect. A resumed turn that makes the same call
 * again takes the committed result from the journal instead of calling the
 * agent, and emits an {@code agent-step} event named {@code replayed}.
 *
 * <p>A step is keyed by the agent, the skill, the canonical arguments and the
 * occurrence of that call in the run, so identical calls get ordinals 0, 1, 2.
 * The ordinals of a fan-out's branches are taken on the calling thread, in call
 * order, before any branch is dispatched. A body whose calls change between
 * drives therefore makes new steps. The run's principal is part of the step's
 * digest, a defense-in-depth guard: a recorded step whose principal differs
 * runs live, logged at WARN, and its record is left as it is.</p>
 *
 * <p>Only a successful result is committed, once it is the result the caller
 * sees: a failed call is marked failed and a branch cancelled or superseded
 * before it ended (a gather's loser) is never committed, so all of them run
 * again on resume. A step the journal cannot record (its per-run cap, a lost
 * lease, arguments that are not JSON) runs live, unrecorded, logged at WARN.
 * {@link AgentProxy#stream} and the fleet's evaluators are always live.</p>
 *
 * <p>This fleet stays the outermost layer: the {@code with*} views wrap the
 * delegate's view again, so interceptors, journaling and activity listeners
 * added by the {@code @Prompt} body sit beneath it.</p>
 */
final class DurableTurnFleet implements AgentFleet {

    private static final Logger logger = LoggerFactory.getLogger(DurableTurnFleet.class);

    /** How often a blocking fan-out looks at the run's cancellation while it waits. */
    private static final long CANCEL_POLL_MS = 50;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AgentFleet delegate;
    private final DurableRunContext context;
    private final StreamingSession session;

    DurableTurnFleet(AgentFleet delegate, DurableRunContext context, StreamingSession session) {
        this.delegate = delegate;
        this.context = context;
        this.session = session;
    }

    /**
     * {@code base} for a turn of {@code session}: wrapped in a durable turn
     * fleet when the session's run is durable, else {@code base} itself.
     */
    static AgentFleet forTurn(AgentFleet base, StreamingSession session) {
        var context = DurableRunContext.of(session);
        if (context == null || context.journal() == EffectJournal.NOOP) {
            return base;
        }
        return new DurableTurnFleet(base, context, session);
    }

    AgentFleet delegate() {
        return delegate;
    }

    // --- Views: the durable layer stays outermost ---

    private AgentFleet rewrap(AgentFleet view) {
        return view == delegate ? this : new DurableTurnFleet(view, context, session);
    }

    /** The durable scope of the run this turn belongs to. */
    DurableRunContext context() {
        return context;
    }

    @Override
    public AgentFleet forTurn(StreamingSession turn) {
        return this;
    }

    @Override
    public AgentFleet forPromptTurn(StreamingSession turn) {
        return this;
    }

    @Override
    public org.atmosphere.coordinator.plan.PlanSupport planSupport() {
        return delegate.planSupport();
    }

    @Override
    public AgentFleet withPlanSupport(org.atmosphere.coordinator.plan.PlanSupport support) {
        return rewrap(delegate.withPlanSupport(support));
    }

    @Override
    public AgentFleet withActivityListener(AgentActivityListener listener) {
        return rewrap(delegate.withActivityListener(listener));
    }

    @Override
    public AgentFleet withParentRun(String parentRunId) {
        return rewrap(delegate.withParentRun(parentRunId));
    }

    @Override
    public AgentFleet withCancellation(BooleanSupplier cancelled) {
        return rewrap(delegate.withCancellation(cancelled));
    }

    @Override
    public AgentFleet withInterceptor(FleetInterceptor interceptor) {
        return rewrap(delegate.withInterceptor(interceptor));
    }

    // --- Read surface: the delegate's ---

    @Override
    public List<AgentProxy> agents() {
        return delegate.agents();
    }

    @Override
    public List<AgentProxy> available() {
        return delegate.available();
    }

    @Override
    public AgentCall call(String agentName, String skill, Map<String, Object> args) {
        return delegate.call(agentName, skill, args);
    }

    @Override
    public boolean isCancelled() {
        return delegate.isCancelled();
    }

    @Override
    public CoordinationJournal journal() {
        return delegate.journal();
    }

    @Override
    public List<Evaluation> evaluate(AgentResult result, AgentCall originalCall) {
        return delegate.evaluate(result, originalCall);
    }

    @Override
    public FleetHealth health() {
        return delegate.health();
    }

    // --- Memoized delegation ---

    @Override
    public AgentProxy agent(String name) {
        return new DurableAgentProxy(delegate.agent(name), this);
    }

    /**
     * Fans out through {@link #parallelCancellable}, so each branch is
     * committed as soon as it ends, and waits for every branch. A wait the
     * run's cancellation or an interrupt ends cancels the branches still
     * running and reports them cancelled.
     */
    @Override
    public Map<String, AgentResult> parallel(AgentCall... calls) {
        var handles = parallelCancellable(calls);
        var results = new LinkedHashMap<String, AgentResult>();
        String stop = null;
        for (var entry : handles.entrySet()) {
            var execution = entry.getValue();
            if (stop != null) {
                results.put(entry.getKey(), cancel(execution, stop));
                continue;
            }
            if (execution instanceof AgentExecution.Done done) {
                results.put(entry.getKey(), done.result());
                continue;
            }
            var running = (AgentExecution.Running) execution;
            AgentResult result = null;
            var ended = false;
            while (!ended) {
                if (Thread.currentThread().isInterrupted()) {
                    stop = "the calling thread was interrupted";
                    break;
                }
                if (isCancelled()) {
                    stop = "the run was cancelled";
                    break;
                }
                try {
                    result = running.future().get(CANCEL_POLL_MS, TimeUnit.MILLISECONDS);
                    ended = true;
                } catch (TimeoutException e) {
                    // still running: look at the cancellation again
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    stop = "the calling thread was interrupted";
                    break;
                } catch (CancellationException e) {
                    result = AgentResult.failure(running.agentName(), running.skill(), "Cancelled",
                            Duration.between(running.startedAt(), Instant.now()));
                    ended = true;
                } catch (ExecutionException e) {
                    var cause = e.getCause() != null ? e.getCause() : e;
                    result = AgentResult.failure(running.agentName(), running.skill(),
                            "Parallel call failed: " + cause.getMessage(),
                            Duration.between(running.startedAt(), Instant.now()));
                    ended = true;
                }
            }
            if (!ended) {
                result = cancel(execution, stop);
            } else if (result == null) {
                result = AgentResult.failure(running.agentName(), running.skill(), "No result",
                        Duration.between(running.startedAt(), Instant.now()));
            }
            results.put(entry.getKey(), result);
        }
        return results;
    }

    private static AgentResult cancel(AgentExecution execution, String reason) {
        return switch (execution) {
            case AgentExecution.Done done -> done.result();
            case AgentExecution.Running running -> {
                running.cancel();
                if (running.future().isDone() && !running.future().isCancelled()) {
                    // Finished before the cancel reached it: its own result stands.
                    yield running.join(Duration.ZERO);
                }
                yield AgentResult.failure(running.agentName(), running.skill(),
                        "Cancelled: " + reason, Duration.between(running.startedAt(), Instant.now()));
            }
        };
    }

    /**
     * A branch whose step is committed is {@link AgentExecution.Done} with the
     * recorded result; the others are dispatched together through the
     * delegate's own {@code parallelCancellable}. Each dispatched branch is
     * committed when it ends successfully, unless its handle was cancelled
     * first; a cancel of its handle reaches the delegate's.
     */
    @Override
    public Map<String, AgentExecution> parallelCancellable(AgentCall... calls) {
        return dispatch(null, calls);
    }

    /**
     * Gathers through {@link #parallelCancellable}, except that a resumed
     * gather whose replayed branches satisfy {@code rule} on their own
     * dispatches none of the others: they are superseded, as the first drive's
     * losers were, without reaching their agents again. A {@code FirstWhere}
     * condition is evaluated once per result, so the gather sees the verdict
     * that decided not to dispatch.
     */
    @Override
    public Gathered parallel(Gather rule, AgentCall... calls) {
        var decided = rule instanceof Gather.FirstWhere where
                ? new Gather.FirstWhere(once(where.condition()), where.deadline()) : rule;
        return GatherRun.gather(this, decided, dispatched -> dispatch(decided, dispatched), calls);
    }

    /**
     * {@link #parallel(Gather, AgentCall...)} for a drive whose run is
     * cancelled, which runs nothing live: each branch whose step is committed
     * replays, every other one is a failed result that is neither dispatched
     * nor recorded, and the rule decides over those results. The plan of a
     * cancelled turn uses it to replay a fan-out an earlier drive committed.
     */
    Gathered replayCommitted(Gather rule, AgentCall... calls) {
        var decided = rule instanceof Gather.FirstWhere where
                ? new Gather.FirstWhere(once(where.condition()), where.deadline()) : rule;
        return GatherRun.gather(this, () -> false, decided, this::replayOnly, calls);
    }

    private Map<String, AgentExecution> replayOnly(AgentCall... calls) {
        var keys = resultKeys(calls);
        var result = new LinkedHashMap<String, AgentExecution>();
        for (int i = 0; i < calls.length; i++) {
            var call = calls[i];
            // Every ordinal is taken, in call order, as a live gather takes them.
            var replayed = lookup(call.agentName(), call.skill(), call.args()).replayed();
            result.put(keys.get(i), new AgentExecution.Done(call.agentName(), replayed != null ? replayed
                    : AgentResult.failure(call.agentName(), call.skill(), "the run was cancelled", Duration.ZERO)));
        }
        return result;
    }

    /** The keys {@link AgentFleet#parallel(AgentCall...)} gives these calls, in call order. */
    private static List<String> resultKeys(AgentCall... calls) {
        var keys = new ArrayList<String>(calls.length);
        var nameCount = new HashMap<String, Integer>();
        for (var call : calls) {
            var count = nameCount.merge(call.agentName(), 1, Integer::sum);
            keys.add(count == 1 ? call.agentName() : call.agentName() + "#" + count);
        }
        return keys;
    }

    /** {@code condition}, evaluated at most once per result (a throw included) for one gather. */
    private static Predicate<AgentResult> once(Predicate<AgentResult> condition) {
        var verdicts = new IdentityHashMap<AgentResult, Object>();
        return result -> {
            Object verdict;
            synchronized (verdicts) {
                verdict = verdicts.get(result);
                if (verdict == null) {
                    try {
                        verdict = condition.test(result);
                    } catch (RuntimeException e) {
                        verdict = e;
                    }
                    verdicts.put(result, verdict);
                }
            }
            if (verdict instanceof RuntimeException e) {
                throw e;
            }
            return (Boolean) verdict;
        };
    }

    private Map<String, AgentExecution> dispatch(Gather rule, AgentCall... calls) {
        var keys = resultKeys(calls);
        // Every ordinal is taken here, on the calling thread, in call order.
        var steps = new ArrayList<Step>(calls.length);
        var replayed = new ArrayList<AgentResult>();
        for (var call : calls) {
            var step = lookup(call.agentName(), call.skill(), call.args());
            steps.add(step);
            if (step.replayed() != null) {
                replayed.add(step.replayed());
            }
        }
        if (rule != null && replayed.size() < calls.length
                && GatherRun.satisfiedBy(rule, calls.length, replayed)) {
            // The gather is decided by its replayed branches: the others are
            // handed back unstarted, for the gather to supersede.
            var result = new LinkedHashMap<String, AgentExecution>();
            for (int i = 0; i < calls.length; i++) {
                var step = steps.get(i);
                result.put(keys.get(i), step.replayed() != null
                        ? new AgentExecution.Done(calls[i].agentName(), step.replayed())
                        : new AgentExecution.Running(calls[i].agentName(), calls[i].skill(), Instant.now(),
                                new CompletableFuture<>()));
            }
            return result;
        }
        var missed = new ArrayList<Integer>();
        for (int i = 0; i < calls.length; i++) {
            if (steps.get(i).replayed() == null) {
                steps.set(i, record(steps.get(i)));
                missed.add(i);
            }
        }
        Map<String, AgentExecution> started = Map.of();
        if (!missed.isEmpty()) {
            var dispatched = new AgentCall[missed.size()];
            for (int j = 0; j < dispatched.length; j++) {
                dispatched[j] = calls[missed.get(j)];
            }
            try {
                started = delegate.parallelCancellable(dispatched);
            } catch (RuntimeException e) {
                for (var i : missed) {
                    abandon(steps.get(i), String.valueOf(e.getMessage()));
                }
                throw e;
            }
            if (started.size() != dispatched.length) {
                started.values().forEach(DurableTurnFleet::cancelIfRunning);
                for (var i : missed) {
                    abandon(steps.get(i), "no handle for the call");
                }
                throw new IllegalStateException("Wrapped fleet returned " + started.size()
                        + " handle(s) for " + dispatched.length + " call(s)");
            }
        }
        var handles = started.values().iterator();
        var result = new LinkedHashMap<String, AgentExecution>();
        for (int i = 0; i < calls.length; i++) {
            var step = steps.get(i);
            if (step.replayed() != null) {
                result.put(keys.get(i), new AgentExecution.Done(calls[i].agentName(), step.replayed()));
            } else {
                result.put(keys.get(i), settleOnEnd(step, handles.next()));
            }
        }
        return result;
    }

    private static void cancelIfRunning(AgentExecution execution) {
        if (execution instanceof AgentExecution.Running running) {
            running.cancel();
        }
    }

    /** Runs the steps one after the other through this fleet's proxies, chaining {@code _previous_result}. */
    @Override
    public AgentResult pipeline(AgentCall... calls) {
        AgentResult last = null;
        for (var agentCall : calls) {
            var args = agentCall.args();
            if (last != null) {
                var merged = new LinkedHashMap<>(args);
                merged.put("_previous_result", last.text());
                args = Map.copyOf(merged);
            }
            last = agent(agentCall.agentName()).call(agentCall.skill(), args);
            if (!last.success()) {
                return last;
            }
        }
        if (last == null) {
            throw new IllegalArgumentException("pipeline requires at least one call");
        }
        return last;
    }

    /** Evaluates the routes on this fleet, so the call a route makes is a step too. */
    @Override
    public AgentResult route(AgentResult input, Consumer<RoutingSpec> spec) {
        var routing = new RoutingSpec();
        spec.accept(routing);
        return routing.evaluate(input, this).result();
    }

    // --- The memo ---

    /**
     * One delegated call of the turn: its key and digest when the journal
     * records it, or the result recorded for it when it is replayed.
     * {@code key == null} and {@code replayed == null} is a call that runs
     * live and is not recorded.
     */
    record Step(String agentName, String skill, String key, String digest, AgentResult replayed) {

        static Step live(String agentName, String skill) {
            return new Step(agentName, skill, null, null, null);
        }
    }

    /**
     * Takes the call's ordinal, then either finds its committed result (a
     * replay hit, emitted as {@code replayed}) or records it pending before it
     * is dispatched. Never throws for a journal that cannot record it: the
     * call then runs live.
     */
    Step prepare(String agentName, String skill, Map<String, Object> args) {
        return record(lookup(agentName, skill, args));
    }

    /**
     * Takes the call's ordinal and finds its committed result: a replay hit,
     * emitted as {@code replayed}, a step to {@link #record} before it is
     * dispatched, or a live call when the journal cannot record it.
     */
    private Step lookup(String agentName, String skill, Map<String, Object> args) {
        String canonicalArgs;
        try {
            canonicalArgs = EffectKeys.canonicalJson(args);
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: arguments of agent '{}' skill '{}' are not JSON ({}); "
                    + "the call runs live and is not recorded", context.runId(), agentName, skill, e.toString());
            return Step.live(agentName, skill);
        }
        var runId = context.runId();
        var journal = context.journal();
        var discriminator = agentName + "\0" + skill + "\0" + canonicalArgs;
        var occurrence = context.nextOccurrence(EffectKind.AGENT_CALL, discriminator);
        var key = EffectKeys.step(runId, EffectKind.AGENT_CALL, discriminator, occurrence);
        var digest = EffectKeys.sha256Hex(agentName, skill, canonicalArgs, context.userId());
        try {
            var hit = journal.lookupCommitted(runId, key);
            if (hit.isPresent()) {
                if (!digest.equals(hit.get().requestDigest())) {
                    // The key fixes agent, skill and arguments: only the principal can differ.
                    // Never replay another principal's step, never overwrite it.
                    logger.warn("Durable run {}: agent '{}' skill '{}' (occurrence {}) was recorded for "
                            + "another principal; the call runs live and is not recorded",
                            runId, agentName, skill, occurrence);
                    return Step.live(agentName, skill);
                }
                var replayed = decode(hit.get().resultPayload());
                if (replayed == null) {
                    logger.warn("Durable run {}: the recorded result of agent '{}' skill '{}' "
                            + "(occurrence {}) cannot be read; the call runs live and is not recorded",
                            runId, agentName, skill, occurrence);
                    return Step.live(agentName, skill);
                }
                emitReplayed(replayed, occurrence);
                return new Step(agentName, skill, key, digest, replayed);
            }
            return new Step(agentName, skill, key, digest, null);
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: the step of agent '{}' skill '{}' could not be looked up ({}); "
                    + "the call runs live", runId, agentName, skill, e.toString());
            return Step.live(agentName, skill);
        }
    }

    /** Records a looked-up step pending before it is dispatched; a live call when it cannot. */
    private Step record(Step step) {
        if (step.key() == null || step.replayed() != null) {
            return step;
        }
        var runId = context.runId();
        var agentName = step.agentName();
        var skill = step.skill();
        try {
            if (!context.renewLease(context.leaseTtl())) {
                logger.warn("Durable run {}: its lease is held by another owner; agent '{}' skill '{}' "
                        + "runs live and is not recorded", runId, agentName, skill);
                return Step.live(agentName, skill);
            }
            context.journal().appendPending(runId, EffectKind.AGENT_CALL, step.key(), step.digest());
            return step;
        } catch (RejectedExecutionException e) {
            logger.warn("Durable run {}: the journal rejected the step of agent '{}' skill '{}' ({}); "
                    + "the call runs live and is not recorded", runId, agentName, skill, e.getMessage());
            return Step.live(agentName, skill);
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: the step of agent '{}' skill '{}' could not be recorded ({}); "
                    + "the call runs live", runId, agentName, skill, e.toString());
            return Step.live(agentName, skill);
        }
    }

    private void emitReplayed(AgentResult replayed, int occurrence) {
        if (session == null || session.isClosed()) {
            return;
        }
        try {
            session.emit(new AiEvent.AgentStep("replayed",
                    "Agent '" + replayed.agentName() + "' replayed from the run's journal",
                    Map.of("agent", replayed.agentName(),
                            "skill", replayed.skillId() != null ? replayed.skillId() : "",
                            "occurrence", occurrence)));
        } catch (RuntimeException e) {
            logger.debug("Durable run {}: replayed step not emitted", context.runId(), e);
        }
    }

    /**
     * Records the end of a dispatched step whose result is the one its caller
     * sees: committed when successful, marked failed otherwise. Nothing is
     * recorded once this drive no longer holds the run's lease: the node that
     * took the run over owns its record, and may be running the same step.
     */
    void settle(Step step, AgentResult result) {
        if (step.key() == null || step.replayed() != null) {
            return;
        }
        var runId = context.runId();
        var journal = context.journal();
        try {
            if (!holdsLease(step)) {
                return;
            }
            if (result == null || !result.success()) {
                journal.markFailed(runId, step.key(), result == null ? "no result" : String.valueOf(result.text()));
                return;
            }
            var payload = encode(result);
            if (payload == null) {
                journal.markFailed(runId, step.key(), "result cannot be recorded");
                return;
            }
            if (journal.lookupCommitted(runId, step.key()).isPresent()) {
                logger.warn("Durable run {}: the step of agent '{}' skill '{}' is committed already; "
                        + "its record is kept, not overwritten", runId, step.agentName(), step.skill());
                return;
            }
            journal.commit(runId, step.key(), payload);
        } catch (RuntimeException e) {
            if (context.ended()) {
                logger.debug("Durable run {}: agent '{}' skill '{}' ended after its drive ended; not recorded",
                        runId, step.agentName(), step.skill(), e);
                return;
            }
            // The call stands; only its record is lost, so a resume runs it again.
            logger.warn("Durable run {}: the end of agent '{}' skill '{}' could not be recorded ({}); "
                    + "a resume will call it again", runId, step.agentName(), step.skill(), e.toString());
        }
    }

    /** A recorded step that will not end with a result its caller sees: marked failed. */
    void abandon(Step step, String reason) {
        if (step.key() == null || step.replayed() != null) {
            return;
        }
        try {
            if (holdsLease(step)) {
                context.journal().markFailed(context.runId(), step.key(), reason);
            }
        } catch (RuntimeException e) {
            logger.debug("Durable run {}: abandoned step not marked failed", context.runId(), e);
        }
    }

    /**
     * Whether this drive still holds the run's lease, renewed for the step's
     * end; logged at WARN when it does not. A successful renewal holds the
     * lease for the run's lease time, longer than the record that follows.
     */
    private boolean holdsLease(Step step) {
        if (context.renewLease(context.leaseTtl())) {
            return true;
        }
        if (context.ended()) {
            // The body ended its drive before this step ended: the run is released, not taken over.
            logger.debug("Durable run {}: agent '{}' skill '{}' ended after its drive ended; not recorded",
                    context.runId(), step.agentName(), step.skill());
            return false;
        }
        logger.warn("Durable run {}: this drive lost the run's lease while agent '{}' skill '{}' ran; "
                + "its end is not recorded, the node holding the run records it",
                context.runId(), step.agentName(), step.skill());
        return false;
    }

    /**
     * The handle the caller gets for a dispatched step: it completes with the
     * dispatched call's outcome, and the step is committed only when the call
     * ended with a successful result before the handle was cancelled, so a
     * handle cancelled first (a superseded gather branch) is never committed.
     * A cancel of the handle reaches the dispatched call.
     *
     * <p>Whichever comes first owns the step: the call's end or a cancel of
     * the handle. The call's end records the step, then completes the handle,
     * on the thread that ended the call; a cancel arriving while it records is
     * refused ({@code cancel} returns {@code false}) and the handle completes
     * with the result, as {@link DurableAgentProxy#call} records first and then
     * returns. A caller that saw the result of {@code callAsync} or a fan-out
     * branch therefore finds its step recorded: a plan that parks or ends right
     * after a fan-out replays every branch it saw on the next drive.</p>
     */
    AgentExecution settleOnEnd(Step step, AgentExecution execution) {
        return switch (execution) {
            case AgentExecution.Done done -> {
                settle(step, done.result());
                yield done;
            }
            case AgentExecution.Running running -> new AgentExecution.Running(running.agentName(),
                    running.skill(), running.startedAt(), settleOnEnd(step, running.future()));
        };
    }

    CompletableFuture<AgentResult> settleOnEnd(Step step, CompletableFuture<AgentResult> inner) {
        var claimed = new AtomicBoolean();
        var outer = new CompletableFuture<AgentResult>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                // A cancel owns the step only if the call's end has not claimed it.
                return claimed.compareAndSet(false, true) && super.cancel(mayInterruptIfRunning);
            }
        };
        outer.whenComplete((r, t) -> {
            if (outer.isCancelled()) {
                inner.cancel(true);
            }
        });
        inner.whenComplete((result, error) -> {
            if (error == null) {
                // Whoever claims the handle first owns the step: the call's
                // end, or a cancel of the handle (a gather's loser superseded).
                if (claimed.compareAndSet(false, true) && !outer.isDone()) {
                    // Recorded before its caller sees it: committed when
                    // successful, marked failed (run again on resume) otherwise.
                    try {
                        settle(step, result);
                    } finally {
                        outer.complete(result);
                    }
                } else {
                    abandon(step, "Superseded: the handle was cancelled before the call ended");
                }
            } else {
                var cause = error instanceof CompletionException && error.getCause() != null
                        ? error.getCause() : error;
                abandon(step, cause instanceof CancellationException ? "Cancelled" : String.valueOf(cause));
                outer.completeExceptionally(cause);
            }
        });
        return outer;
    }

    // --- Result codec: explicit, null metadata values dropped ---

    static String encode(AgentResult result) {
        try {
            var node = JSON.createObjectNode();
            node.put("agentName", result.agentName());
            node.put("skillId", result.skillId());
            node.put("text", result.text());
            node.put("durationMs", result.duration() != null ? result.duration().toMillis() : 0L);
            node.put("success", result.success());
            var metadata = node.putObject("metadata");
            for (var entry : result.metadata().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    metadata.set(entry.getKey(), JSON.valueToTree(entry.getValue()));
                }
            }
            return JSON.writeValueAsString(node);
        } catch (RuntimeException e) {
            logger.debug("Agent result of '{}' is not recordable", result.agentName(), e);
            return null;
        }
    }

    static AgentResult decode(String payload) {
        if (payload == null) {
            return null;
        }
        try {
            var node = JSON.readTree(payload);
            if (!node.isObject() || !node.path("success").isBoolean()) {
                return null;
            }
            var metadata = new LinkedHashMap<String, Object>();
            var recorded = node.path("metadata");
            if (recorded.isObject()) {
                for (var entry : recorded.properties()) {
                    var value = toJava(entry.getValue());
                    if (value != null) {
                        metadata.put(entry.getKey(), value);
                    }
                }
            }
            return new AgentResult(textOf(node, "agentName"), textOf(node, "skillId"), textOf(node, "text"),
                    metadata, Duration.ofMillis(node.path("durationMs").asLong(0L)),
                    node.path("success").booleanValue());
        } catch (RuntimeException e) {
            logger.debug("Recorded agent result is not readable", e);
            return null;
        }
    }

    private static String textOf(JsonNode node, String field) {
        var value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static Object toJava(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        if (value.isObject()) {
            var map = new LinkedHashMap<String, Object>();
            for (var entry : value.properties()) {
                var converted = toJava(entry.getValue());
                if (converted != null) {
                    map.put(entry.getKey(), converted);
                }
            }
            return map;
        }
        if (value.isArray()) {
            var list = new ArrayList<Object>();
            for (var element : value) {
                var converted = toJava(element);
                if (converted != null) {
                    list.add(converted);
                }
            }
            return list;
        }
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        if (value.isNumber()) {
            return value.numberValue();
        }
        return value.asString();
    }
}
