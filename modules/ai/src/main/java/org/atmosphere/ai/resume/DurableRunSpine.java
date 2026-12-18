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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * The entry point that turns the durable-execution machinery from dormant code
 * into a live production consumer of the {@link EffectJournal}. The endpoint
 * handler asks the spine to {@linkplain #beginDrive begin driving} a run right
 * after it assigns the {@code runId}; the spine claims the single-writer lease
 * and hands back a {@link DurableRunContext}, which the caller attaches to the
 * run's session <em>before</em> the {@code @Prompt} body dispatches. From that point every
 * journaled seam — the cross-runtime tool memo in
 * {@code ToolExecutionHelper.executeWithApproval} and the BuiltIn LLM-round
 * replay in {@code OpenAiCompatibleClient} — resolves the scope from the
 * session ({@link DurableRunContext#of}) and records (or, on a re-drive, replays) its effects.
 * On the run's terminal path the handler calls {@link #completeDrive} exactly
 * once, which marks the run terminal, prunes or retains its history per
 * {@link DurableRunConfig#retainOnSuccess()}, and releases the lease.
 *
 * <h2>Default-off, fail-safe</h2>
 *
 * When durable runs are {@linkplain DurableRunConfig#disabled() disabled} — the
 * default — {@link #beginDrive} returns {@link Optional#empty()}, no scope is
 * installed, and the seams take their byte-identical non-durable fast path.
 * Resolving a journal is the operator's explicit opt-in (Correctness
 * Invariant&nbsp;#6).
 *
 * <h2>Ownership &amp; terminal completeness (Invariants&nbsp;#1/#2)</h2>
 *
 * The spine owns one resource per run: the lease, and the renewal that keeps
 * it while the drive lives — a ticker renewing it every third of
 * {@link DurableRunConfig#leaseTtl()}, so a drive blocked in one long step (a
 * tool call, an approval wait) is not taken over by a resume. The scope is the
 * caller's to attach and drop with the run's session. {@link #completeDrive}
 * and {@link #releaseDrive} stop the renewal and release the
 * lease on <em>every</em> terminal path —
 * success, failure, cancel, timeout — even if marking the run terminal throws,
 * so a finished run never strands a lease that would block a later re-drive.
 * The host that created the spine {@linkplain #close() closes} it when its
 * application shuts down, which stops the renewal of every drive still live.
 * A drive that has seen its lease lost (another owner took the run over)
 * neither finishes the run nor releases a lease: the run is the new owner's.
 * The lease owner is the node's, not the drive's, so a drive that has not seen
 * the loss cannot tell its node's later drive of the run from itself (see
 * {@link #completeDrive}).
 *
 * @since 4.0
 */
public final class DurableRunSpine {

    private static final Logger logger = LoggerFactory.getLogger(DurableRunSpine.class);

    /**
     * The largest {@code @Prompt} message, in UTF-8 bytes, recorded as a
     * {@link EffectKind#PROMPT_INPUT} seed: a larger one is not recorded, so
     * the journal holds no unbounded user input (Correctness Invariant #3) and
     * a later resume of that run reports nothing to resume.
     */
    public static final int MAX_PROMPT_INPUT_BYTES = 1024 * 1024;

    private final EffectJournal journal;
    private final DurableRunConfig config;
    private final String owner;
    private final org.atmosphere.ai.approval.ApprovalExpiry approvalExpiry;
    private final LeaseTicker leaseTicker;
    // The drives whose lease this spine renews now: close() stops them all.
    private final Set<DurableRunContext> renewing = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /**
     * @param journal the resolved effect journal (may be {@link EffectJournal#NOOP})
     * @param config  the operator-facing durable-run knobs
     * @param owner   the single-writer lease owner string identifying this
     *                process; a crash-recovery re-drive in another process
     *                claims the run under its own owner after the lease expires
     */
    public DurableRunSpine(EffectJournal journal, DurableRunConfig config, String owner) {
        this(journal, config, owner, null);
    }

    /**
     * {@link #DurableRunSpine(EffectJournal, DurableRunConfig, String)} for an
     * application that arms a wall-clock backstop on each pending approval of
     * its runs: every {@link DurableRunContext} it hands out carries it.
     *
     * @param approvalExpiry the application's approval expiry, or {@code null}
     *                       for none
     */
    public DurableRunSpine(EffectJournal journal, DurableRunConfig config, String owner,
                           org.atmosphere.ai.approval.ApprovalExpiry approvalExpiry) {
        this(journal, config, owner, approvalExpiry, LeaseTicker.VIRTUAL_THREAD);
    }

    /**
     * {@link #DurableRunSpine(EffectJournal, DurableRunConfig, String,
     * org.atmosphere.ai.approval.ApprovalExpiry)} with the ticker that renews
     * each live drive's lease: a host that schedules the renewals itself, or a
     * test that models a node that died (its renewals stopped with it).
     *
     * @param leaseTicker renews a live drive's lease; the other constructors
     *                    use {@link LeaseTicker#VIRTUAL_THREAD}
     */
    public DurableRunSpine(EffectJournal journal, DurableRunConfig config, String owner,
                    org.atmosphere.ai.approval.ApprovalExpiry approvalExpiry, LeaseTicker leaseTicker) {
        this.leaseTicker = Objects.requireNonNull(leaseTicker, "leaseTicker");
        this.approvalExpiry = approvalExpiry;
        this.journal = Objects.requireNonNull(journal, "journal");
        this.config = Objects.requireNonNull(config, "config");
        this.owner = Objects.requireNonNull(owner, "owner");
    }

    /** A spine that never drives a run durably — the process-wide default. */
    public static DurableRunSpine disabled() {
        return new DurableRunSpine(EffectJournal.NOOP, DurableRunConfig.disabled(), "disabled");
    }

    /** Whether this spine will actually install a scope (opt-in and a real journal). */
    public boolean enabled() {
        return config.enabled() && journal != EffectJournal.NOOP;
    }

    /** The journal this spine drives against. Never {@code null}. */
    public EffectJournal journal() {
        return journal;
    }

    /** The lease owner of this node's drives. */
    String owner() {
        return owner;
    }

    /** How long a drive's lease lasts unless renewed. */
    Duration leaseTtl() {
        return config.leaseTtl();
    }

    /**
     * Begin driving {@code runId} durably: claim the single-writer lease and
     * open the run scope the caller attaches to the run's session, so the
     * journaled seams record against it. Returns the {@link DurableRunContext}, or {@link Optional#empty()} when
     * durable runs are disabled (the fast path) or the lease could not be
     * claimed (another writer holds this run — never the case for a freshly
     * registered first-drive runId, but guarded so a duplicate id can never
     * double-drive).
     *
     * @param runId        the freshly assigned run id (the journal partition key)
     * @param userId       the run's principal, bound into each tool effect's digest
     *                     so a different principal cannot inherit this run's
     *                     recorded (possibly human-approved) tool outcomes on a
     *                     re-drive (Inv #6)
     * @param endpointPath the {@code @AiEndpoint} path the run is driven against,
     *                     recorded in the seed so a crash-resume can resolve the
     *                     live tool set / runtime; may be {@code null}
     */
    public Optional<DurableRunContext> beginDrive(String runId, String userId, String endpointPath) {
        if (!enabled()) {
            return Optional.empty();
        }
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(userId, "userId");
        if (!journal.claimLease(runId, owner, config.leaseTtl())) {
            logger.warn("Durable run {}: lease already held; driving non-durably this turn", runId);
            return Optional.empty();
        }
        var ctx = new DurableRunContext(runId, journal, false, owner, userId, endpointPath, approvalExpiry,
                config.leaseTtl());
        keepRenewed(ctx);
        logger.debug("Durable run {}: scope begun, lease held by {}", runId, owner);
        return Optional.of(ctx);
    }

    /**
     * Complete a run begun via {@link #beginDrive}: stop renewing its lease,
     * mark it terminal, prune or retain its history per
     * {@link DurableRunConfig#retainOnSuccess()}, and release the lease.
     * Idempotent-safe and exception-safe — the lease is
     * always released even if marking terminal throws, so no
     * finished run strands a lease (Invariants&nbsp;#1/#2). A journal error
     * on the renewal that checks the drive still holds the lease is not taken
     * for a lost lease: the run is still marked terminal.
     *
     * <p>A drive that has seen its lease lost — a renewal (a step's, its
     * ticker's, or the one this call makes) found another owner holding the
     * run — touches nothing: the run is not marked terminal nor removed, and
     * no lease is released. The check is by owner, and the owner is this
     * node's, shared by its drives: when the run's lease went to another node
     * and came back to this node's later drive of the run before any renewal
     * of this drive ran (within a third of the lease time while its renewal
     * runs; at any time once the renewal gave up or {@link #close()} stopped
     * it), this drive sees the lease as its own and finishes the run, and
     * releases the lease of that later drive.</p>
     *
     * @param context the scope returned by {@link #beginDrive}
     * @param success {@code true} when the run completed normally
     */
    public void completeDrive(DurableRunContext context, boolean success) {
        Objects.requireNonNull(context, "context");
        var runId = context.runId();
        if (!context.markEnded()) {
            // Completed or released already: its lease is gone, the run is not this call's.
            logger.debug("Durable run {}: drive already ended", runId);
            return;
        }
        if (!stillHolds(context)) {
            logger.warn("Durable run {}: this drive lost the run's lease to another owner; "
                    + "the run is left to it", runId);
            return;
        }
        try {
            if (context.parkRecorded()) {
                // Before the run reads as terminal: a park timer that fires later
                // finds the park closed rather than a question to drive on.
                closePark(runId);
            }
            journal.markTerminal(runId, success ? EffectStatus.COMMITTED : EffectStatus.FAILED);
            if (success && !config.retainOnSuccess()) {
                // Successful runs need no resume anchor; drop their history. A
                // failed run is retained so a re-drive can replay its effects.
                journal.removeRun(runId);
            }
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: error finalizing journal; releasing lease anyway", runId, e);
        } finally {
            journal.releaseLease(runId, context.owner());
            logger.debug("Durable run {}: terminal ({}), lease released", runId, success ? "ok" : "failed");
        }
    }

    /**
     * Whether the ending drive {@code context} still holds its run's lease, as
     * far as the journal tells: a renewal that the journal refuses means
     * another owner took the run over. A renewal that throws (a journal
     * error) says nothing about the lease: it is tried once more, and if that
     * throws too the drive is taken to hold it, so a run that finished is
     * still marked terminal rather than left resumable with no lease.
     */
    private boolean stillHolds(DurableRunContext context) {
        try {
            return context.renewLease(context.leaseTtl());
        } catch (RuntimeException first) {
            logger.debug("Durable run {}: could not renew its lease at the end of the drive; trying again",
                    context.runId(), first);
        }
        try {
            return context.renewLease(context.leaseTtl());
        } catch (RuntimeException second) {
            logger.warn("Durable run {}: could not renew its lease at the end of the drive ({}); "
                    + "taken as still held", context.runId(), second.toString());
            return true;
        }
    }

    /**
     * Give the lease of a run taken over by {@link #beginResume} back without
     * finishing the run: nothing was re-driven (no consumer could invoke its
     * {@code @Prompt} body here), so the run is not marked terminal and keeps
     * its history, and its owner can resume it later. The drive's lease
     * renewal stops. A drive that has seen its lease lost to another owner
     * releases nothing: the lease is that owner's, or a later drive's.
     *
     * @param context the scope returned by {@link #beginResume}
     */
    public void releaseDrive(DurableRunContext context) {
        Objects.requireNonNull(context, "context");
        if (!context.markEnded()) {
            return;
        }
        if (!stillHolds(context)) {
            logger.debug("Durable run {}: this drive lost the run's lease; nothing to release", context.runId());
            return;
        }
        journal.releaseLease(context.runId(), context.owner());
        logger.debug("Durable run {}: lease released, run left resumable", context.runId());
    }

    /**
     * Record the {@code @Prompt} input of a run being driven for the first time
     * ({@link EffectKind#PROMPT_INPUT}), before its body dispatches, so a
     * crash-resume can invoke the body again whichever runtime drives it.
     * Nothing is recorded on a re-drive (a replay-mode scope), when the seed is
     * already committed, or when the message is larger than
     * {@link #MAX_PROMPT_INPUT_BYTES}. A journal at its per-run cap rejects the
     * seed: the run goes on without one, logged at WARN.
     *
     * @param context the run's scope, from {@link #beginDrive}
     * @param seed    the prompt input
     * @return whether the seed was recorded
     */
    public boolean recordPromptInput(DurableRunContext context, EffectRecord.PromptSeed seed) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(seed, "seed");
        if (context.replayMode() || context.journal() == EffectJournal.NOOP) {
            return false;
        }
        var runId = context.runId();
        var message = seed.message() != null ? seed.message() : "";
        if (message.length() > MAX_PROMPT_INPUT_BYTES
                || message.getBytes(StandardCharsets.UTF_8).length > MAX_PROMPT_INPUT_BYTES) {
            logger.debug("Durable run {}: prompt larger than {} bytes, no prompt seed recorded",
                    runId, MAX_PROMPT_INPUT_BYTES);
            return false;
        }
        var key = EffectKeys.promptInput(runId);
        var runJournal = context.journal();
        try {
            if (runJournal.lookupCommitted(runId, key).isPresent()) {
                return false;
            }
            runJournal.appendPending(runId, EffectKind.PROMPT_INPUT, key,
                    EffectKeys.sha256Hex(seed.endpointPath(), seed.model(), seed.toolsDigest(), seed.userId()));
            runJournal.commit(runId, key, PromptSeeds.serialize(seed));
            return true;
        } catch (RejectedExecutionException e) {
            logger.warn("Durable run {}: journal rejected the prompt seed; the run goes on without one: {}",
                    runId, e.getMessage());
            return false;
        }
    }

    /**
     * Take over a crashed run for a re-drive. Claims the (now free or expired)
     * lease, reads the recorded {@link EffectRecord.PromptSeed} and
     * {@link EffectRecord.RunSeed}, and — fail-closed —
     * refuses if the requester is not the run's principal (Inv #6). On success it
     * opens a <em>replay-mode</em> scope, which the caller attaches to the
     * re-drive's session, so the re-drive replays every
     * committed round and tool from the journal (zero provider HTTP, side effects
     * run at most once) and only the uncommitted tail executes live. The caller
     * reconstructs the request from the returned seed plus its live tool set,
     * drives the runtime, and calls {@link #completeDrive} on the terminal path.
     *
     * @param runId             the run to resume
     * @param requesterPrincipal the principal requesting the resume
     * @return {@link ResumeOutcome.Resume} with the installed scope and seed,
     *         {@link ResumeOutcome.Refused} for a foreign principal, or
     *         {@link ResumeOutcome.None} when there is nothing to resume
     */
    public ResumeOutcome beginResume(String runId, String requesterPrincipal) {
        Objects.requireNonNull(requesterPrincipal, "requesterPrincipal");
        return beginResume(runId, requesterPrincipal::equals, "owner", true);
    }

    /**
     * Take over a crashed run for an <em>admin</em> re-drive. Identical to
     * {@link #beginResume} but the per-run owner check is bypassed: the caller is
     * authorized by an admin role at the endpoint's authz gate, not by run
     * ownership (Correctness Invariant #6 is enforced there). Use only behind an
     * authenticated, role-checked admin surface.
     *
     * @param runId the run to resume
     */
    public ResumeOutcome beginResumeAsAdmin(String runId) {
        return beginResume(runId, userId -> true, "admin", true);
    }

    /**
     * Take over a run parked on a human's question to drive its body again,
     * now that its question ended or its node restarted: what
     * {@link #beginResume} does, without its principal check and without
     * declining a parked run. Only the application's
     * {@link ParkedRuns} mints the {@code token}, for a run it holds waking
     * or restoring; the run's principal was checked when its answer was
     * (Correctness Invariant #6). Once the lease is claimed the journal is
     * read again: a run no park holds any more is not driven
     * ({@link ResumeOutcome.None#notParked()}), nor is one whose park another
     * node that is alive recorded ({@link ResumeOutcome.None#parkedElsewhere()}:
     * that node holds it, and its answer or its timer wakes it there); either
     * way the lease is given back.
     *
     * @param token the run to drive, from the application's parked runs
     */
    public ResumeOutcome beginWake(ParkedRuns.Token token) {
        Objects.requireNonNull(token, "token");
        var outcome = beginResume(token.runId(), userId -> true, "wake", false);
        if (outcome instanceof ResumeOutcome.Resume resume) {
            // The run parked: the drive that finishes it closes its park.
            resume.context().noteParkRecorded();
        }
        return outcome;
    }

    /**
     * Whether the journal records {@code runId} as held by a park
     * ({@link ParkRecord#scan}, {@link ParkRecord.Scan#live()}): it waits on
     * its question, or its question ended and the run is not finished yet.
     * Such a run is driven on by its answer, its deadline or its park timer,
     * never resumed.
     */
    boolean parkedInJournal(String runId) {
        return ParkRecord.scan(journal.fold(runId)).map(ParkRecord.Scan::live).orElse(false);
    }

    /**
     * Close the last park of {@code runId}, the run ending: a committed
     * {@link EffectKeys#humanInputParkClosed} marker, so its timer, a
     * reconcile or a resume finds nothing left to wake
     * ({@link ParkRecord.Scan#closed()}). Called holding the run's lease,
     * before it is marked terminal. A run that never parked, or whose park is
     * closed already, is left as it is. A journal that refuses the marker
     * (its effect cap, an I/O error) is logged: the run still ends.
     *
     * @return whether the park is closed (or there was none)
     */
    boolean closePark(String runId) {
        try {
            var scan = ParkRecord.scan(journal.fold(runId)).orElse(null);
            if (scan == null || scan.closed()) {
                return true;
            }
            var key = EffectKeys.humanInputParkClosed(scan.stepKey());
            journal.appendPending(runId, EffectKind.HUMAN_INPUT, key,
                    EffectKeys.sha256Hex("human-input-park-closed", scan.stepKey()));
            journal.commit(runId, key, "{}");
            return true;
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: the end of its park could not be recorded ({}); a later fire of its "
                    + "park timer may drive it again", runId, e.toString());
            return false;
        }
    }

    private ResumeOutcome beginResume(String runId,
                                      java.util.function.Predicate<String> principalOk,
                                      String by, boolean declineParked) {
        Objects.requireNonNull(runId, "runId");
        if (!enabled()) {
            return new ResumeOutcome.None("durable runs disabled");
        }
        if (declineParked && parkedInJournal(runId)) {
            // Checked before the lease is claimed: a run parked on a question is
            // its answer's or its timer's to wake, and no lease is taken from it.
            // A requester other than the run's principal is refused first, as for
            // any run (a seed that cannot be read refuses all but an admin), so
            // it cannot make the park be looked at (DurableRunResumer#noteParked).
            if (!principalOk.test(seedPrincipal(runId).orElse(null))) {
                logger.warn("Durable run {}: resume refused — requester is not the run principal", runId);
                return new ResumeOutcome.Refused(runId);
            }
            logger.info("Durable run {}: parked on a human's question; not resuming", runId);
            return ResumeOutcome.None.parked();
        }
        if (!journal.claimLease(runId, owner, config.leaseTtl())) {
            logger.info("Durable run {}: still leased by a live driver; not resuming", runId);
            return ResumeOutcome.None.leased();
        }
        if (!declineParked) {
            var park = parkUnderLease(runId);
            if (park != ParkUnderLease.OURS) {
                // A wake decided on before the lease was claimed: the run may
                // have been driven to its end since (on another node sharing the
                // journal, its history retained), or parked again by another
                // node that is alive (it restored the run first): not driven
                // again here. A lease that cannot be given back lapses; that is
                // no reason to count this wake as one that failed to start.
                releaseLeaseQuietly(runId);
                if (park == ParkUnderLease.NONE) {
                    logger.info("Durable run {}: no longer held by its park; not woken", runId);
                    return ResumeOutcome.None.notParked();
                }
                logger.info("Durable run {}: parked by another live node; not woken here", runId);
                return ResumeOutcome.None.parkedElsewhere();
            }
        }
        var promptRecord = journal.lookupCommitted(runId, EffectKeys.promptInput(runId));
        var seedRecord = journal.lookupCommitted(runId, EffectKeys.runInput(runId));
        if (promptRecord.isEmpty() && seedRecord.isEmpty()) {
            // No input seed → nothing to re-drive (a completed+pruned run, or one
            // that crashed before it recorded a seed). Give the
            // lease back so we never strand it (Inv #1/#2).
            journal.releaseLease(runId, owner);
            return new ResumeOutcome.None("no run seed");
        }
        // Each seed is read on its own: one that cannot be read (a corrupt row,
        // a shape this version does not know) leaves the run resumable from
        // the other.
        EffectRecord.PromptSeed prompt = null;
        EffectRecord.RunSeed seed = null;
        if (promptRecord.isPresent()) {
            try {
                prompt = PromptSeeds.deserialize(promptRecord.get().resultPayload());
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: unreadable @Prompt input seed", runId, e);
            }
        }
        if (seedRecord.isPresent()) {
            try {
                seed = RunSeeds.deserialize(seedRecord.get().resultPayload());
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: unreadable runtime request seed", runId, e);
            }
        }
        if (prompt == null && seed == null) {
            journal.releaseLease(runId, owner);
            logger.warn("Durable run {}: no readable seed; not resuming", runId);
            return new ResumeOutcome.None("unreadable seed");
        }
        // Both seeds carry the run's principal; whichever was found is checked.
        var userId = prompt != null ? prompt.userId() : seed.userId();
        var endpointPath = prompt != null ? prompt.endpointPath() : seed.endpointPath();
        if (!principalOk.test(userId)) {
            journal.releaseLease(runId, owner);
            logger.warn("Durable run {}: resume refused — requester is not the run principal", runId);
            return new ResumeOutcome.Refused(runId);
        }
        var ctx = new DurableRunContext(runId, journal, true, owner, userId, endpointPath, approvalExpiry,
                config.leaseTtl());
        keepRenewed(ctx);
        // The model turns the run committed count against its budget
        // (ModelTurnMemo.MAX_RUN_BYTES) on this drive too.
        ctx.seedModelTurnBytes(committedModelTurnBytes(runId));
        logger.info("Durable run {}: resuming in replay mode ({})", runId, by);
        return new ResumeOutcome.Resume(ctx, seed, prompt);
    }

    /** What the journal says of a run's park, read with the run's lease held. */
    private enum ParkUnderLease {
        /** No park holds the run any more. */
        NONE,
        /** A park holds it, recorded by this node, by none, or by a node that is gone. */
        OURS,
        /** A park holds it, recorded by another node that is alive. */
        ELSEWHERE
    }

    /**
     * Whether a park still holds {@code runId} ({@link ParkRecord.Scan#live()}),
     * and by which node, read again with its lease held. A park another node
     * recorded is that node's while the journal says it is alive
     * ({@link EffectJournal#isNodeAlive}); a journal that cannot tell is
     * taken to say it is, so a run is never driven twice on a failed read.
     * The lease is given back when the journal cannot be read, and the
     * failure propagates.
     */
    private ParkUnderLease parkUnderLease(String runId) {
        try {
            var scan = ParkRecord.scan(journal.fold(runId)).filter(ParkRecord.Scan::live).orElse(null);
            if (scan == null) {
                return ParkUnderLease.NONE;
            }
            var parkedBy = scan.record().owner();
            if (parkedBy == null || parkedBy.equals(owner)) {
                return ParkUnderLease.OURS;
            }
            boolean alive;
            try {
                alive = journal.isNodeAlive(parkedBy);
            } catch (RuntimeException e) {
                logger.warn("Node {}: whether it is alive could not be read ({}); its parked run {} is left to it",
                        parkedBy, e.toString(), runId);
                alive = true;
            }
            return alive ? ParkUnderLease.ELSEWHERE : ParkUnderLease.OURS;
        } catch (RuntimeException e) {
            try {
                journal.releaseLease(runId, owner);
            } catch (RuntimeException releaseFailure) {
                e.addSuppressed(releaseFailure);
            }
            throw e;
        }
    }

    /** Give the lease of {@code runId} back; a failure is logged, and the lease lapses. */
    private void releaseLeaseQuietly(String runId) {
        try {
            journal.releaseLease(runId, owner);
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its lease could not be given back ({}); it lapses", runId, e.toString());
        }
    }

    /**
     * The principal the seeds of {@code runId} record, read with no lease
     * held: its {@code @Prompt} input's, else its runtime request's; empty
     * when neither can be read.
     */
    private Optional<String> seedPrincipal(String runId) {
        try {
            var prompt = journal.lookupCommitted(runId, EffectKeys.promptInput(runId));
            if (prompt.isPresent()) {
                return Optional.ofNullable(PromptSeeds.deserialize(prompt.get().resultPayload()).userId());
            }
        } catch (RuntimeException e) {
            logger.debug("Durable run {}: unreadable @Prompt input seed", runId, e);
        }
        try {
            return journal.lookupCommitted(runId, EffectKeys.runInput(runId))
                    .map(record -> RunSeeds.deserialize(record.resultPayload()).userId());
        } catch (RuntimeException e) {
            logger.debug("Durable run {}: unreadable runtime request seed", runId, e);
            return Optional.empty();
        }
    }

    /**
     * Renew the lease of the drive {@code context} while it lives, and track
     * it so {@link #close()} stops its renewal. It is no longer tracked once
     * its renewal stops: the drive ended, its ticker found the run lost, or
     * the spine closed.
     */
    private void keepRenewed(DurableRunContext context) {
        renewing.add(context);
        context.keepLeaseRenewed((tick, period) -> {
            var stop = leaseTicker.schedule(() -> {
                var goesOn = tick.getAsBoolean();
                if (!goesOn) {
                    renewing.remove(context);
                }
                return goesOn;
            }, period);
            return () -> {
                renewing.remove(context);
                stop.run();
            };
        });
        if (closed) {
            // close() ran while this drive began: it renews nothing either.
            context.stopLeaseRenewal();
            renewing.remove(context);
        }
    }

    /**
     * The number of drives whose lease this spine renews now.
     */
    int renewingDrives() {
        return renewing.size();
    }

    /**
     * Stop renewing the lease of every drive this spine handed out, for the
     * shutdown of the application that created it: a drive still blocked then
     * (an approval wait, a hung tool) no longer holds its run, whose lease
     * lapses after {@link DurableRunConfig#leaseTtl()} so another node can
     * resume it. A drive that ends later is still completed or released; one
     * begun after this call is not renewed. Neither the journal nor any lease
     * is touched. Idempotent.
     */
    public void close() {
        closed = true;
        for (var context : renewing) {
            context.stopLeaseRenewal();
        }
        renewing.clear();
    }

    /**
     * The bytes of the {@link EffectKind#MODEL_TURN} records {@code runId}
     * committed. A history that cannot be read counts as the whole budget, so
     * the resumed drive records no more turns rather than outgrow it.
     */
    private long committedModelTurnBytes(String runId) {
        try {
            long total = 0;
            for (var effect : journal.fold(runId)) {
                if (effect.kind() == EffectKind.MODEL_TURN && effect.status() == EffectStatus.COMMITTED
                        && effect.resultPayload() != null) {
                    total += effect.resultPayload().getBytes(StandardCharsets.UTF_8).length;
                }
            }
            return total;
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its history could not be read ({}); no more model turns are recorded",
                    runId, e.toString());
            return ModelTurnMemo.MAX_RUN_BYTES;
        }
    }

    /**
     * What renews a live drive's lease: runs a tick every {@code period}
     * until the tick returns {@code false} or the returned handle is run. The
     * spine starts it when it hands a drive's scope out and stops it when the
     * drive ends ({@link #completeDrive}, {@link #releaseDrive}, or
     * {@link DurableRunContext#markEnded()}); a tick never renews once the
     * drive ended.
     */
    @FunctionalInterface
    public interface LeaseTicker {

        /**
         * Start ticking.
         *
         * @param tick   renews the lease; {@code false} stops the ticker
         * @param period the time between two ticks
         * @return the handle that stops the ticker; idempotent
         */
        Runnable schedule(BooleanSupplier tick, Duration period);

        /** One virtual thread per drive, waiting {@code period} between ticks. */
        LeaseTicker VIRTUAL_THREAD = (tick, period) -> {
            var stopped = new CountDownLatch(1);
            Thread.ofVirtual().name("atmosphere-durable-lease").start(() -> {
                try {
                    while (!stopped.await(period.toNanos(), TimeUnit.NANOSECONDS) && tick.getAsBoolean()) {
                        // renewed; wait for the next tick
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            return stopped::countDown;
        };
    }

    /**
     * The result of a {@link #beginResume} attempt: a resumable run with its
     * installed scope and seed, a security refusal, or nothing to resume.
     */
    public sealed interface ResumeOutcome {

        /**
         * The run is resumable: drive it from {@code prompt} (its {@code @Prompt}
         * body invoked again) or {@code seed} (its runtime re-driven), then
         * {@code completeDrive(context, …)}; or, when nothing could drive it,
         * {@code releaseDrive(context)}. At least one seed is present.
         *
         * @param context the replay-mode scope, holding the lease
         * @param seed    the runtime's recorded request ({@link EffectKind#RUN_INPUT}),
         *                or {@code null} when the runtime recorded none (only
         *                BuiltIn does)
         * @param prompt  the recorded {@code @Prompt} input
         *                ({@link EffectKind#PROMPT_INPUT}), or {@code null}
         */
        record Resume(DurableRunContext context, EffectRecord.RunSeed seed, EffectRecord.PromptSeed prompt)
                implements ResumeOutcome {

            /** A run resumable from its runtime's recorded request only. */
            public Resume(DurableRunContext context, EffectRecord.RunSeed seed) {
                this(context, seed, null);
            }
        }

        /**
         * Nothing to resume (disabled, no seed, lease still live, unreadable
         * seed, a park holds the run, or, for a wake, none does any more).
         */
        record None(String reason) implements ResumeOutcome {

            private static final String PARKED = "run parked";

            private static final String LEASED = "run still leased";

            private static final String NOT_PARKED = "run no longer parked";

            private static final String PARKED_ELSEWHERE = "run parked by another live node";

            /** Not resumed: a park holds the run ({@link DurableRunSpine#beginResume}). */
            public static None parked() {
                return new None(PARKED);
            }

            /** Whether a park holds the run ({@link #parked()}). */
            public boolean isParked() {
                return PARKED.equals(reason);
            }

            /**
             * Not resumed: another owner holds the run's lease, live or not
             * lapsed yet ({@link DurableRunSpine#beginResume}); nothing was claimed.
             */
            public static None leased() {
                return new None(LEASED);
            }

            /** Whether another owner held the run's lease ({@link #leased()}). */
            public boolean isLeased() {
                return LEASED.equals(reason);
            }

            /**
             * Not woken: once its lease was claimed, the run's journal showed
             * no park holding it any more (it was driven to its end since, or
             * its question withdrawn) ({@link DurableRunSpine#beginWake}); the
             * lease was given back.
             */
            public static None notParked() {
                return new None(NOT_PARKED);
            }

            /** Whether no park held the run any more ({@link #notParked()}). */
            public boolean isNotParked() {
                return NOT_PARKED.equals(reason);
            }

            /**
             * Not woken: once its lease was claimed, the run's journal showed
             * it parked by another node that is alive, which holds it
             * ({@link DurableRunSpine#beginWake}); the lease was given back.
             */
            public static None parkedElsewhere() {
                return new None(PARKED_ELSEWHERE);
            }

            /** Whether another live node parked the run ({@link #parkedElsewhere()}). */
            public boolean isParkedElsewhere() {
                return PARKED_ELSEWHERE.equals(reason);
            }
        }

        /** A run exists but the requester is not its principal — refused (Inv #6). */
        record Refused(String runId) implements ResumeOutcome {
        }
    }
}
