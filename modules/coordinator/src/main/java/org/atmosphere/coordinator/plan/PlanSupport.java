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
import org.atmosphere.verifier.policy.Policy;
import org.atmosphere.verifier.spi.PlanVerifier;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.ServiceLoader;
import java.util.function.Supplier;

/**
 * What a fleet's {@code AgentFleet.execute} needs from the application that
 * owns the fleet: the coordination id its step events are journaled under,
 * the application's plan {@link Policy} (if it published one), the
 * {@link PlanVerifier} chain, and the application's {@link HumanDesk} for the
 * plan's human gates.
 *
 * <p>The coordinator processor builds one per coordinator; a fleet built any
 * other way answers {@link #none()}. A fleet bound to a turn carries the
 * desk bound to that turn ({@link #forTurn}, {@link #forPromptTurn}); only
 * the desk bound on the turn's {@code @Prompt} thread may park the turn's
 * durable run on a gate. Nothing here is process-wide: each instance holds
 * what one application gave it.</p>
 */
public final class PlanSupport {

    private final String coordinationId;
    private final Policy applicationPolicy;
    private final HumanDesk applicationDesk;
    private final HumanDesk turnDesk;
    private final Supplier<List<PlanVerifier>> verifiers;

    private PlanSupport(String coordinationId, Policy applicationPolicy, HumanDesk applicationDesk,
                        HumanDesk turnDesk, Supplier<List<PlanVerifier>> verifiers) {
        this.coordinationId = coordinationId;
        this.applicationPolicy = applicationPolicy;
        this.applicationDesk = applicationDesk;
        this.turnDesk = turnDesk;
        this.verifiers = verifiers;
    }

    /**
     * No application: no coordination id, no application policy, no desk
     * (every human gate fails closed); the verifier chain is discovered
     * through {@link ServiceLoader} when a plan is verified.
     */
    public static PlanSupport none() {
        return new PlanSupport(null, null, null, null, PlanSupport::discoverVerifiers);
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
        return new PlanSupport(coordinationId, applicationPolicy, applicationDesk, null,
                memoized(PlanSupport::discoverVerifiers));
    }

    /**
     * This support with {@code verifiers} as its chain, for a caller that
     * picks its verifiers; an empty chain refuses every plan.
     */
    public PlanSupport withVerifiers(List<PlanVerifier> verifiers) {
        var sorted = sortByPriority(verifiers);
        return new PlanSupport(coordinationId, applicationPolicy, applicationDesk, turnDesk, () -> sorted);
    }

    /**
     * This support asking its gates through {@code desk}, a desk already
     * bound to the turn (the {@code HumanDesk} a {@code @Prompt} method
     * received), or through none when {@code null}.
     */
    public PlanSupport withTurnDesk(HumanDesk desk) {
        return desk == turnDesk ? this
                : new PlanSupport(coordinationId, applicationPolicy, applicationDesk, desk, verifiers);
    }

    /** This support with the application's desk bound to the turn of {@code session}; it never parks the turn. */
    public PlanSupport forTurn(StreamingSession session) {
        return applicationDesk == null || session == null ? this
                : withTurnDesk(applicationDesk.forTurn(session));
    }

    /**
     * This support with the application's desk bound to the turn of
     * {@code session} on the calling thread, the turn's {@code @Prompt}
     * thread: a gate asked on it may park the turn's durable run.
     */
    public PlanSupport forPromptTurn(StreamingSession session) {
        return applicationDesk == null || session == null ? this
                : withTurnDesk(applicationDesk.forPromptTurn(session));
    }

    /** This support journaling the plan's step events under {@code coordinationId}. */
    public PlanSupport withCoordinationId(String coordinationId) {
        return java.util.Objects.equals(coordinationId, this.coordinationId) ? this
                : new PlanSupport(coordinationId, applicationPolicy, applicationDesk, turnDesk, verifiers);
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
        return sortByPriority(found);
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
