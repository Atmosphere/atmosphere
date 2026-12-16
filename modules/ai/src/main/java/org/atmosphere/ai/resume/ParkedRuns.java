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
package org.atmosphere.ai.resume;

import org.atmosphere.cpr.AtmosphereConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The durable runs of one application that are parked on a human's question,
 * or on their way in or out of it, by run id. Each application has its own,
 * owned by its {@link DurableRuns} ({@link DurableRuns#parkedRuns()}).
 *
 * <p>A run moves through the {@link State}s by compare-and-set
 * ({@link #reserve}, {@link #transition}, {@link #finish}): this is what
 * orders the drives of one run on one node, whose lease the node's drives
 * share. The journal stays the record of the run; this map holds only the
 * runs this node parks or wakes now.</p>
 *
 * <h2>Bounds</h2>
 * At most {@link #capacity()} runs are held ({@value #DEFAULT_MAX_PARKED_RUNS}
 * by default, the init parameter {@value #MAX_PARKED_RUNS_PROPERTY} of the
 * application; {@code 0} turns parking off). A question past that waits live,
 * as a question that fits in its turn does, and the refusal is logged at WARN
 * at most once a minute (Correctness Invariant #3).
 *
 * @since 4.0
 */
public final class ParkedRuns {

    private static final Logger logger = LoggerFactory.getLogger(ParkedRuns.class);

    /** The init parameter that sets how many runs an application parks at most; {@code 0} turns parking off. */
    public static final String MAX_PARKED_RUNS_PROPERTY = "org.atmosphere.ai.human.maxParkedRuns";

    /** How many runs an application parks at most by default. */
    public static final int DEFAULT_MAX_PARKED_RUNS = 256;

    private static final long FULL_WARNING_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    /** Where a run held here stands. */
    public enum State {
        /** Its drive is recording the park; the run still holds its lease. */
        PARKING,
        /** Its drive ended; the run waits for its question's answer or deadline with no lease held. */
        PARKED,
        /** Its question's ending is being recorded. */
        SETTLING,
        /** Its body is being driven again after its question ended. */
        WAKING,
        /** Its body is being driven again after a restart, to park it again. */
        RESTORING
    }

    /**
     * A run held here.
     *
     * @param runId         the run
     * @param state         where it stands
     * @param endpointPath  the {@code @AiEndpoint} path its body runs on
     * @param memoryKey     the conversation memory key its body uses, kept
     *                      while the run is held; {@code null} for none
     * @param requestId     the question it waits on, {@code null} until known
     * @param deadline      when that question expires, {@code null} until known
     * @param wakeRequested whether its question ended while it was still
     *                      {@link State#PARKING}: it wakes once parked
     * @param before        the state a {@link State#PARKING} run was driven in
     *                      when its drive parks it again ({@link #reenter}), so
     *                      a park that falls back to a live wait returns to
     *                      it; {@code null} otherwise
     * @param settling      whether an answer to the question of a
     *                      {@link State#PARKING} run is being recorded
     *                      ({@link #settleParking}): its park cannot be undone
     *                      ({@link #release}) until it is
     */
    public record Parked(String runId, State state, String endpointPath, String memoryKey, String requestId,
                         Instant deadline, boolean wakeRequested, State before, boolean settling) {
        public Parked {
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(state, "state");
        }

        Parked in(State next) {
            return new Parked(runId, next, endpointPath, memoryKey, requestId, deadline, wakeRequested, before,
                    false);
        }
    }

    /**
     * The right to drive the body of a run held here again
     * ({@link DurableRunSpine#beginWake}): only this class mints one, for a
     * run it holds {@link State#WAKING} or {@link State#RESTORING}, so no
     * other code can take a run over without its principal being checked.
     */
    public static final class Token {

        private final String runId;

        private Token(String runId) {
            this.runId = runId;
        }

        /** The run this token drives. */
        public String runId() {
            return runId;
        }
    }

    private final ConcurrentHashMap<String, Parked> runs = new ConcurrentHashMap<>();
    private final AtomicInteger held = new AtomicInteger();
    private final AtomicLong lastFullWarning = new AtomicLong(System.nanoTime() - FULL_WARNING_INTERVAL_NANOS);
    // Resolved again once the application started (resize): an init parameter
    // set before the framework initialized cannot be read before then.
    private volatile int capacity;

    /**
     * @param capacity how many runs are held at most; {@code 0} parks none
     * @throws IllegalArgumentException if {@code capacity} is negative
     */
    ParkedRuns(int capacity) {
        if (capacity < 0) {
            throw new IllegalArgumentException("capacity must not be negative: " + capacity);
        }
        this.capacity = capacity;
    }

    /**
     * The capacity the application {@code config} sets
     * ({@value #MAX_PARKED_RUNS_PROPERTY}), else {@value #DEFAULT_MAX_PARKED_RUNS}.
     * A value that is not a non-negative integer is ignored, with a warning.
     */
    static int capacityOf(AtmosphereConfig config) {
        var raw = config != null ? config.getInitParameter(MAX_PARKED_RUNS_PROPERTY) : null;
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MAX_PARKED_RUNS;
        }
        try {
            var value = Integer.parseInt(raw.strip());
            if (value >= 0) {
                return value;
            }
        } catch (NumberFormatException e) {
            logger.trace("{} is not an integer: {}", MAX_PARKED_RUNS_PROPERTY, raw, e);
        }
        logger.warn("{}={} is not a non-negative integer; {} is used", MAX_PARKED_RUNS_PROPERTY, raw,
                DEFAULT_MAX_PARKED_RUNS);
        return DEFAULT_MAX_PARKED_RUNS;
    }

    /**
     * Set how many runs are held at most from now on, as the application's
     * configuration reads once it started ({@link #capacityOf}): a host that
     * creates its durable-run state before the framework initialized (Spring
     * installs its spine then) cannot read an init parameter before. Runs held
     * already stay held past a lower bound.
     *
     * @param capacity how many runs are held at most; {@code 0} parks none
     * @throws IllegalArgumentException if {@code capacity} is negative
     */
    void resize(int capacity) {
        if (capacity < 0) {
            throw new IllegalArgumentException("capacity must not be negative: " + capacity);
        }
        this.capacity = capacity;
    }

    /** How many runs are held at most; {@code 0} when parking is off. */
    public int capacity() {
        return capacity;
    }

    /** How many runs are held now. */
    public int count() {
        return held.get();
    }

    /**
     * Hold {@code runId} as {@link State#PARKING}, its drive about to park it.
     *
     * @param runId        the run
     * @param endpointPath the {@code @AiEndpoint} path its body runs on
     * @param memoryKey    the conversation memory key its body uses, or {@code null}
     * @return {@code false} when the run is held already or {@link #capacity()}
     *         runs are: it does not park
     */
    public boolean reserve(String runId, String endpointPath, String memoryKey) {
        Objects.requireNonNull(runId, "runId");
        if (runs.containsKey(runId)) {
            return false;
        }
        while (true) {
            var now = held.get();
            if (now >= capacity) {
                warnFull();
                return false;
            }
            if (held.compareAndSet(now, now + 1)) {
                break;
            }
        }
        var reserved = new Parked(runId, State.PARKING, endpointPath, memoryKey, null, null, false, null, false);
        if (runs.putIfAbsent(runId, reserved) != null) {
            held.decrementAndGet();
            return false;
        }
        return true;
    }

    /**
     * Note the question the {@link State#PARKING} run {@code runId} parks on.
     *
     * @return whether the run is held and still parking
     */
    public boolean question(String runId, String requestId, Instant deadline) {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(deadline, "deadline");
        var noted = new AtomicBoolean();
        runs.computeIfPresent(runId, (id, run) -> {
            if (run.state() != State.PARKING) {
                return run;
            }
            noted.set(true);
            return new Parked(id, run.state(), run.endpointPath(), run.memoryKey(), requestId, deadline,
                    run.wakeRequested(), run.before(), run.settling());
        });
        return noted.get();
    }

    /**
     * Give back the hold of a run whose drive did not park after all (its
     * question waits live): only from {@link State#PARKING}, and not while an
     * answer to its question is being recorded ({@link #settleParking}),
     * which decides first. A run its wake or restore drive was parking again
     * ({@link #reenter}) returns to the state that drive holds it in; any
     * other run is no longer held.
     *
     * @return whether the hold was given back; {@code false} also while an
     *         answer is being recorded
     */
    public boolean release(String runId) {
        if (runId == null) {
            return false;
        }
        var returned = new AtomicBoolean();
        var kept = new AtomicBoolean();
        runs.computeIfPresent(runId, (id, run) -> {
            if (run.state() != State.PARKING) {
                return run;
            }
            if (run.settling()) {
                kept.set(true);
                return run;
            }
            if (run.before() == null) {
                return run;
            }
            returned.set(true);
            return new Parked(id, run.before(), run.endpointPath(), run.memoryKey(), run.requestId(),
                    run.deadline(), false, null, false);
        });
        if (kept.get()) {
            return false;
        }
        return returned.get() || remove(runId, State.PARKING, false);
    }

    /**
     * Give back the hold of the {@link State#PARKING} run {@code runId} even
     * while an answer to its question is being recorded: only for a park
     * whose undo waited for that answer longer than it may
     * ({@link #release} refused all along), so the hold does not stay forever.
     * A run its wake or restore drive was parking again returns to that state.
     *
     * @return whether the hold was given back
     */
    public boolean abandonParking(String runId) {
        if (runId == null) {
            return false;
        }
        var returned = new AtomicBoolean();
        runs.computeIfPresent(runId, (id, run) -> {
            if (run.state() != State.PARKING || run.before() == null) {
                return run;
            }
            returned.set(true);
            return new Parked(id, run.before(), run.endpointPath(), run.memoryKey(), run.requestId(),
                    run.deadline(), false, null, false);
        });
        return returned.get() || remove(runId, State.PARKING, true);
    }

    /**
     * Claim the recording of an answer to the question of the
     * {@link State#PARKING} run {@code runId}, whose drive still parks it: no
     * other answer is recorded, and the park is not undone
     * ({@link #release}), until {@link #settledParking}.
     *
     * @return whether the run is parking and nothing else records an answer to it
     */
    boolean settleParking(String runId) {
        var claimed = new AtomicBoolean();
        runs.computeIfPresent(runId, (id, run) -> {
            if (run.state() != State.PARKING || run.settling()) {
                return run;
            }
            claimed.set(true);
            return new Parked(id, run.state(), run.endpointPath(), run.memoryKey(), run.requestId(),
                    run.deadline(), run.wakeRequested(), run.before(), true);
        });
        return claimed.get();
    }

    /**
     * The answer {@link #settleParking} claimed for {@code runId} was
     * recorded, or was not: its park can be undone again. With
     * {@code wake}, its question ended and the run wakes once its drive
     * parked it ({@link #parked}).
     *
     * @return whether the run is still parking (its drive did not park it meanwhile)
     */
    boolean settledParking(String runId, boolean wake) {
        var parking = new AtomicBoolean();
        runs.computeIfPresent(runId, (id, run) -> {
            if (run.state() != State.PARKING) {
                return run;
            }
            parking.set(true);
            return new Parked(id, run.state(), run.endpointPath(), run.memoryKey(), run.requestId(),
                    run.deadline(), run.wakeRequested() || wake, run.before(), false);
        });
        return parking.get();
    }

    /**
     * The wake or restore drive of {@code runId} parks it again, on its next
     * question: {@link State#WAKING} or {@link State#RESTORING} becomes
     * {@link State#PARKING}, outside the cap (the run is held already).
     *
     * @return whether the run was held waking or restoring
     */
    public boolean reenter(String runId) {
        var moved = new AtomicBoolean();
        runs.computeIfPresent(runId, (id, run) -> {
            if (run.state() != State.WAKING && run.state() != State.RESTORING) {
                return run;
            }
            moved.set(true);
            return new Parked(id, State.PARKING, run.endpointPath(), run.memoryKey(), run.requestId(),
                    run.deadline(), false, run.state(), false);
        });
        return moved.get();
    }

    /**
     * Hold {@code runId}, which this node does not hold yet, in {@code state}:
     * a run its journal records as parked, found after a restart or on its
     * timer's fire. Such a run is durable, so the cap does not refuse it.
     *
     * @return whether it was not held already
     */
    boolean hold(String runId, State state, String endpointPath, String memoryKey, String requestId,
                 Instant deadline) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(state, "state");
        var held = new Parked(runId, state, endpointPath, memoryKey, requestId, deadline, false, null, false);
        if (runs.putIfAbsent(runId, held) != null) {
            return false;
        }
        this.held.incrementAndGet();
        return true;
    }

    /**
     * The token that drives the body of {@code runId} again, when this node
     * holds it {@link State#WAKING} or {@link State#RESTORING}.
     */
    Optional<Token> token(String runId) {
        var run = runId != null ? runs.get(runId) : null;
        return run != null && (run.state() == State.WAKING || run.state() == State.RESTORING)
                ? Optional.of(new Token(runId)) : Optional.empty();
    }

    /**
     * The drive of the {@link State#PARKING} run {@code runId} ended: it is
     * {@link State#PARKED}, or, when its question ended meanwhile
     * ({@link #requestWake}), {@link State#WAKING} at once, so nothing else
     * can take it between the two.
     *
     * @return whether its question ended while it was parking, so the caller
     *         must wake it now; {@code false} also when the run is not parking
     */
    public boolean parked(String runId) {
        var wake = new AtomicBoolean();
        runs.computeIfPresent(runId, (id, run) -> {
            if (run.state() != State.PARKING) {
                return run;
            }
            wake.set(run.wakeRequested());
            return new Parked(id, run.wakeRequested() ? State.WAKING : State.PARKED, run.endpointPath(),
                    run.memoryKey(), run.requestId(), run.deadline(), false, null, false);
        });
        return wake.get();
    }

    /**
     * Note that the question of the {@link State#PARKING} run {@code runId}
     * ended before its drive did: {@link #parked} reports it.
     *
     * @return whether the run is held and still parking
     */
    boolean requestWake(String runId) {
        var noted = new AtomicBoolean();
        runs.computeIfPresent(runId, (id, run) -> {
            if (run.state() != State.PARKING) {
                return run;
            }
            noted.set(true);
            return new Parked(id, run.state(), run.endpointPath(), run.memoryKey(), run.requestId(),
                    run.deadline(), true, run.before(), run.settling());
        });
        return noted.get();
    }

    /**
     * Move {@code runId} from {@code from} to {@code to}, as one compare-and-set.
     *
     * @return whether the run was held in {@code from} and is now in {@code to}
     */
    boolean transition(String runId, State from, State to) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        var moved = new AtomicBoolean();
        runs.computeIfPresent(runId, (id, run) -> {
            if (run.state() != from) {
                return run;
            }
            moved.set(true);
            return run.in(to);
        });
        return moved.get();
    }

    /**
     * The run {@code runId} is no longer held: it ended, or parked no more.
     *
     * @return whether it was held
     */
    boolean finish(String runId) {
        return remove(runId, null, true);
    }

    /**
     * {@link #finish} {@code runId} only while it is held in {@code state}, as
     * one compare-and-remove: a run another drive moved meanwhile (a live drive
     * parking it again, {@link #reenter}) keeps that drive's hold.
     *
     * @return whether it was held in {@code state}
     */
    boolean finishIf(String runId, State state) {
        Objects.requireNonNull(state, "state");
        return remove(runId, state, false);
    }

    /** Where {@code runId} stands, when it is held here. */
    public Optional<State> state(String runId) {
        var run = runId != null ? runs.get(runId) : null;
        return run != null ? Optional.of(run.state()) : Optional.empty();
    }

    /** The run {@code runId}, when it is held here. */
    public Optional<Parked> lookup(String runId) {
        return Optional.ofNullable(runId != null ? runs.get(runId) : null);
    }

    /** Whether {@code runId} is held here, in any state. */
    public boolean holds(String runId) {
        return runId != null && runs.containsKey(runId);
    }

    /**
     * Whether a run held here uses the conversation memory key {@code key}: the
     * memory of a connection that left is kept for it.
     */
    public boolean holdsMemoryKey(String key) {
        if (key == null) {
            return false;
        }
        for (var run : runs.values()) {
            if (key.equals(run.memoryKey())) {
                return true;
            }
        }
        return false;
    }

    /** The runs held here, by run id; at most {@link #capacity()} of them. */
    public List<Parked> list() {
        return runs.values().stream().sorted(Comparator.comparing(Parked::runId)).toList();
    }

    /** Drop every run held here (the application is shutting down); nothing is ended. */
    void clear() {
        for (var runId : List.copyOf(runs.keySet())) {
            remove(runId, null, true);
        }
    }

    private boolean remove(String runId, State only, boolean evenSettling) {
        if (runId == null) {
            return false;
        }
        var removed = new AtomicBoolean();
        runs.computeIfPresent(runId, (id, run) -> {
            if (only != null && run.state() != only || !evenSettling && run.settling()) {
                return run;
            }
            removed.set(true);
            return null;
        });
        if (removed.get()) {
            held.decrementAndGet();
        }
        return removed.get();
    }

    private void warnFull() {
        if (capacity == 0) {
            return;
        }
        var now = System.nanoTime();
        var last = lastFullWarning.get();
        if (now - last >= FULL_WARNING_INTERVAL_NANOS && lastFullWarning.compareAndSet(last, now)) {
            logger.warn("{} durable runs are parked already ({}); a question that outlives its turn waits "
                    + "live until its turn ends", capacity, MAX_PARKED_RUNS_PROPERTY);
        }
    }
}
