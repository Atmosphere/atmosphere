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

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiStreamingSession;
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.ParkRecord;
import org.atmosphere.ai.resume.ParkSite;
import org.atmosphere.ai.resume.ParkTicket;
import org.atmosphere.ai.resume.RunReattachSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Parks a durable run on a question that outlives its turn, on the
 * {@code @Prompt} thread of a drive that may park (its first drive, or the
 * wake or restore drive of a run that parked), holding the run's lease: the
 * park is made durable first, then the thread unwinds.
 *
 * <ol>
 *   <li>The run is held in the application's {@code ParkedRuns}, within its cap.</li>
 *   <li>The question's step is recorded pending. Its deadline is the one a
 *       park record of an earlier drive holds (asking again never extends
 *       it), else now plus the question's timeout.</li>
 *   <li>The run's wake-up timer is armed at the deadline.</li>
 *   <li>The question is registered parked, answerable with no thread waiting.</li>
 *   <li>The park record is committed ({@link EffectKeys#humanInputPark}).</li>
 *   <li>The card goes out with the real deadline, then the
 *       {@value #PARKED_METADATA} metadata frame.</li>
 *   <li>The run's scope and session are latched parked and the session leaves
 *       the live turn's places.</li>
 *   <li>{@link HumanInputParked} is thrown.</li>
 * </ol>
 *
 * A step that fails undoes the ones before it, in reverse, and the question
 * waits live with the turn's clamp, as in a run that cannot park. A crash
 * between the timer and the park record leaves a timer with no record, which
 * its fire finds stale: nobody saw the card, so the question is asked again.
 */
final class HumanInputPark {

    private static final Logger logger = LoggerFactory.getLogger(HumanInputPark.class);

    /** The metadata frame that tells the client its run parked: {@code {requestId, expiresAt}}. */
    static final String PARKED_METADATA = "ai.run.parked";

    /** How long the undo of a park waits for an answer being recorded to be recorded or refused. */
    private static final Duration UNDO_WAIT = Duration.ofSeconds(30);

    /** How often the undo of a park looks again whether that answer was. */
    private static final Duration UNDO_POLL = Duration.ofMillis(5);

    /**
     * How a park attempt that did not park ended the question.
     *
     * @param answer how the question ended
     * @param settle whether the caller still records it ({@code false} when it
     *               is recorded already)
     */
    record Ended<T>(HumanAnswer<T> answer, boolean settle) {
    }

    private HumanInputPark() {
    }

    /**
     * Whether a question of {@code timeout} asked now outlives the turn of
     * {@code session}: it would be cut short at the turn's deadline less
     * {@code margin}. A turn with no deadline never cuts a question short.
     */
    static boolean outlivesTurn(AiStreamingSession session, Duration timeout, Duration margin) {
        var deadline = session.turnDeadline();
        return deadline.isPresent() && Instant.now().plus(timeout).isAfter(deadline.get().minus(margin));
    }

    /**
     * Park the run of {@code session} on {@code question}, or tell how the
     * question ended without parking.
     *
     * @return {@code null} when the run did not park: the question is asked
     *         live, its step recorded pending already when
     *         {@link DurableHumanInput#recorded()} says so; otherwise how the
     *         question ended without being asked live
     * @throws HumanInputParked once the run parked
     */
    static <T> Ended<T> park(AiStreamingSession session, ParkSite site, DurableHumanInput durable,
                             HumanQuestion<T> question, HumanInputs inputs,
                             Supplier<Optional<RunCancelledException.Reason>> cancelReason) {
        var context = durable.context();
        var runId = context.runId();
        var principal = context.userId();
        // Eligibility, cheapest first; any miss asks live.
        if (HumanInputs.ANONYMOUS.equals(principal) || RunReattachSupport.UNRESOLVED.equals(principal)) {
            // A parked run has no connection to match an anonymous answerer against.
            return null;
        }
        if (session.isClosed() || session.turnDeadline().map(end -> !end.isAfter(Instant.now())).orElse(false)) {
            // The turn ended (its watchdog timed it out, its client saw the end):
            // nothing is left to park, nor a card to show.
            return null;
        }
        if (!site.runs().parkingAvailable(runId)) {
            return null;
        }
        var timers = site.runs().parkTimers().orElse(null);
        if (timers == null) {
            return null;
        }
        var journal = context.journal();
        try {
            if (journal.lookupCommitted(runId, EffectKeys.promptInput(runId)).isEmpty()) {
                // No prompt seed: nothing could drive the body again.
                return null;
            }
        } catch (RuntimeException e) {
            logger.debug("Durable run {}: its prompt seed could not be read; its question waits live", runId, e);
            return null;
        }
        var parkedRuns = site.runs().parkedRuns();
        // A first drive takes a place under the cap; a wake or restore drive
        // parks its run again on its next question, in the place it holds.
        if (!parkedRuns.reserve(runId, site.endpointPath(), site.memoryKey()) && !parkedRuns.reenter(runId)) {
            return null;
        }
        var requestId = durable.requestId();
        var stepKey = durable.key();
        var parkKey = EffectKeys.humanInputPark(stepKey);
        // 1. The step, recorded pending; the deadline an earlier drive parked with.
        Instant deadline;
        ParkRecord recorded;
        try {
            var earlier = journal.lookupCommitted(runId, parkKey);
            recorded = earlier.isPresent() ? ParkRecord.decode(earlier.get().resultPayload()) : null;
            deadline = recorded != null ? recorded.deadline() : Instant.now().plus(question.timeout());
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: the park record of human input '{}' cannot be read ({}); it is asked live",
                    runId, question.key(), e.toString());
            parkedRuns.release(runId);
            return null;
        }
        durable.record();
        if (!durable.recorded()) {
            parkedRuns.release(runId);
            return null;
        }
        if (!deadline.isAfter(Instant.now())) {
            // Asked again past the deadline it parked with: the card was shown then.
            parkedRuns.release(runId);
            return new Ended<>(new HumanAnswer.Expired<>(deadline), true);
        }
        parkedRuns.question(runId, requestId, deadline);
        // 2. The wake-up timer, armed while the run's lease is held.
        try {
            timers.arm(runId, site.endpointPath(), deadline);
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its park timer could not be armed ({}); human input '{}' is asked live",
                    runId, e.toString(), question.key());
            parkedRuns.release(runId);
            return null;
        }
        // 3. The question, answerable with no thread waiting for it.
        HumanInputs.Pending<T> entry;
        try {
            entry = inputs.registerParked(question, new HumanInputs.Asker(principal, uuid -> false),
                    new HumanInputs.ParkedQuestion(requestId, runId, stepKey, deadline));
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: human input '{}' could not be registered parked ({}); it is asked live",
                    runId, question.key(), e.toString());
            cancelTimer(timers, runId);
            parkedRuns.release(runId);
            return null;
        }
        // 4. The park record: from now on the run is parked in its journal.
        try {
            if (recorded == null) {
                journal.appendPending(runId, EffectKind.HUMAN_INPUT, parkKey,
                        EffectKeys.sha256Hex("human-input-park", stepKey));
                journal.commitIfPending(runId, parkKey,
                        new ParkRecord(requestId, deadline, context.owner()).encode());
            } else if (!context.owner().equals(recorded.owner())) {
                // Parked again here, on a node other than the one that parked it
                // first (restored after that node was lost): the record names
                // this node, under the lease this drive holds, so another node's
                // reconcile pass leaves the run to this one while it lives.
                journal.commit(runId, parkKey, recorded.withOwner(context.owner()).encode());
            }
            // The drive that finishes the run closes its park.
            context.noteParkRecorded();
        } catch (RuntimeException e) {
            var answered = undo(parkedRuns, inputs, timers, runId, requestId, entry);
            if (answered != null) {
                // An answer was recorded meanwhile: the run goes on with it.
                return new Ended<>(answered, false);
            }
            logger.warn("Durable run {}: the park of human input '{}' could not be recorded ({}); it is asked live",
                    runId, question.key(), e.toString());
            return null;
        }
        // Cancelled while parking: the question ends withdrawn, the run does not park.
        var cancelled = cancelReason.get();
        if (cancelled.isPresent()) {
            var answered = undo(parkedRuns, inputs, timers, runId, requestId, entry);
            if (answered != null) {
                // An answer was recorded first: the run goes on with it.
                return new Ended<>(answered, false);
            }
            return new Ended<>(new HumanAnswer.Withdrawn<>(cancelled.get()), true);
        }
        // 5. The card, with the real deadline, then the parked frame.
        try {
            session.emit(new AiEvent.HumanInputRequired(requestId, question.key(), question.prompt(),
                    AnswerCodec.jsonSchema(question.answerType()), question.context(),
                    DefaultHumanDesk.TurnDesk.expiresIn(deadline)));
            var parked = new LinkedHashMap<String, Object>();
            parked.put("requestId", requestId);
            parked.put("expiresAt", deadline.toString());
            session.sendMetadata(PARKED_METADATA, parked);
        } catch (RuntimeException e) {
            logger.debug("Durable run {}: the card of parked human input '{}' could not be written", runId,
                    question.key(), e);
        }
        // 6. The latch: nothing the body does from now on reaches the run.
        context.markParked(new ParkTicket(runId, requestId, deadline));
        session.enterParked();
        session.detachParked();
        logger.info("Durable run {}: parked on human input '{}' ({}) until {}", runId, question.key(), requestId,
                deadline);
        // 7. Unwind.
        throw HumanInputParked.signal();
    }

    /**
     * Undo a park whose question is registered parked already (steps 3 and
     * on), once no answer to it is being recorded: an answer the journal
     * recorded first wins, and is returned; otherwise the question is no
     * longer answerable parked, the timer goes and the hold is given back.
     *
     * @return the answer recorded before the park was undone, or {@code null}
     */
    private static <T> HumanAnswer<T> undo(org.atmosphere.ai.resume.ParkedRuns parkedRuns, HumanInputs inputs,
                                           org.atmosphere.ai.resume.ParkTimers timers, String runId,
                                           String requestId, HumanInputs.Pending<T> entry) {
        // An answer being recorded (ParkedRuns#settleParking) decides first: the
        // hold is given back only once it was recorded or refused.
        // Waited out across an interrupt (a cancel interrupts the prompt thread),
        // which is set again afterwards: what the run goes on with is decided
        // by that answer, not by the interrupt.
        var until = System.nanoTime() + UNDO_WAIT.toNanos();
        var interrupted = false;
        var released = parkedRuns.release(runId);
        while (!released && System.nanoTime() < until) {
            try {
                Thread.sleep(UNDO_POLL);
            } catch (InterruptedException e) {
                interrupted = true;
            }
            released = parkedRuns.release(runId);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (!released) {
            // The journal hangs under that answer: the hold is given back all the same.
            logger.error("Durable run {}: an answer to {} was still being recorded after {}; the park is undone "
                    + "regardless", runId, requestId, UNDO_WAIT);
            parkedRuns.abandonParking(runId);
        }
        inputs.dropParked(requestId);
        var answered = entry.answer.getNow(null);
        if (answered != null) {
            // Recorded: the run goes on with it, its timer kept until the run ends.
            return answered;
        }
        cancelTimer(timers, runId);
        return null;
    }

    private static void cancelTimer(org.atmosphere.ai.resume.ParkTimers timers, String runId) {
        try {
            timers.cancel(runId);
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its park timer could not be cancelled ({}); its fire finds no park",
                    runId, e.toString());
        }
    }
}
