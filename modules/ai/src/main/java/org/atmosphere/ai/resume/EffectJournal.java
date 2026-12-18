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

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Append-only, per-run effect history — the Temporal/DBOS event-history store
 * that makes an agent run deterministically replayable. It is a deliberate
 * <em>sibling</em> of {@link RunJournal} (which replays the wire output a client
 * saw) rather than a reuse of it: this journal records the run's <em>compute /
 * decision</em> history (LLM rounds, tool calls, approvals) keyed by
 * {@code runId} and short-circuits a recorded effect on replay so the side
 * effect runs at most once.
 *
 * <h2>Two-phase write</h2>
 *
 * Every effect is recorded in two steps: {@link #appendPending appendPending}
 * <em>before</em> the side effect runs, then {@link #commit commit} with the
 * recorded result <em>after</em>. A crash between the two leaves the effect
 * {@code PENDING}; on resume a {@code PENDING} (or {@code FAILED}) effect
 * re-runs, an at-least-once boundary that non-idempotent tools must dedup
 * internally. Only {@link #lookupCommitted lookupCommitted} (a {@code COMMITTED}
 * result) is a replay hit.
 *
 * <h2>Runtime truth (Correctness Invariant #5)</h2>
 *
 * {@link #durable()} reports whether this implementation actually survives a
 * process restart. The bundled {@link InMemoryEffectJournal} returns
 * {@code false} (SPI reference + non-durable fallback). Capabilities and
 * discovery endpoints MUST gate "crash-durable / deterministic-replay" claims on
 * {@code durable()} of the <em>resolved</em> journal, never on config intent.
 *
 * <h2>Backpressure (Correctness Invariant #3)</h2>
 *
 * Per-run effects are bounded by {@link #maxEffectsPerRun()}: exceeding it
 * <em>fails the run</em> (a {@link java.util.concurrent.RejectedExecutionException}
 * from {@link #appendPending}) rather than silently dropping early effects,
 * which would corrupt replay. Retention across runs evicts only
 * <em>terminal</em> runs (see {@link #markTerminal}); a non-terminal run's
 * history is never evicted.
 *
 * <h2>Single writer (Correctness Invariant #2)</h2>
 *
 * {@link #claimLease claimLease} grants an atomic single-writer lease on a
 * {@code runId} so a rolling redeploy or a manual resume cannot double-drive a
 * run. A resume may claim a run only after the prior owner's lease has expired.
 *
 * @since 4.0
 */
public interface EffectJournal {

    /**
     * Record an effect as {@code PENDING} before its side effect runs, assigning
     * the next per-run {@code seq}. Idempotent: if {@code (runId, idempotencyKey)}
     * already exists its existing {@code seq} is returned and no duplicate row is
     * written, so a re-driven append is safe.
     *
     * @return the per-run sequence number assigned to (or already held by) this effect
     * @throws java.util.concurrent.RejectedExecutionException if recording this
     *         effect would exceed {@link #maxEffectsPerRun()} for the run
     */
    long appendPending(String runId, EffectKind kind, String idempotencyKey, String requestDigest);

    /**
     * Flip a previously-appended effect to {@code COMMITTED} with its recorded
     * result. Requires a prior {@link #appendPending} for the same
     * {@code (runId, idempotencyKey)}; committing an unknown key is a contract
     * violation ({@link IllegalStateException}).
     */
    void commit(String runId, String idempotencyKey, String resultPayload);

    /**
     * Whether {@link #commitIfPending} is implemented, as one atomic
     * compare-and-set. {@code false} by default: a journal that does not
     * override both methods cannot commit conditionally, and a caller that
     * must never overwrite a committed result checks this first rather than
     * fall back to a lookup followed by a {@link #commit}, which another
     * writer can interleave.
     */
    default boolean supportsCommitIfPending() {
        return false;
    }

    /**
     * Flip a previously-appended effect to {@code COMMITTED} with its recorded
     * result only if it is not committed already, as one atomic step: a
     * {@code PENDING} or {@code FAILED} effect is committed and {@code true}
     * returned; a {@code COMMITTED} effect keeps its recorded result and
     * {@code false} is returned, as it is for a run or key the journal does
     * not hold. Of several writers racing to commit the same effect, exactly
     * one gets {@code true}. The payload is stored as {@link #commit} stores
     * it (encrypted by a journal that encrypts its payloads).
     *
     * <p>The default throws {@link UnsupportedOperationException}: a lookup
     * followed by a {@link #commit} is not atomic, and emulating the method
     * that way would let a second writer overwrite the first. A journal that
     * implements it also returns {@code true} from
     * {@link #supportsCommitIfPending()}.</p>
     *
     * @return whether this call committed the effect
     * @throws UnsupportedOperationException if the journal does not support it
     */
    default boolean commitIfPending(String runId, String idempotencyKey, String resultPayload) {
        throw new UnsupportedOperationException(name() + " effect journal does not commit conditionally");
    }

    /**
     * Mark a previously-appended effect {@code FAILED}, retaining the reason for
     * audit. A {@code FAILED} effect is not a replay hit and re-runs on resume.
     */
    void markFailed(String runId, String idempotencyKey, String reason);

    /**
     * The {@code COMMITTED} effect for {@code (runId, idempotencyKey)}, or empty
     * if absent, still {@code PENDING}, or {@code FAILED}. A present result is a
     * replay hit: the caller skips the side effect and returns the recorded value.
     */
    Optional<EffectRecord> lookupCommitted(String runId, String idempotencyKey);

    /** All effects for a run, oldest first by {@code seq} (never by wall-clock). */
    List<EffectRecord> fold(String runId);

    /** The largest page {@link #pendingSteps(EffectKind, int, PendingCursor)} returns. */
    int MAX_PENDING_PAGE = 500;

    /**
     * Whether {@link #pendingSteps(EffectKind, int, PendingCursor)} is
     * implemented. {@code false} by default, and a caller that needs to find
     * the pending steps of runs it does not hold (after a restart, say) must
     * not rely on a journal that reports {@code false}: it cannot list them.
     */
    default boolean listsPendingSteps() {
        return false;
    }

    /**
     * The first page of {@link #pendingSteps(EffectKind, int, PendingCursor)}.
     *
     * @throws UnsupportedOperationException if {@link #listsPendingSteps()} is {@code false}
     */
    default PendingPage pendingSteps(EffectKind kind, int limit) {
        return pendingSteps(kind, limit, null);
    }

    /**
     * The {@code PENDING} effects of {@code kind} in runs not marked terminal
     * ({@link #markTerminal}), ordered by run id, then {@code seq}, starting
     * after {@code after} ({@code null} for the first page). A step marked
     * {@code FAILED} is not listed, nor is any step of a terminal run. The
     * order is stable, so paging with {@link PendingPage#next()} visits every
     * step that stays pending while it pages exactly once; a step appended
     * behind the cursor meanwhile is seen on the next pass.
     *
     * <p>The default throws {@link UnsupportedOperationException}: a journal
     * that implements it also returns {@code true} from
     * {@link #listsPendingSteps()}.</p>
     *
     * @param kind  the effect kind to list
     * @param limit the page size, from 1 to {@link #MAX_PENDING_PAGE}
     * @param after where the previous page ended, or {@code null}
     * @throws IllegalArgumentException if {@code limit} is out of range
     * @throws UnsupportedOperationException if the journal cannot list pending steps
     */
    default PendingPage pendingSteps(EffectKind kind, int limit, PendingCursor after) {
        throw new UnsupportedOperationException(name() + " effect journal does not list pending steps");
    }

    /**
     * Whether {@link #committedSteps(EffectKind, int, PendingCursor)} is
     * implemented. {@code false} by default, and a caller that needs to find
     * the runs it does not hold whose step was committed but that were never
     * driven on (a crash between the commit and the drive) must not rely on a
     * journal that reports {@code false}: it cannot list them.
     */
    default boolean listsCommittedSteps() {
        return false;
    }

    /**
     * The {@code COMMITTED} effects of {@code kind} in runs not marked
     * terminal ({@link #markTerminal}), in the order and with the paging of
     * {@link #pendingSteps(EffectKind, int, PendingCursor)}: by run id, then
     * {@code seq}, starting after {@code after} ({@code null} for the first
     * page). A step of a terminal run is not listed. The page and the cursor
     * are those of {@link #pendingSteps(EffectKind, int, PendingCursor)}.
     *
     * <p>The default throws {@link UnsupportedOperationException}: a journal
     * that implements it also returns {@code true} from
     * {@link #listsCommittedSteps()}.</p>
     *
     * @param kind  the effect kind to list
     * @param limit the page size, from 1 to {@link #MAX_PENDING_PAGE}
     * @param after where the previous page ended, or {@code null}
     * @throws IllegalArgumentException if {@code limit} is out of range
     * @throws UnsupportedOperationException if the journal cannot list committed steps
     */
    default PendingPage committedSteps(EffectKind kind, int limit, PendingCursor after) {
        throw new UnsupportedOperationException(name() + " effect journal does not list committed steps");
    }

    /**
     * Checks a {@link #pendingSteps(EffectKind, int, PendingCursor)} page
     * size, for implementations.
     *
     * @throws IllegalArgumentException if {@code limit} is not from 1 to {@link #MAX_PENDING_PAGE}
     */
    static int checkPendingLimit(int limit) {
        if (limit < 1 || limit > MAX_PENDING_PAGE) {
            throw new IllegalArgumentException("pending-step page size must be 1.." + MAX_PENDING_PAGE
                    + ", got " + limit);
        }
        return limit;
    }

    /**
     * Where a page of {@link #pendingSteps(EffectKind, int, PendingCursor)}
     * ended: the run id and {@code seq} of its last step.
     *
     * @param runId the run of the page's last step
     * @param seq   the {@code seq} of the page's last step
     */
    record PendingCursor(String runId, long seq) {
        public PendingCursor {
            Objects.requireNonNull(runId, "runId");
            if (seq < 0) {
                throw new IllegalArgumentException("seq must be >= 0, got " + seq);
            }
        }
    }

    /**
     * One page of pending steps.
     *
     * @param steps the steps, in run id then {@code seq} order
     * @param next  where to resume, or {@code null} when the page was not
     *              full; a full page is followed by a page that may be empty
     */
    record PendingPage(List<EffectRecord> steps, PendingCursor next) {
        public PendingPage {
            steps = List.copyOf(steps);
        }

        /** A page of {@code steps} of size {@code limit}: it has a next page when it is full. */
        public static PendingPage of(List<EffectRecord> steps, int limit) {
            if (steps.size() < limit || steps.isEmpty()) {
                return new PendingPage(steps, null);
            }
            var last = steps.get(steps.size() - 1);
            return new PendingPage(steps, new PendingCursor(last.runId(), last.seq()));
        }

        /** Whether another page may follow. */
        public boolean hasNext() {
            return next != null;
        }
    }

    /**
     * Atomically claim the single-writer lease on {@code runId} for {@code owner}
     * with the given {@code ttl}. Succeeds when the run is unleased, the existing
     * lease has expired, or it is already held by {@code owner} (re-entrant
     * renew). Returns {@code false} when another live owner holds the lease.
     */
    boolean claimLease(String runId, String owner, Duration ttl);

    /**
     * Extend the lease on {@code runId} for {@code ttl} only if {@code owner}
     * still holds it: its lease record is there and names {@code owner}, so
     * no other owner has claimed the run since and the run was not released
     * or removed. Unlike {@link #claimLease}, it never takes a lease that is
     * free. A lease of {@code owner} that expired with no one claiming the run
     * in between is extended: any other claim replaces the record, and a
     * release or removal deletes it, so the record still naming
     * {@code owner} proves the run was never taken over.
     *
     * <p>The default delegates to {@link #claimLease}, which also takes a free
     * or expired lease: it cannot tell a run that was taken over and released
     * from one never taken over. A journal shared by several writers overrides
     * it with an atomic test-and-extend, and returns {@code true} from
     * {@link #renewsLeaseAtomically()}.</p>
     *
     * @return whether {@code owner} holds the lease now
     */
    default boolean renewLease(String runId, String owner, Duration ttl) {
        return claimLease(runId, owner, ttl);
    }

    /**
     * Whether {@link #renewLease} is implemented as one atomic test-and-extend
     * that never takes a lease that is free. {@code false} by default, as the
     * default {@link #renewLease} claims the lease: a caller that must not
     * take a lease it does not hold checks this first.
     */
    default boolean renewsLeaseAtomically() {
        return false;
    }

    /** Release the lease on {@code runId} iff currently held by {@code owner}. */
    void releaseLease(String runId, String owner);

    /**
     * Whether this journal keeps the presence of the nodes that share it
     * ({@link #announceNode}, {@link #isNodeAlive}, {@link #withdrawNode}).
     * {@code false} by default: a journal of one node (in memory, a SQLite
     * file) has no other node to tell apart. A journal several nodes share
     * overrides the three methods and returns {@code true}.
     */
    default boolean tracksNodes() {
        return false;
    }

    /**
     * Record that the node whose lease owner is {@code owner} is alive for
     * {@code ttl} from now, replacing what it announced before. A node renews
     * its presence well within {@code ttl} while it runs; one that stops
     * renewing (it crashed) is no longer {@linkplain #isNodeAlive alive} once
     * {@code ttl} passed. The default records nothing.
     */
    default void announceNode(String owner, Duration ttl) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(ttl, "ttl");
    }

    /**
     * Whether the node whose lease owner is {@code owner} announced itself
     * ({@link #announceNode}) and its presence has not expired nor been
     * withdrawn. A run parked by a live node other than the caller is that
     * node's to wake: the caller's reconcile pass leaves it alone. The
     * default returns {@code false}, so every node is taken for gone and a
     * restarted node restores every parked run it finds, as it always did.
     */
    default boolean isNodeAlive(String owner) {
        Objects.requireNonNull(owner, "owner");
        return false;
    }

    /**
     * Remove the presence {@code owner} announced, as its node shuts down
     * cleanly: the runs it parked are left for the other nodes at once,
     * without waiting for its presence to expire. The default records nothing.
     */
    default void withdrawNode(String owner) {
        Objects.requireNonNull(owner, "owner");
    }

    /**
     * Mark the run terminal so its history becomes eligible for retention
     * eviction (closing the terminal path, Correctness Invariant #2). Pass
     * {@link EffectStatus#COMMITTED} for success or {@link EffectStatus#FAILED}
     * for failure; {@link EffectStatus#PENDING} is rejected.
     */
    void markTerminal(String runId, EffectStatus terminal);

    /** Remove a run's effects, metadata, and lease entirely. */
    void removeRun(String runId);

    /**
     * Whether this journal survives a process restart. {@code false} for purely
     * in-memory implementations. Only a {@code true} backend may back an
     * advertised "crash-durable" or "deterministic-replay" capability.
     */
    boolean durable();

    /** Stable backend name for discovery endpoints (e.g. {@code sqlite}, {@code in-memory}). */
    String name();

    /** Hard per-run effect cap; {@link #appendPending} rejects past this bound. */
    int maxEffectsPerRun();

    /**
     * No-op journal — the default when durable runs are not configured. Records
     * nothing, folds nothing, reports {@link #durable()} as {@code false}, and is
     * selected by identity on the hot path so the common (non-durable) case adds
     * zero work. {@link #claimLease} returns {@code true} so a non-durable drive
     * always proceeds. It keeps the defaults of {@link #commitIfPending},
     * {@link #pendingSteps(EffectKind, int, PendingCursor)} and
     * {@link #committedSteps(EffectKind, int, PendingCursor)}: it neither
     * commits conditionally nor lists steps, since it records none.
     */
    EffectJournal NOOP = new EffectJournal() {
        @Override
        public long appendPending(String runId, EffectKind kind,
                                  String idempotencyKey, String requestDigest) {
            return 0L;
        }

        @Override
        public void commit(String runId, String idempotencyKey, String resultPayload) {
            // no-op
        }

        @Override
        public void markFailed(String runId, String idempotencyKey, String reason) {
            // no-op
        }

        @Override
        public Optional<EffectRecord> lookupCommitted(String runId, String idempotencyKey) {
            return Optional.empty();
        }

        @Override
        public List<EffectRecord> fold(String runId) {
            return List.of();
        }

        @Override
        public boolean claimLease(String runId, String owner, Duration ttl) {
            return true;
        }

        @Override
        public boolean renewLease(String runId, String owner, Duration ttl) {
            return true;
        }

        @Override
        public void releaseLease(String runId, String owner) {
            // no-op
        }

        @Override
        public void markTerminal(String runId, EffectStatus terminal) {
            // no-op
        }

        @Override
        public void removeRun(String runId) {
            // no-op
        }

        @Override
        public boolean durable() {
            return false;
        }

        @Override
        public String name() {
            return "noop";
        }

        @Override
        public int maxEffectsPerRun() {
            return Integer.MAX_VALUE;
        }
    };
}
