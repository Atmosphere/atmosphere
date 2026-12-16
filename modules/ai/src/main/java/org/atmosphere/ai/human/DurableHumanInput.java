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
package org.atmosphere.ai.human;

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;

/**
 * One question of a durable run, recorded as an {@link EffectKind#HUMAN_INPUT}
 * step: looked up before it is asked (a committed answer is returned without
 * asking), recorded pending before it is asked, and settled with its answer.
 *
 * <p>The key is the question's key, the run's principal and the question's
 * occurrence in the run ({@link EffectKeys#humanInput}); the request id the
 * client sees is {@code hin_} followed by the key's first 24 hex characters,
 * the same on every drive of the run for that principal, so a reattached
 * client's card answers the resumed question. A drive for another principal
 * has steps of its own: an answer recorded for one principal is never
 * replayed to another, nor overwritten by another's. The digest folds in the
 * question's key, its answer type and the run's principal: a step recorded
 * under another answer type is asked live and not recorded.</p>
 *
 * <p>A journal that cannot record (it rejects the step, it fails, or the
 * drive lost the run's lease) never changes the answer the body receives: the
 * question is asked live and not recorded, and the failure is logged.</p>
 */
final class DurableHumanInput {

    private static final Logger logger = LoggerFactory.getLogger(DurableHumanInput.class);

    private final DurableRunContext context;
    private final String questionKey;
    private final int occurrence;
    private final String key;
    private final String digest;
    /** Whether the step may be recorded: not when the key holds another principal's answer. */
    private boolean recordable = true;
    /** Whether the step was recorded pending by this drive. */
    private boolean recorded;
    /** Whether {@link #record()} ran: it records the step once. */
    private boolean recordTried;

    private DurableHumanInput(DurableRunContext context, HumanQuestion<?> question) {
        this.context = context;
        this.questionKey = question.key();
        this.occurrence = context.nextOccurrence(EffectKind.HUMAN_INPUT, questionKey);
        this.key = EffectKeys.humanInput(context.runId(), questionKey, context.userId(), occurrence);
        this.digest = digest(questionKey, question.answerType(), context.userId());
    }

    /**
     * The step of {@code question} in the durable run {@code session} drives;
     * {@code null} off the durable path.
     */
    static DurableHumanInput begin(StreamingSession session, HumanQuestion<?> question) {
        var context = DurableRunContext.of(session);
        if (context == null || context.journal() == EffectJournal.NOOP) {
            return null;
        }
        return new DurableHumanInput(context, question);
    }

    /** The request digest of a question: its key, its answer type and the run's principal. */
    static String digest(String questionKey, Class<?> answerType, String userId) {
        return EffectKeys.sha256Hex("human-input", questionKey, answerType.getName(), userId);
    }

    /** The key of the question's step in the run's journal. */
    String key() {
        return key;
    }

    /** The scope of the run that asks. */
    DurableRunContext context() {
        return context;
    }

    /** Whether {@link #record()} recorded the step pending. */
    boolean recorded() {
        return recorded;
    }

    /** The request id the client sees, the same on every drive of the run. */
    String requestId() {
        return HumanInputs.ID_PREFIX + key.substring(0, 24);
    }

