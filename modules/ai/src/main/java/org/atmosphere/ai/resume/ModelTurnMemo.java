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

import org.atmosphere.ai.StreamingSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;

/**
 * One model turn of a durable run, as the runtime dispatch of
 * {@code AiStreamingSession} and {@code AiPipeline} drives it
 * ({@link EffectKind#MODEL_TURN}): the same steps on both, so a turn is
 * recorded and replayed identically on either path (Correctness Invariant #7).
 *
 * <ol>
 *   <li>{@link #begin} takes the turn's ordinal, before the response cache is
 *       consulted, so every turn that reaches the dispatch counts, whether the
 *       cache, the journal or the runtime then answers it.</li>
 *   <li>{@link #replay()}: a committed turn recorded for the same request comes
 *       back from the journal; the caller writes it on the turn's decorated
 *       session ({@link ModelTurnFrames#replay}), so guardrails and output
 *       decorators see the replayed raw text as they saw the live one, and the
 *       runtime is not called.</li>
 *   <li>Otherwise {@link #record} wraps the session the runtime writes on in a
 *       {@link ModelTurnRecorder}, and {@link #settle} commits the turn only
 *       when it completed cleanly, within {@link #MAX_TURN_BYTES} and the run's
 *       {@link #MAX_RUN_BYTES}; any other end marks it failed, so no partial
 *       turn is ever committed.</li>
 * </ol>
 *
 * <p>What is recorded is the runtime's raw output, before guardrails and
 * output filters: it is stored at rest in the run's journal. The bundled
 * SQLite journal encrypts it when a cipher is installed
 * ({@code durable-runs.encryption-key}) and stores it in clear otherwise.</p>
 *
 * @since 4.0
 */
public final class ModelTurnMemo {

    private static final Logger logger = LoggerFactory.getLogger(ModelTurnMemo.class);

    /** The largest encoded model turn recorded, in bytes; a larger one runs live on resume. */
    public static final int MAX_TURN_BYTES = 1024 * 1024;

    /** The model-turn bytes one run records in all; past them its turns run live on resume. */
    public static final long MAX_RUN_BYTES = 16L * 1024 * 1024;

    private final DurableRunContext context;
    private final int ordinal;
    private final int outerTurn;
    private final String key;
    private final String digest;
    private boolean recordable = true;
    private boolean pending;
    private boolean settled;
    private Map<String, Integer> positionsAtDispatch;
    private ModelTurnRecorder recorder;

    private ModelTurnMemo(DurableRunContext context, int outerTurn, String model, String message) {
        this.context = context;
        this.outerTurn = outerTurn;
        this.ordinal = context.nextModelTurn();
        this.key = EffectKeys.modelTurn(context.runId(), ordinal);
        this.digest = EffectKeys.sha256Hex(model, message, context.userId());
    }

    /**
     * Begin the model turn about to dispatch on {@code session}'s run.
     *
     * @param session the turn's session, carrying the run's durable scope
     * @param model   the model the turn dispatches to
     * @param message the message it sends
     * @return the turn's memo, or {@code null} off the durable path
     */
    public static ModelTurnMemo begin(StreamingSession session, String model, String message) {
        var context = DurableRunContext.of(session);
        if (context == null || context.journal() == EffectJournal.NOOP) {
            return null;
        }
        return new ModelTurnMemo(context, context.modelTurn(), model, message);
    }

    /** The turn's ordinal in its run. */
    public int ordinal() {
        return ordinal;
    }

    /**
     * The turn as its run committed it, when it did, for the same model,
     * message and principal. A recorded turn for another request, or one that
     * cannot be read, is not replayed: the turn runs live and is not recorded,
     * logged at WARN. A replayed turn moves the run's step cursors as its first
     * drive did.
     */
    public Optional<ModelTurnFrames.Turn> replay() {
        var runId = context.runId();
        try {
            var hit = context.journal().lookupCommitted(runId, key);
            if (hit.isEmpty()) {
                return Optional.empty();
            }
            if (!digest.equals(hit.get().requestDigest())) {
                recordable = false;
                logger.warn("Durable run {}: model turn {} was recorded for another request; it runs live "
                        + "and is not recorded", runId, ordinal);
                return Optional.empty();
            }
            var turn = ModelTurnFrames.read(hit.get().resultPayload());
            context.advanceOccurrences(turn.advances());
            logger.debug("Durable run {}: model turn {} replayed from the journal", runId, ordinal);
            return Optional.of(turn);
        } catch (RuntimeException e) {
            recordable = false;
            logger.warn("Durable run {}: model turn {} could not be read from the journal ({}); it runs live "
                    + "and is not recorded", runId, ordinal, e.toString());
            return Optional.empty();
        }
    }

