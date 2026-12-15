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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The per-run durable-execution scope: the {@link EffectJournal} binding, the
 * lease owner, the replay flag, and the deterministic tool-occurrence cursor for
 * one agent run. It travels with the run's session ({@link #of}), so every
 * {@code executeWithApproval} call site — across all runtimes — resolves it
 * from the session's {@link org.atmosphere.ai.StreamingSession#injectables()}
 * (a session wrapper on a run's path forwards them, as it forwards
 * {@code runId()}).
 *
 * <h2>Determinism precondition</h2>
 *
 * The occurrence cursors ({@link #nextOccurrence}, {@link #nextToolOccurrence})
 * assume a single thread drives a given {@code runId} at a time. Under that
 * precondition a cursor advances identically on first-drive and on replay, so
 * the same repeated step gets the same ordinal both times. A step that fans out
 * (a coordinator's parallel delegation) keeps the precondition by taking the
 * ordinals of all its branches on the driving thread, in call order, before any
 * branch is dispatched; ordinals taken on the fan-out's own threads would follow
 * their scheduling and are out of scope for deterministic replay.
 *
 * @since 4.0
 */
public final class DurableRunContext {

    private static final Logger logger = LoggerFactory.getLogger(DurableRunContext.class);

    private final String runId;
    private final EffectJournal journal;
    private final boolean replayMode;
    private final String owner;
    private final String userId;
    private final String endpointPath;
    private final org.atmosphere.ai.approval.ApprovalExpiry approvalExpiry;
    private final Duration leaseTtl;
    private final Map<String, AtomicInteger> occurrences = new ConcurrentHashMap<>();
    private final AtomicLong modelTurnBytes = new AtomicLong();
    // The request digests of the run's MODEL_TURN and MEMORY_WRITE records, by key.
    private Map<String, String> modelTurnDigests;
    private volatile int modelTurn;
    private volatile boolean leaseLost;
    private volatile boolean ended;
    // Set once, when the run parked on a human's question: from then on the
    // scope hands out a journal that refuses every write.
    private final java.util.concurrent.atomic.AtomicReference<ParkTicket> parked =
            new java.util.concurrent.atomic.AtomicReference<>();
    private volatile EffectJournal parkedJournal;
    // Set when the run is known to have parked on a human's question (a wake
    // drive, or this drive recorded a park): its end closes the park.
    private volatile boolean parkRecorded;
    private boolean renewalStopped;
    private final ReentrantLock renewalLock = new ReentrantLock();
    private Runnable stopRenewal;
    private int failedRenewals;

    /**
     * The renewals in a row that may fail before the drive's ticker gives up:
     * a lease time's worth of ticks, after which the lease may have lapsed and
     * a journal that cannot be reached (a closed one) is not polled forever.
     */
    static final int MAX_FAILED_RENEWALS = 3;

    /** The lease time of a scope built without one: the default of {@link DurableRunConfig}. */
    public static final Duration DEFAULT_LEASE_TTL = DurableRunConfig.disabled().leaseTtl();

    /**
     * Convenience constructor for callers that do not distinguish the run
     * principal from the lease owner (tests, ad-hoc scopes); the principal
     * defaults to {@code owner} and no endpoint path is recorded.
     */
    public DurableRunContext(String runId, EffectJournal journal, boolean replayMode, String owner) {
        this(runId, journal, replayMode, owner, owner, null);
    }

    /** Convenience constructor with an explicit principal but no endpoint path. */
    public DurableRunContext(String runId, EffectJournal journal, boolean replayMode,
                             String owner, String userId) {
        this(runId, journal, replayMode, owner, userId, null);
    }

    /**
     * @param runId        the run this scope drives (the journal partition key)
     * @param journal      the resolved effect journal (may be {@link EffectJournal#NOOP})
     * @param replayMode   {@code true} when re-driving a recorded run (crash-resume)
     * @param owner        the single-writer lease owner string held for this run
     * @param userId       the run's principal; bound into each tool effect's digest
     *                     so a re-drive under a different principal cannot inherit a
     *                     recorded (possibly human-approved) tool outcome (Inv #6)
     * @param endpointPath the {@code @AiEndpoint} path the run is driven against,
     *                     recorded in the run seed so a crash-resume can resolve
     *                     the live tool set / runtime; may be {@code null}
     */
    public DurableRunContext(String runId, EffectJournal journal, boolean replayMode,
                             String owner, String userId, String endpointPath) {
        this(runId, journal, replayMode, owner, userId, endpointPath, null);
    }

    /**
     * {@link #DurableRunContext(String, EffectJournal, boolean, String, String, String)}
     * for a run whose application arms a wall-clock backstop on its pending
     * approvals.
     *
     * @param approvalExpiry the application's approval expiry, or {@code null}
     *                       for none
     */
    public DurableRunContext(String runId, EffectJournal journal, boolean replayMode,
                             String owner, String userId, String endpointPath,
                             org.atmosphere.ai.approval.ApprovalExpiry approvalExpiry) {
        this(runId, journal, replayMode, owner, userId, endpointPath, approvalExpiry, null);
    }

    /**
     * {@link #DurableRunContext(String, EffectJournal, boolean, String, String, String,
     * org.atmosphere.ai.approval.ApprovalExpiry)} for a run whose lease is held
     * for {@code leaseTtl}, the time a step renewing it ({@link #renewLease})
     * holds it for.
     *
     * @param leaseTtl how long the run's lease is held, or {@code null} for
     *                 {@link #DEFAULT_LEASE_TTL}
     */
    public DurableRunContext(String runId, EffectJournal journal, boolean replayMode,
                             String owner, String userId, String endpointPath,
                             org.atmosphere.ai.approval.ApprovalExpiry approvalExpiry,
                             Duration leaseTtl) {
        this.approvalExpiry = approvalExpiry;
        this.leaseTtl = leaseTtl != null ? leaseTtl : DEFAULT_LEASE_TTL;
        this.runId = Objects.requireNonNull(runId, "runId");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.replayMode = replayMode;
        this.owner = Objects.requireNonNull(owner, "owner");
        this.userId = Objects.requireNonNull(userId, "userId");
        this.endpointPath = endpointPath;
    }

    public String runId() {
        return runId;
    }

    /**
     * The run's journal; once the run {@linkplain #markParked parked}, one
     * that reads it and refuses every write with
     * {@link org.atmosphere.ai.human.HumanInputParked}.
     */
    public EffectJournal journal() {
        var guard = parkedJournal;
        return guard != null ? guard : journal;
    }

    /**
     * Mark the run parked on a human's question by {@code ticket}: sticky,
     * the first call wins. From then on {@link #journal()} refuses every
     * write, so a body that swallowed the park records nothing more; the
     * spine still gives the drive's lease back
     * ({@link DurableRunSpine#releaseDrive}).
     *
     * @return whether this call parked the run
     */
    public boolean markParked(ParkTicket ticket) {
        Objects.requireNonNull(ticket, "ticket");
        if (parked.get() != null) {
            return false;
        }
        // The guard first: once the run reads as parked, no write gets through.
        // Every guard refuses the same writes, so a second call setting it is harmless.
        parkedJournal = new ParkedJournalGuard(journal);
        return parked.compareAndSet(null, ticket);
    }

    /**
     * Note that the run parked on a human's question, on this drive or an
     * earlier one: when this drive finishes the run
     * ({@link DurableRunSpine#completeDrive}), the park is closed in the
     * journal before the run is marked terminal, so its timer finds nothing
     * left to wake.
     */
    public void noteParkRecorded() {
        parkRecorded = true;
    }

    /** Whether the run parked on a human's question ({@link #noteParkRecorded}). */
    public boolean parkRecorded() {
        return parkRecorded;
    }

    /** Whether the run parked on a human's question ({@link #markParked}). */
    public boolean isParked() {
        return parked.get() != null;
    }

    /** The park of the run, when it parked ({@link #markParked}). */
    public java.util.Optional<ParkTicket> parkTicket() {
        return java.util.Optional.ofNullable(parked.get());
    }

    /** Whether this scope is re-driving a recorded run (vs. driving it the first time). */
    public boolean replayMode() {
        return replayMode;
    }

    public String owner() {
        return owner;
    }

    /** The run's principal, bound into tool effect digests for cross-principal safety. */
    public String userId() {
        return userId;
    }

    /** The {@code @AiEndpoint} path this run is driven against, or {@code null}. */
    public String endpointPath() {
        return endpointPath;
    }

    /** How long the run's lease is held when it is claimed or renewed. */
    public Duration leaseTtl() {
        return leaseTtl;
    }

    /**
     * Renew this scope's single-writer lease on its run for {@code ttl}
     * ({@link EffectJournal#renewLease} under {@link #owner()}). A step about
     * to record a new effect, or the end of one, renews it, and so does the
     * drive's own renewal ({@link #keepLeaseRenewed}) while it lives, so a
     * long run keeps its lease even while one step blocks.
     *
     * <p>It never takes a lease that is free: the scope must hold it already
     * (the spine claims it when it begins the drive). Once a renewal fails, the
     * scope has lost the run for good and every later call returns
     * {@code false}, even if the run's lease became free again.</p>
     *
     * @param ttl how long the renewed lease is held
     * @return whether this scope still holds the lease; {@code false} when
     *         another owner took the run over, or the run was released or
     *         removed, after which this scope must record nothing more for it
     */
    public boolean renewLease(Duration ttl) {
        Objects.requireNonNull(ttl, "ttl");
        if (leaseLost) {
            return false;
        }
        if (journal.renewLease(runId, owner, ttl)) {
            return true;
        }
        leaseLost = true;
        return false;
    }

    /**
     * Keep this scope's lease renewed while the drive lives: {@code ticker}
     * renews it ({@link #renewLease}) every third of {@link #leaseTtl()}, so a
     * drive blocked in one step (a long tool call, an approval wait) keeps its
     * run, until {@link #markEnded()} stops it or a renewal finds the run lost.
     * The spine starts it once, when it hands the scope out.
     */
    void keepLeaseRenewed(DurableRunSpine.LeaseTicker ticker) {
        var period = leaseTtl.dividedBy(3);
        if (period.isZero()) {
            period = Duration.ofMillis(1);
        }
        renewalLock.lock();
        try {
            if (ended || renewalStopped || stopRenewal != null) {
                return;
            }
            stopRenewal = Objects.requireNonNull(ticker.schedule(this::renewOnTick, period), "stop");
        } finally {
            renewalLock.unlock();
        }
    }

    /**
     * One tick of the drive's lease renewal: renew the lease unless the drive
     * ended. Never runs once {@link #markEnded()} returned.
     *
     * @return whether the ticker goes on: {@code false} once the drive ended,
     *         lost its run, or failed to reach the journal
     *         {@link #MAX_FAILED_RENEWALS} times in a row
     */
    boolean renewOnTick() {
        renewalLock.lock();
        try {
            if (ended || renewalStopped) {
                return false;
            }
            var held = renewLease(leaseTtl);
            failedRenewals = 0;
            return held;
        } catch (RuntimeException e) {
            // A journal that cannot be reached now may be again at the next tick,
            // before the lease expires.
            if (++failedRenewals >= MAX_FAILED_RENEWALS) {
                logger.warn("Durable run {}: could not renew its lease {} times in a row; "
                        + "no longer renewing it: {}", runId, failedRenewals, e.toString(), e);
                return false;
            }
            logger.warn("Durable run {}: could not renew its lease: {}", runId, e.toString(), e);
            return true;
        } finally {
            renewalLock.unlock();
        }
    }

    /**
     * Stop the drive's lease renewal for good without ending the drive: the
     * spine that started it is closing ({@link DurableRunSpine#close()}). The
     * drive can still be completed or released; its lease, no longer renewed,
     * lapses after {@link #leaseTtl()} unless it ends before.
     */
    void stopLeaseRenewal() {
        Runnable stop;
        renewalLock.lock();
        try {
            renewalStopped = true;
            stop = stopRenewal;
            stopRenewal = null;
        } finally {
            renewalLock.unlock();
        }
        if (stop != null) {
            stop.run();
        }
    }

    /** Whether the drive's lease renewal ({@link #keepLeaseRenewed}) is running. */
    boolean renewingLease() {
        renewalLock.lock();
        try {
            return stopRenewal != null;
        } finally {
            renewalLock.unlock();
        }
    }

    /**
     * Mark this drive ended: the spine finished it or gave its lease back
     * ({@link DurableRunSpine#completeDrive}, {@link DurableRunSpine#releaseDrive}),
     * or the scope is dropped without driving the run. It stops the drive's
     * lease renewal: once it returns, this scope renews nothing more.
     * A step that ends after that (an asynchronous branch the body did not wait
     * for to be recorded) finds the run released, and possibly removed; that is
     * the drive's own end, not a takeover.
     *
     * <p>Of several calls, concurrent or not, exactly one ends the drive and
     * returns {@code true}: the spine finishes or releases the run only on
     * that one.</p>
     *
     * @return whether this call ended the drive; {@code false} when it had
     *         ended already
     */
    public boolean markEnded() {
        Runnable stop;
        renewalLock.lock();
        try {
            if (ended) {
                return false;
            }
            ended = true;
            stop = stopRenewal;
            stopRenewal = null;
        } finally {
            renewalLock.unlock();
        }
        if (stop != null) {
            stop.run();
        }
        return true;
    }

    /** Whether the spine ended this drive ({@link #markEnded()}). */
    public boolean ended() {
        return ended;
    }

    /**
     * The wall-clock backstop the run's application arms on a pending
     * approval: the one it was built with, else the process default
     * ({@link org.atmosphere.ai.approval.ApprovalExpiryHolder#current()}), or
     * {@code null} for none.
     */
    public org.atmosphere.ai.approval.ApprovalExpiry approvalExpiry() {
        return approvalExpiry != null ? approvalExpiry
                : org.atmosphere.ai.approval.ApprovalExpiryHolder.current();
    }

    /**
     * The durable scope of the run {@code session} belongs to: the one the
     * session carries (its {@link org.atmosphere.ai.StreamingSession#injectables()}), else one
     * installed for its run id in {@link DurableRunScopeHolder} by code with no
     * session. {@code null} off the durable path.
     */
    public static DurableRunContext of(org.atmosphere.ai.StreamingSession session) {
        if (session == null) {
            return null;
        }
        if (session.injectables().get(DurableRunContext.class) instanceof DurableRunContext carried) {
            return carried;
        }
        return DurableRunScopeHolder.current(session);
    }

    /**
     * Advance and return the occurrence ordinal of a step of {@code kind}
     * identified by {@code discriminator} (for a tool call, its name and
     * canonical arguments). Each (kind, discriminator) pair counts from 0, so
     * the same repeated step gets ordinals 0, 1, 2 in call order, on the first
     * drive and on replay alike, and steps of different kinds never share a
     * cursor. See the determinism precondition in the class Javadoc.
     *
     * @param kind          the kind of step
     * @param discriminator what identifies the step within its kind
     * @return the ordinal of this occurrence, starting at 0
     */
    public int nextOccurrence(EffectKind kind, String discriminator) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(discriminator, "discriminator");
        return occurrences.computeIfAbsent(kind.name() + "\0" + discriminator, k -> new AtomicInteger())
                .getAndIncrement();
    }

    /**
     * The next occurrence ordinal for a tool call identified by
     * {@code (toolName, argsHash)}, advanced once per call. Identical repeated
     * calls get {@code 0, 1, 2, …} so their idempotency keys never collide; a
     * different {@code (toolName, argsHash)} has its own independent counter.
     */
    public int nextToolOccurrence(String toolName, String argsHash) {
        return nextOccurrence(EffectKind.TOOL_CALL, toolName + "\0" + argsHash);
    }

    /**
     * The next occurrence ordinal for a HITL approval gate on
     * {@code (toolName, argsHash)}, advanced once per gated call. A separate
     * cursor from {@link #nextToolOccurrence} — the tool-call cursor is
     * advanced by the memo wrapper for every call, while this one advances
     * only when the approval gate is actually reached, and the two must not
     * perturb each other's key sequences. Same determinism precondition:
     * single-threaded drive per run, identical advancement on first-drive and
     * replay.
     */
    public int nextApprovalOccurrence(String toolName, String argsHash) {
        return nextOccurrence(EffectKind.APPROVAL, toolName + "\0" + argsHash);
    }

    /**
     * Begin the run's next model turn: advance the {@link EffectKind#MODEL_TURN}
     * cursor and make the returned ordinal the {@linkplain #modelTurn() current
     * turn}, the one a runtime's own steps (the BuiltIn LLM rounds,
     * {@link EffectKeys#llmRound(String, int, int)}) are keyed under. Taken once
     * per turn that reaches the runtime dispatch, on the first drive and on
     * replay alike (see the determinism precondition in the class Javadoc).
     *
     * @return the ordinal of the turn, starting at 0
     */
    public int nextModelTurn() {
        var ordinal = nextOccurrence(EffectKind.MODEL_TURN, "");
        modelTurn = ordinal;
        return ordinal;
    }

    /**
     * The ordinal of the model turn running now: the last one
     * {@link #nextModelTurn()} began, or 0 when none was begun (a runtime
     * re-driven directly from its recorded request).
     */
    public int modelTurn() {
        return modelTurn;
    }

    /**
     * Make {@code ordinal} the current model turn again, as a turn that ran
     * inside another (a tool dispatching a model call on the run's session)
     * ends and the outer one goes on.
     */
    public void resumeModelTurn(int ordinal) {
        modelTurn = ordinal;
    }

    /**
     * Where each occurrence cursor stands now, by kind and discriminator. A
     * recorded model turn keeps how far it moved them, so its replay, which
     * runs none of the turn's steps, moves them the same way
     * ({@link #advanceOccurrences}).
     */
    public Map<String, Integer> occurrencePositions() {
        var positions = new java.util.HashMap<String, Integer>();
        occurrences.forEach((k, v) -> positions.put(k, v.get()));
        return positions;
    }

    /**
     * Advance occurrence cursors by the given counts, keyed as
     * {@link #occurrencePositions()} keys them: the steps a replayed model turn
     * took on its first drive, so a later live step of the same kind and
     * discriminator gets the ordinal it got then.
     */
    public void advanceOccurrences(Map<String, Integer> advances) {
        Objects.requireNonNull(advances, "advances");
        advances.forEach((k, n) -> {
            if (k != null && n != null && n > 0) {
                occurrences.computeIfAbsent(k, key -> new AtomicInteger()).addAndGet(n);
            }
        });
    }

    /**
     * Reserve {@code bytes} of the run's model-turn record budget: the bytes of
     * {@link EffectKind#MODEL_TURN} records the run may hold in all. A resumed
     * scope starts from what the run committed already
     * ({@link DurableRunSpine#beginResume}).
     *
     * @param bytes     the size of the turn about to be recorded
     * @param perRunCap the run's budget
     * @return whether the turn fits; when it does not nothing is reserved
     */
    public boolean reserveModelTurnBytes(long bytes, long perRunCap) {
        while (true) {
            var used = modelTurnBytes.get();
            if (bytes < 0 || used + bytes > perRunCap) {
                return false;
            }
            if (modelTurnBytes.compareAndSet(used, used + bytes)) {
                return true;
            }
        }
    }

    /** The bytes of model-turn records this run holds, as far as this scope knows. */
    public long modelTurnBytes() {
        return modelTurnBytes.get();
    }

    /**
     * The request digest the {@link EffectKind#MODEL_TURN} record under
     * {@code key} was appended with, committed or not, or {@code null} when the
     * run holds none. The run's model-turn records are read from the journal
     * once per scope, on the first call; the ones this scope appends are
     * noted ({@link #noteModelTurn}), the drive holding the run's lease.
     *
     * @throws RuntimeException when the journal cannot be read
     */
    public String modelTurnDigest(String key) {
        return recordedDigest(key);
    }

    /** Note the {@link EffectKind#MODEL_TURN} record this scope appended under {@code key}. */
    public void noteModelTurn(String key, String requestDigest) {
        noteRecorded(key, requestDigest);
    }

    /**
     * The request digest the {@link EffectKind#MEMORY_WRITE} record under
     * {@code key} was appended with, committed or not, or {@code null} when the
     * run holds none. Read like {@link #modelTurnDigest}, from the same single
     * read of the run's records; the ones this scope appends are noted
     * ({@link #noteMemoryWrite}).
     *
     * @throws RuntimeException when the journal cannot be read
     */
    public String memoryWriteDigest(String key) {
        return recordedDigest(key);
    }

    /** Note the {@link EffectKind#MEMORY_WRITE} record this scope appended under {@code key}. */
    public void noteMemoryWrite(String key, String requestDigest) {
        noteRecorded(key, requestDigest);
    }

    private synchronized String recordedDigest(String key) {
        if (modelTurnDigests == null) {
            var digests = new java.util.HashMap<String, String>();
            for (var effect : journal.fold(runId)) {
                if (effect.kind() == EffectKind.MODEL_TURN || effect.kind() == EffectKind.MEMORY_WRITE) {
                    digests.put(effect.idempotencyKey(), effect.requestDigest());
                }
            }
            modelTurnDigests = digests;
        }
        return modelTurnDigests.get(key);
    }

    private synchronized void noteRecorded(String key, String requestDigest) {
        if (modelTurnDigests != null) {
            modelTurnDigests.putIfAbsent(key, requestDigest);
        }
    }

    /** Seed the model-turn byte count of a resumed run with what it committed before. */
    void seedModelTurnBytes(long bytes) {
        modelTurnBytes.set(Math.max(0, bytes));
    }
}