    /** The answer this run recorded for the question, when it committed one for this principal. */
    <T> Optional<HumanAnswer<T>> replay(Class<T> answerType) {
        var runId = context.runId();
        try {
            var hit = context.journal().lookupCommitted(runId, key);
            if (hit.isEmpty()) {
                return Optional.empty();
            }
            if (!digest.equals(hit.get().requestDigest())) {
                // The key fixes the question and the principal: only the answer type differs.
                recordable = false;
                logger.warn("Durable run {}: human input '{}' (occurrence {}) was recorded for another "
                        + "answer type; it is asked live and not recorded", runId, questionKey, occurrence);
                return Optional.empty();
            }
            var answer = AnswerCodec.decode(hit.get().resultPayload(), answerType);
            logger.debug("Durable run {}: human input '{}' (occurrence {}) replayed from the journal",
                    runId, questionKey, occurrence);
            return Optional.of(answer);
        } catch (IllegalArgumentException e) {
            logger.warn("Durable run {}: the recorded answer to human input '{}' (occurrence {}) cannot be "
                    + "read ({}); it is asked again", runId, questionKey, occurrence, e.getMessage());
            return Optional.empty();
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: human input '{}' could not be looked up ({}); it is asked live",
                    runId, questionKey, e.toString());
            return Optional.empty();
        }
    }

    /**
     * Record the step pending before it is asked; it is asked live, unrecorded,
     * when that fails. Once per question: a later call does nothing.
     */
    void record() {
        if (!recordable || recordTried) {
            return;
        }
        recordTried = true;
        var runId = context.runId();
        try {
            if (!context.renewLease(context.leaseTtl())) {
                logger.warn("Durable run {}: its lease is held by another owner; human input '{}' is asked "
                        + "live and not recorded", runId, questionKey);
                return;
            }
            context.journal().appendPending(runId, EffectKind.HUMAN_INPUT, key, digest);
            recorded = true;
        } catch (RejectedExecutionException e) {
            logger.warn("Durable run {}: the journal rejected human input '{}' ({}); it is asked live and "
                    + "not recorded", runId, questionKey, e.getMessage());
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: human input '{}' could not be recorded ({}); it is asked live and "
                    + "not recorded", runId, questionKey, e.toString());
        }
    }

    /**
     * Record how the question ended: a given, declined or expired answer is
     * committed, unless the step is committed already (never overwritten); a
     * withdrawn question is marked failed, so a resume asks it again. On a
     * journal that {@linkplain EffectJournal#supportsCommitIfPending commits
     * conditionally} the check and the commit are one atomic step.
     */
    void settle(HumanAnswer<?> answer) {
        if (!recorded) {
            return;
        }
        var runId = context.runId();
        var journal = context.journal();
        try {
            if (!holdsLease()) {
                return;
            }
            if (answer instanceof HumanAnswer.Withdrawn<?> withdrawn) {
                journal.markFailed(runId, key, "withdrawn: " + withdrawn.reason().wire());
                return;
            }
            var payload = AnswerCodec.encode(answer);
            if (journal.supportsCommitIfPending()) {
                // One compare-and-set: of two endings racing (an answer, an
                // expiry), the one committed first is the one kept.
                if (!journal.commitIfPending(runId, key, payload)) {
                    logger.warn("Durable run {}: human input '{}' (occurrence {}) is committed already or no "
                            + "longer in the journal; its record is kept, not overwritten",
                            runId, questionKey, occurrence);
                }
                return;
            }
            // A journal that cannot commit conditionally: a lookup, then a
            // commit, which a concurrent writer can interleave.
            if (journal.lookupCommitted(runId, key).isPresent()) {
                logger.warn("Durable run {}: human input '{}' (occurrence {}) is committed already; its record "
                        + "is kept, not overwritten", runId, questionKey, occurrence);
                return;
            }
            journal.commit(runId, key, payload);
        } catch (RuntimeException e) {
            if (context.ended()) {
                logger.debug("Durable run {}: human input '{}' ended after its drive ended; not recorded",
                        runId, questionKey, e);
                return;
            }
            // The answer stands; only its record is lost, so a resume asks again.
            logger.warn("Durable run {}: the answer to human input '{}' could not be recorded ({}); a resume "
                    + "will ask again", runId, questionKey, e.toString());
        }
    }

    /** A recorded step that will not end with an answer: marked failed. */
    void abandon(String reason) {
        if (!recorded) {
            return;
        }
        try {
            if (holdsLease()) {
                context.journal().markFailed(context.runId(), key, reason);
            }
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: abandoned human input '{}' not marked failed ({})", context.runId(),
                    questionKey, e.toString());
        }
    }

    private boolean holdsLease() {
        if (context.renewLease(context.leaseTtl())) {
            return true;
        }
        if (context.ended()) {
            logger.debug("Durable run {}: human input '{}' ended after its drive ended; not recorded",
                    context.runId(), questionKey);
            return false;
        }
        logger.warn("Durable run {}: this drive lost the run's lease while human input '{}' waited; its "
                + "answer is not recorded, the node holding the run records it", context.runId(), questionKey);
        return false;
    }
}
