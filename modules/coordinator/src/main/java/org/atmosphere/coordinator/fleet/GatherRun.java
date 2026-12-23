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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * The one gather algorithm behind {@link AgentFleet#parallel(Gather, AgentCall...)}.
 * It dispatches through the fleet's own {@link AgentFleet#parallelCancellable},
 * so every decorator (governance, journaling) and the fleet's dispatch permits
 * apply to each branch, waits on the branches' completions, and cancels the
 * branches still running once the rule is decided.
 */
final class GatherRun {

    private static final Logger logger = LoggerFactory.getLogger(GatherRun.class);

    /**
     * How often the wait looks at the run's cancellation and the calling
     * thread's interrupt between two branch completions. The run's
     * cancellation has no completion signal of its own to wait on.
     */
    private static final long CANCEL_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    private GatherRun() {
    }

    static Gathered gather(AgentFleet fleet, Gather rule, AgentCall... calls) {
        return gather(fleet, rule, fleet::parallelCancellable, calls);
    }

    /**
     * {@link #gather(AgentFleet, Gather, AgentCall...)} dispatching the
     * branches through {@code dispatch} instead of the fleet's
     * {@link AgentFleet#parallelCancellable}; it must return one handle per
     * call, keyed as {@code parallelCancellable} keys them.
     */
    static Gathered gather(AgentFleet fleet, Gather rule,
                           Function<AgentCall[], Map<String, AgentExecution>> dispatch, AgentCall... calls) {
        return gather(fleet, fleet::isCancelled, rule, dispatch, calls);
    }

    /**
     * {@link #gather(AgentFleet, Gather, Function, AgentCall...)} looking at
     * {@code cancelled} for the run's cancellation instead of the fleet's.
     */
    static Gathered gather(AgentFleet fleet, BooleanSupplier cancelled, Gather rule,
                           Function<AgentCall[], Map<String, AgentExecution>> dispatch, AgentCall... calls) {
        Objects.requireNonNull(rule, "rule");
        if (calls == null || calls.length == 0) {
            throw new IllegalArgumentException("parallel(Gather, ...) requires at least one AgentCall");
        }
        for (var call : calls) {
            if (call == null) {
                throw new IllegalArgumentException("parallel(Gather, ...) does not take a null AgentCall");
            }
        }
        if (rule instanceof Gather.AtLeast atLeast && atLeast.n() > calls.length) {
            throw new IllegalArgumentException("AtLeast(" + atLeast.n() + ") cannot be met by "
                    + calls.length + " call(s)");
        }
        // Resolve every agent before dispatching any, so an unknown agent fails
        // the gather before it starts work it would then have to abandon.
        for (var call : calls) {
            fleet.agent(call.agentName());
        }
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            return notDispatched(calls, cancelled.getAsBoolean()
                    ? "the run was cancelled" : "the calling thread was interrupted");
        }

        var start = System.nanoTime();
        var hasDeadline = rule.deadline() != null;
        var deadlineNanos = hasDeadline ? start + saturatedNanos(rule.deadline()) : 0L;
        var handles = dispatch.apply(calls);

        var completions = new LinkedBlockingQueue<String>();
        var pending = new LinkedHashSet<String>(handles.keySet());
        for (var entry : handles.entrySet()) {
            switch (entry.getValue()) {
                case AgentExecution.Done ignored -> completions.add(entry.getKey());
                case AgentExecution.Running running ->
                        running.future().whenComplete((r, t) -> completions.add(entry.getKey()));
            }
        }

        var settled = new HashMap<String, AgentResult>();
        var accepted = new ArrayList<AgentResult>();
        var needed = needed(rule, handles.size());
        var satisfied = false;
        var interrupted = false;
        String endReason = null;
        while (endReason == null) {
            if (pending.isEmpty()) {
                endReason = "every branch settled";
                break;
            }
            if (Thread.interrupted()) {
                interrupted = true;
                endReason = "the calling thread was interrupted";
                break;
            }
            if (cancelled.getAsBoolean()) {
                endReason = "the run was cancelled";
                break;
            }
            var remaining = hasDeadline ? deadlineNanos - System.nanoTime() : CANCEL_POLL_NANOS;
            if (remaining <= 0) {
                endReason = "the gather deadline of " + rule.deadline().toMillis() + "ms expired";
                break;
            }
            String key;
            try {
                key = completions.poll(Math.min(remaining, CANCEL_POLL_NANOS), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
                endReason = "the calling thread was interrupted";
                break;
            }
            if (key == null || !pending.remove(key)) {
                continue;
            }
            var result = resultOf(handles.get(key));
            settled.put(key, result);
            if (counts(rule, result)) {
                accepted.add(result);
            }
            if (accepted.size() >= needed) {
                satisfied = true;
                endReason = "the gather rule was satisfied";
            } else if (rule instanceof Gather.FirstWhere
                    ? pending.isEmpty()
                    : accepted.size() + pending.size() < needed) {
                endReason = "the gather rule can no longer be satisfied";
            }
        }

        var superseded = new LinkedHashSet<String>();
        for (var key : pending) {
            var execution = handles.get(key);
            if (execution instanceof AgentExecution.Running running && running.cancel()) {
                superseded.add(key);
                settled.put(key, AgentResult.failure(running.agentName(), running.skill(),
                        "Superseded: " + endReason,
                        Duration.between(running.startedAt(), Instant.now())));
            } else {
                // Finished before the cancel reached it: its own result stands.
                settled.put(key, resultOf(execution));
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        logger.debug("Gather {} over {} branch(es): satisfied={}, {}; superseded {}",
                rule.getClass().getSimpleName(), handles.size(), satisfied, endReason, superseded);

        var ordered = new LinkedHashMap<String, AgentResult>();
        for (var key : handles.keySet()) {
            ordered.put(key, settled.get(key));
        }
        return new Gathered(satisfied, accepted, ordered, superseded);
    }

    /**
     * Whether {@code results}, branches of a gather over {@code branches}
     * branches that ended already, satisfy {@code rule} on their own: as many
     * of them count toward it as it needs.
     */
    static boolean satisfiedBy(Gather rule, int branches, List<AgentResult> results) {
        var needed = needed(rule, branches);
        var accepted = 0;
        for (var result : results) {
            if (counts(rule, result) && ++accepted >= needed) {
                return true;
            }
        }
        return false;
    }

    /** How many accepted results satisfy {@code rule} over {@code branches} branches. */
    private static int needed(Gather rule, int branches) {
        return switch (rule) {
            case Gather.All ignored -> branches;
            case Gather.FirstSuccess ignored -> 1;
            case Gather.FirstWhere ignored -> 1;
            case Gather.AtLeast atLeast -> atLeast.n();
        };
    }

    /** Whether {@code result} counts toward {@code rule}. */
    private static boolean counts(Gather rule, AgentResult result) {
        return switch (rule) {
            case Gather.All ignored -> result.success();
            case Gather.FirstSuccess ignored -> result.success();
            case Gather.AtLeast ignored -> result.success();
            case Gather.FirstWhere where -> {
                try {
                    yield where.condition().test(result);
                } catch (RuntimeException e) {
                    logger.warn("FirstWhere condition threw for agent '{}'; counting it as not passing",
                            result.agentName(), e);
                    yield false;
                }
            }
        };
    }

    /** The result of an execution that has completed. */
    private static AgentResult resultOf(AgentExecution execution) {
        return switch (execution) {
            case AgentExecution.Done done -> done.result();
            case AgentExecution.Running running -> {
                var elapsed = Duration.between(running.startedAt(), Instant.now());
                if (running.future().isCancelled()) {
                    yield AgentResult.failure(running.agentName(), running.skill(), "Cancelled", elapsed);
                }
                try {
                    yield running.future().join();
                } catch (CompletionException e) {
                    var cause = e.getCause() != null ? e.getCause() : e;
                    yield AgentResult.failure(running.agentName(), running.skill(),
                            String.valueOf(cause.getMessage()), elapsed);
                }
            }
        };
    }

    /** The outcome of a gather that dispatched nothing. */
    private static Gathered notDispatched(AgentCall[] calls, String reason) {
        var settled = new LinkedHashMap<String, AgentResult>();
        var nameCount = new HashMap<String, Integer>();
        for (var call : calls) {
            var count = nameCount.merge(call.agentName(), 1, Integer::sum);
            var key = count == 1 ? call.agentName() : call.agentName() + "#" + count;
            settled.put(key, AgentResult.failure(call.agentName(), call.skill(),
                    "Not dispatched: " + reason, Duration.ZERO));
        }
        return new Gathered(false, List.of(), settled, Set.of());
    }

    /** The longest deadline the wait measures; a longer one waits this long. */
    private static final Duration LONGEST_DEADLINE = Duration.ofNanos(Long.MAX_VALUE / 4);

    private static long saturatedNanos(Duration duration) {
        return duration.compareTo(LONGEST_DEADLINE) > 0
                ? LONGEST_DEADLINE.toNanos() : duration.toNanos();
    }
}