    /**
     * The session the runtime writes the turn on: {@code target} wrapped in a
     * {@link ModelTurnRecorder} with the turn recorded pending, or
     * {@code target} itself when the turn is not recorded (the journal rejects
     * it, the drive lost its lease, or the run holds a record of the turn,
     * committed or not, for another request).
     */
    public StreamingSession record(StreamingSession target) {
        if (!recordable || pending) {
            return target;
        }
        var runId = context.runId();
        try {
            if (!context.renewLease(context.leaseTtl())) {
                logger.warn("Durable run {}: its lease is held by another owner; model turn {} runs live "
                        + "and is not recorded", runId, ordinal);
                return target;
            }
            // A record of this turn the run holds already, committed or not,
            // keeps the request it was appended for: a turn of another request
            // committed under it would be replayed for that request.
            var recorded = context.modelTurnDigest(key);
            if (recorded != null && !recorded.equals(digest)) {
                logger.warn("Durable run {}: model turn {} was recorded for another request; it runs live "
                        + "and is not recorded", runId, ordinal);
                return target;
            }
            context.journal().appendPending(runId, EffectKind.MODEL_TURN, key, digest);
            context.noteModelTurn(key, digest);
        } catch (RejectedExecutionException e) {
            logger.warn("Durable run {}: the journal rejected model turn {} ({}); it runs live and is not "
                    + "recorded", runId, ordinal, e.getMessage());
            return target;
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: model turn {} could not be recorded ({}); it runs live",
                    runId, ordinal, e.toString());
            return target;
        }
        pending = true;
        positionsAtDispatch = context.occurrencePositions();
        recorder = new ModelTurnRecorder(target, MAX_TURN_BYTES);
        return recorder;
    }

    /**
     * End the turn, once: commit it when {@code clean} (it completed, did not
     * fail and was not cancelled) and its recorder holds the whole of it within
     * the bounds; otherwise mark it failed, logged at DEBUG, so a resume runs it
     * again. Nothing is recorded once this drive no longer holds the run's lease.
     * An outer model turn, when this one ran inside it, is the current one again.
     */
    public void settle(boolean clean) {
        if (settled) {
            return;
        }
        settled = true;
        context.resumeModelTurn(outerTurn);
        if (!pending) {
            return;
        }
        var runId = context.runId();
        var journal = context.journal();
        try {
            if (!holdsLease()) {
                return;
            }
            var reason = clean ? recorder.unrecordableReason() : "it did not end cleanly";
            String payload = null;
            if (reason == null) {
                payload = ModelTurnFrames.payload(recorder.frames(), advances());
                var size = payload.getBytes(StandardCharsets.UTF_8).length;
                if (size > MAX_TURN_BYTES) {
                    reason = "it is larger than " + MAX_TURN_BYTES + " bytes";
                } else if (!context.reserveModelTurnBytes(size, MAX_RUN_BYTES)) {
                    reason = "the run recorded " + MAX_RUN_BYTES + " bytes of model turns already";
                }
            }
            if (reason != null) {
                logger.debug("Durable run {}: model turn {} is not recorded: {}", runId, ordinal, reason);
                journal.markFailed(runId, key, reason);
                return;
            }
            if (journal.lookupCommitted(runId, key).isPresent()) {
                logger.warn("Durable run {}: model turn {} is committed already; its record is kept, "
                        + "not overwritten", runId, ordinal);
                return;
            }
            journal.commit(runId, key, payload);
        } catch (RuntimeException e) {
            if (context.ended()) {
                logger.debug("Durable run {}: model turn {} ended after its drive ended; not recorded",
                        runId, ordinal, e);
                return;
            }
            logger.warn("Durable run {}: the end of model turn {} could not be recorded ({}); a resume "
                    + "will run it again", runId, ordinal, e.toString());
        }
    }

    /**
     * Write {@code part} of the turn's exchange ({@code user} or
     * {@code assistant}) to the conversation memory once per run: {@code write}
     * runs unless the run's journal holds a committed write of that part of
     * this turn for the same conversation and user message
     * ({@link EffectKind#MEMORY_WRITE}), as when a resume drives the turn again,
     * replayed from the journal or live, on this node or another. A write that
     * runs is recorded pending before it and committed after it. A record of
     * that part left pending or failed for another exchange (a drive that
     * crashed or failed while its turn sent another user message) is not
     * reused: the write runs unrecorded.
     *
     * <p>A journal that cannot be read or rejects the record does not lose the
     * write: it runs unrecorded, logged at WARN. A drive that lost the run's
     * lease to another one leaves the write to that drive, which drives the
     * turn again; once this drive has ended, the write runs unrecorded.</p>
     *
     * @param part           {@code user} or {@code assistant}
     * @param conversationId the key the memory is written under
     * @param userMessage    the turn's user message
     * @param write          the memory write
     */
    public void writeMemoryOnce(String part, String conversationId, String userMessage, Runnable write) {
        var runId = context.runId();
        var journal = context.journal();
        var memoryKey = EffectKeys.memoryWrite(runId, ordinal, part);
        var memoryDigest = EffectKeys.sha256Hex(String.valueOf(conversationId), String.valueOf(userMessage));
        var recorded = false;
        try {
            var hit = journal.lookupCommitted(runId, memoryKey);
            if (hit.isPresent() && memoryDigest.equals(hit.get().requestDigest())) {
                logger.debug("Durable run {}: the {} message of model turn {} is in the conversation memory "
                        + "already; not written again", runId, part, ordinal);
                return;
            }
            String pendingDigest;
            if (hit.isPresent()) {
                logger.debug("Durable run {}: the {} message of model turn {} was recorded for another "
                        + "exchange; written unrecorded", runId, part, ordinal);
            } else if ((pendingDigest = context.memoryWriteDigest(memoryKey)) != null
                    && !memoryDigest.equals(pendingDigest)) {
                // A drive that crashed or failed left the record of another
                // exchange: reusing it would commit this write under its digest.
                logger.debug("Durable run {}: the {} message of model turn {} was recorded, not committed, for "
                        + "another exchange; written unrecorded", runId, part, ordinal);
            } else if (context.renewLease(context.leaseTtl())) {
                journal.appendPending(runId, EffectKind.MEMORY_WRITE, memoryKey, memoryDigest);
                context.noteMemoryWrite(memoryKey, memoryDigest);
                recorded = true;
            } else if (!context.ended()) {
                logger.warn("Durable run {}: this drive lost the run's lease; the {} message of model turn {} "
                        + "is left to the drive holding it", runId, part, ordinal);
                return;
            }
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: the memory write of the {} message of model turn {} could not be "
                    + "recorded ({}); written unrecorded", runId, part, ordinal, e.toString());
        }
        try {
            write.run();
        } catch (RuntimeException e) {
            if (recorded) {
                try {
                    journal.markFailed(runId, memoryKey, "the memory write failed: " + e);
                } catch (RuntimeException markFailure) {
                    logger.debug("Durable run {}: the failed memory write of model turn {} could not be "
                            + "marked failed", runId, ordinal, markFailure);
                }
            }
            throw e;
        }
        if (recorded) {
            try {
                journal.commit(runId, memoryKey, part);
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: the memory write of the {} message of model turn {} could not be "
                        + "committed ({}); a resume writes it again", runId, part, ordinal, e.toString());
            }
        }
    }

    private Map<String, Integer> advances() {
        var advances = new HashMap<String, Integer>();
        context.occurrencePositions().forEach((k, now) -> {
            var before = positionsAtDispatch.getOrDefault(k, 0);
            if (now > before) {
                advances.put(k, now - before);
            }
        });
        return advances;
    }

    private boolean holdsLease() {
        if (context.renewLease(context.leaseTtl())) {
            return true;
        }
        if (context.ended()) {
            logger.debug("Durable run {}: model turn {} ended after its drive ended; not recorded",
                    context.runId(), ordinal);
            return false;
        }
        logger.warn("Durable run {}: this drive lost the run's lease during model turn {}; its end is not "
                + "recorded", context.runId(), ordinal);
        return false;
    }
}
