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
package org.atmosphere.ai.governance;

import org.atmosphere.ai.AiRequest;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Cap the number of <i>in-flight</i> (simultaneously-evaluating) requests
 * per subject. Complementary to
 * {@link RateLimitPolicy}, which caps <i>over time</i>:
 *
 * <ul>
 *   <li>{@code RateLimitPolicy}: "no more than 30 requests per minute"</li>
 *   <li>{@code ConcurrencyLimitPolicy}: "no more than 3 streams open
 *       simultaneously"</li>
 * </ul>
 *
 * <p>Typical use: a chat endpoint backed by an expensive LLM. Even if a
 * user's rate is fine, 20 concurrent streams explode the back-pressure
 * budget. A concurrency cap of 2-3 keeps per-user cost bounded.</p>
 *
 * <p>A turn takes a slot when it is admitted and gives it back when it ends, whatever
 * ends it: the {@link TurnAdmission} of the {@link PolicyContext} says so. What is not a
 * turn of its own (a tool call, a dispatch to another agent, a subtask) takes no slot
 * and is always admitted.</p>
 *
 * <p>A caller that evaluates the policy without a {@code TurnAdmission} gives the slot
 * back itself, once per admitted turn: with the post-response phase or
 * {@link #release(String)}.</p>
 */
public final class ConcurrencyLimitPolicy implements GovernancePolicy {

    private final String name;
    private final String source;
    private final String version;
    private final int maxConcurrent;
    private final Function<AiRequest, String> subjectOf;
    private final ConcurrentHashMap<String, AtomicInteger> inFlight = new ConcurrentHashMap<>();

    public ConcurrencyLimitPolicy(String name, int maxConcurrent) {
        this(name, "code:" + ConcurrencyLimitPolicy.class.getName(), "1",
                maxConcurrent, ConcurrencyLimitPolicy::defaultSubject);
    }

    public ConcurrencyLimitPolicy(String name, String source, String version,
                                  int maxConcurrent,
                                  Function<AiRequest, String> subjectOf) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("source must not be blank");
        }
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException("version must not be blank");
        }
        if (maxConcurrent <= 0) {
            throw new IllegalArgumentException("maxConcurrent must be > 0, got: " + maxConcurrent);
        }
        this.name = name;
        this.source = source;
        this.version = version;
        this.maxConcurrent = maxConcurrent;
        this.subjectOf = Objects.requireNonNull(subjectOf, "subjectOf");
    }

    @Override public String name() { return name; }
    @Override public String source() { return source; }
    @Override public String version() { return version; }

    public int maxConcurrent() { return maxConcurrent; }

    /** Current in-flight count for {@code subject}. Exposed for admin introspection. */
    public int inFlightFor(String subject) {
        var counter = inFlight.get(subject);
        return counter == null ? 0 : counter.get();
    }

    /**
     * Gives a slot back, for a caller that evaluates the policy without a
     * {@link TurnAdmission} only: the slot of a turn of the framework is given back
     * when it ends, and this would free that of another turn. Never drives the counter below zero.
     */
    public void release(String subject) {
        release(subject, inFlight.get(subject));
    }

    /** Nothing to do when the counter was {@link #reset()} since the slot was taken. */
    private void release(String subject, AtomicInteger counter) {
        inFlight.computeIfPresent(subject, (key, current) ->
                current == counter && current.decrementAndGet() <= 0 ? null : current);
    }

    /** Reset all subject counters. Tests / ops runbooks. */
    public void reset() {
        inFlight.clear();
    }

    @Override
    public PolicyDecision evaluate(PolicyContext context) {
        var admission = context.admission();
        if (admission == TurnAdmission.NONE) {
            return PolicyDecision.admit();
        }
        var resolved = subjectOf.apply(context.request());
        var subject = resolved == null || resolved.isBlank() ? "anonymous" : resolved;
        if (context.phase() == PolicyContext.Phase.POST_RESPONSE) {
            if (admission == null) {
                release(subject);
            }
            return PolicyDecision.admit();
        }
        // Taken inside compute: a subject's counter is removed with its last slot.
        var taken = new AtomicReference<AtomicInteger>();
        inFlight.compute(subject, (key, current) -> {
            var counter = current == null ? new AtomicInteger() : current;
            if (counter.get() < maxConcurrent) {
                counter.incrementAndGet();
                taken.set(counter);
            }
            return counter;
        });
        if (taken.get() == null) {
            return PolicyDecision.deny("concurrency limit: " + subject
                    + " already has " + maxConcurrent + " in-flight (max " + maxConcurrent + ")");
        }
        if (admission != null) {
            admission.onEnd(() -> release(subject, taken.get()));
        }
        return PolicyDecision.admit();
    }

    private static String defaultSubject(AiRequest req) {
        if (req == null) return "anonymous";
        if (req.userId() != null && !req.userId().isBlank()) return "user:" + req.userId();
        if (req.sessionId() != null && !req.sessionId().isBlank()) return "session:" + req.sessionId();
        return "anonymous";
    }
}
