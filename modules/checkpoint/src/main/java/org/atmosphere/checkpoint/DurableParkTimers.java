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
package org.atmosphere.checkpoint;

import org.atmosphere.ai.resume.ParkTimers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * The {@link ParkTimers} of an application over its {@link DurableTimerService}:
 * one {@value ParkTimers#KIND} timer per parked run, id
 * {@code human-input-park/<runId>}, persisted in the service's store so it
 * survives a restart. Its payload is the run id, the endpoint path and the
 * attempt: nothing the person was asked.
 *
 * <p>The constructor registers the kind's callback on the service, so it must
 * run before {@link DurableTimerService#start()}: the first poll fires what
 * came due while the process was down. A service routes the kind's fires to
 * one callback, so it backs one {@code DurableParkTimers}, of one
 * application: a second one over the same service is refused. A timer that fires before a handler is
 * routed ({@link #onFire}), or whose handler throws, is armed again
 * {@link #UNHANDLED_REARM} later rather than lost; one whose payload cannot be
 * read is dropped with a warning.</p>
 *
 * <p>Ownership: it registers a callback on a service it did not create and
 * closes nothing; the wiring that built the store and the service shuts them
 * down (Correctness Invariant #1).</p>
 *
 * @since 4.0
 */
public final class DurableParkTimers implements ParkTimers {

    private static final Logger logger = LoggerFactory.getLogger(DurableParkTimers.class);

    /** How long after an unhandled fire the timer fires again. */
    public static final Duration UNHANDLED_REARM = Duration.ofSeconds(5);

    private final DurableTimerService timers;
    private final Clock clock;
    private volatile Consumer<Armed> handler;

    /**
     * @param timers the application's timer service, not started yet
     * @throws IllegalStateException if the service has a {@value ParkTimers#KIND}
     *         callback already (another {@code DurableParkTimers} over it)
     */
    public DurableParkTimers(DurableTimerService timers) {
        this(timers, Clock.systemUTC());
    }

    /**
     * {@link #DurableParkTimers(DurableTimerService)} re-arming on {@code clock},
     * the clock {@code timers} polls with.
     *
     * @throws IllegalStateException if the service has a {@value ParkTimers#KIND}
     *         callback already (another {@code DurableParkTimers} over it)
     */
    public DurableParkTimers(DurableTimerService timers, Clock clock) {
        this.timers = Objects.requireNonNull(timers, "timers");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (!timers.onFireIfAbsent(KIND, this::fired)) {
            throw new IllegalStateException("The timer service routes its " + KIND + " timers to another "
                    + "DurableParkTimers already: each application needs a DurableTimerService of its own");
        }
    }

    @Override
    public void arm(String runId, String endpointPath, Instant fireAt) {
        schedule(new Armed(runId, endpointPath, fireAt, 0));
    }

    @Override
    public void rearm(Armed fired, Instant fireAt) {
        Objects.requireNonNull(fired, "fired");
        schedule(new Armed(fired.runId(), fired.endpointPath(), fireAt, fired.attempt() + 1));
    }

    @Override
    public boolean cancel(String runId) {
        return timers.cancel(ParkTimers.timerId(runId));
    }

    @Override
    public boolean running() {
        return timers.running();
    }

    @Override
    public void onFire(Consumer<Armed> handler) {
        this.handler = handler;
    }

    private void schedule(Armed armed) {
        timers.schedule(new DurableTimer(ParkTimers.timerId(armed.runId()), armed.fireAt(), KIND,
                Map.of("runId", armed.runId(), "endpointPath", armed.endpointPath(),
                        "attempt", Integer.toString(armed.attempt()))));
    }

    private void fired(DurableTimer timer) {
        Armed armed;
        try {
            var payload = timer.payload();
            armed = new Armed(payload.get("runId"), payload.get("endpointPath"), timer.fireAt(),
                    Integer.parseInt(payload.getOrDefault("attempt", "0")));
        } catch (RuntimeException e) {
            logger.warn("Park timer {} has a payload that cannot be read ({}); dropped", timer.id(), e.toString());
            return;
        }
        var routed = handler;
        if (routed == null) {
            logger.debug("Park timer of run {} fired before a handler was installed; armed again", armed.runId());
            again(armed);
            return;
        }
        try {
            routed.accept(armed);
        } catch (RuntimeException e) {
            logger.error("Park timer of run {} could not be handled; armed again in {}", armed.runId(),
                    UNHANDLED_REARM, e);
            again(armed);
        }
    }

    private void again(Armed armed) {
        try {
            schedule(new Armed(armed.runId(), armed.endpointPath(), clock.instant().plus(UNHANDLED_REARM),
                    armed.attempt()));
        } catch (RuntimeException e) {
            logger.error("Park timer of run {} could not be armed again; its run's journal still holds the park",
                    armed.runId(), e);
        }
    }
}
