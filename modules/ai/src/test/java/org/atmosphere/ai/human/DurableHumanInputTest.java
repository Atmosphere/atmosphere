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

import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;

import static org.atmosphere.ai.human.HumanDeskTestSupport.Turn;
import static org.atmosphere.ai.human.HumanDeskTestSupport.asking;
import static org.atmosphere.ai.human.HumanDeskTestSupport.deny;
import static org.atmosphere.ai.human.HumanDeskTestSupport.respond;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * A durable run records each answer to a human as a {@code HUMAN_INPUT} step:
 * a run resumed after a crash receives the recorded answer without asking
 * again, a withdrawn question is asked again under the same request id, and
 * another principal's drive never receives the answer.
 */
class DurableHumanInputTest {

    private static final String RUN = "run-human";
    private static final Duration TTL = Duration.ofMinutes(5);

    record Refund(int amount, String reason) {
    }

    private final List<Turn> turns = new ArrayList<>();
    private EffectJournal journal;
    private HumanInputs inputs;
    private String owner;
    private int drives;

    @BeforeEach
    void setUp() {
        journal = new InMemoryEffectJournal();
        inputs = HumanInputs.create(HumanInputs.DEFAULT_CAPACITY);
    }

    @AfterEach
    void tearDown() {
        turns.forEach(Turn::close);
        inputs.close();
    }

    /** The next drive of the run, for {@code user}: the first one live, a later one a takeover in replay mode. */
    private Turn drive(String user) {
        if (owner != null) {
            journal.releaseLease(RUN, owner);
        }
        owner = "node-" + (++drives);
        journal.claimLease(RUN, owner, TTL);
        var turn = new Turn("conn-" + drives, user);
        turn.session.putInjectable(DurableRunContext.class,
                new DurableRunContext(RUN, journal, drives > 1, owner, user));
        turns.add(turn);
        return turn;
    }

    private HumanAnswer<Refund> ask(Turn turn) throws Exception {
        return HumanDesk.of(inputs).forTurn(turn.session)
                .ask(HumanQuestion.of("refund", "How much?", Refund.class));
    }

    private static HumanInputs.Answerer as(String user) {
        return new HumanInputs.Answerer(user, "conn-answering", Set.of());
    }

    private EffectRecord record() {
        return record("alice");
    }

    private EffectRecord record(String user) {
        var key = EffectKeys.humanInput(RUN, "refund", user, 0);
        return journal.fold(RUN).stream()
                .filter(e -> e.kind() == EffectKind.HUMAN_INPUT && e.idempotencyKey().equals(key))
                .findFirst().orElseThrow(() -> new AssertionError("no human input recorded"));
    }

    @Test
    void anAnswerGivenBeforeACrashIsReplayedWithoutAskingAgain() throws Exception {
        var first = drive("alice");
        var asking = asking(() -> {
            try {
                return ask(first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        var question = first.nextQuestion();
        assertEquals(HumanInputs.ID_PREFIX + EffectKeys.humanInput(RUN, "refund", "alice", 0).substring(0, 24),
                question.requestId(), "the request id is the step key's, the same on every drive");
        inputs.answer(respond(question.requestId(), "{\"amount\":7,\"reason\":\"late\"}"), as("alice"));
        assertEquals(new HumanAnswer.Given<>(new Refund(7, "late"), "alice"), asking.await());
        assertEquals(EffectStatus.COMMITTED, record().status());

        // The node crashed after the answer; another node resumes the run.
        var resumed = drive("alice");
        var replayed = ask(resumed);

        assertEquals(new HumanAnswer.Given<>(new Refund(7, "late"), "alice"), replayed);
        assertFalse(resumed.showedQuestionWithin(100), "a replayed answer shows no question");
        assertEquals(0, inputs.pendingCount(), "a replayed answer leaves nothing pending");
    }

    @Test
    void aDeclineAndAnExpiryAreReplayedAsRecorded() throws Exception {
        var first = drive("alice");
        var declined = asking(() -> HumanDesk.of(inputs).forTurn(first.session)
                .ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        inputs.answer(deny(first.nextQuestion().requestId(), "too risky"), as("alice"));
        assertEquals(new HumanAnswer.Declined<>("alice", "too risky"), declined.await());
        var expired = HumanDesk.of(inputs).forTurn(first.session)
                .ask(HumanQuestion.of("ship", "Ship again?", Boolean.class).timeout(Duration.ofMillis(200)));
        assertInstanceOf(HumanAnswer.Expired.class, expired);

        var resumed = drive("alice");
        var desk = HumanDesk.of(inputs).forTurn(resumed.session);
        assertEquals(new HumanAnswer.Declined<>("alice", "too risky"),
                desk.ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        assertEquals(expired, desk.ask(HumanQuestion.of("ship", "Ship again?", Boolean.class)),
                "the second occurrence of the key replays its own record");
        assertFalse(resumed.showedQuestionWithin(100));
    }

    @Test
    void aWithdrawnQuestionIsAskedAgainUnderTheSameIdThenReplayed() throws Exception {
        var first = drive("alice");
        var asking = asking(() -> {
            try {
                return ask(first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        var firstId = first.nextQuestion().requestId();
        first.session.cancelInflight(RunCancelledException.Reason.DISCONNECT);
        assertEquals(new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.DISCONNECT), asking.await());
        assertEquals(EffectStatus.FAILED, record().status(), "a withdrawn question is not an answer");

        var second = drive("alice");
        var again = asking(() -> {
            try {
                return ask(second);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        var secondId = second.nextQuestion().requestId();
        assertEquals(firstId, secondId, "a reattached client's card answers the resumed question");
        inputs.answer(respond(secondId, "{\"amount\":3,\"reason\":\"ok\"}"), as("alice"));
        assertEquals(new HumanAnswer.Given<>(new Refund(3, "ok"), "alice"), again.await());
        assertEquals(EffectStatus.COMMITTED, record().status());

        assertEquals(new HumanAnswer.Given<>(new Refund(3, "ok"), "alice"), ask(drive("alice")));
    }

    @Test
    void anotherPrincipalsDriveIsAskedLiveAndLeavesTheRecordAlone() throws Exception {
        var first = drive("alice");
        var asking = asking(() -> {
            try {
                return ask(first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        inputs.answer(respond(first.nextQuestion().requestId(), "{\"amount\":7,\"reason\":\"a\"}"), as("alice"));
        asking.await();
        var recorded = record();

        var bobs = drive("bob");
        var bobAsking = asking(() -> {
            try {
                return ask(bobs);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        var question = bobs.nextQuestion();
        inputs.answer(respond(question.requestId(), "{\"amount\":99,\"reason\":\"b\"}"), as("bob"));

        assertEquals(new HumanAnswer.Given<>(new Refund(99, "b"), "bob"), bobAsking.await(),
                "bob is asked, never handed alice's answer");
        assertEquals(recorded.resultPayload(), record().resultPayload(), "alice's record is not overwritten");
        assertEquals(recorded.requestDigest(), record().requestDigest());
    }

    /**
     * A drive for alice asks and is withdrawn (its step failed), then a drive
     * for bob answers: bob's answer is recorded in a step of his own, so
     * alice's next drive asks her again rather than replaying bob's answer.
     */
    @Test
    void anotherPrincipalsAnswerIsNeverRecordedWhereTheFirstPrincipalsDriveLooksItUp() throws Exception {
        var first = drive("alice");
        var asking = asking(() -> {
            try {
                return ask(first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        var aliceId = first.nextQuestion().requestId();
        first.session.cancelInflight(RunCancelledException.Reason.DISCONNECT);
        assertInstanceOf(HumanAnswer.Withdrawn.class, asking.await());
        assertEquals(EffectStatus.FAILED, record("alice").status());

        var bobs = drive("bob");
        var bobAsking = asking(() -> {
            try {
                return ask(bobs);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        var bobId = bobs.nextQuestion().requestId();
        assertNotEquals(aliceId, bobId, "each principal's drive has a step, and a request id, of its own");
        inputs.answer(respond(bobId, "{\"amount\":99,\"reason\":\"b\"}"), as("bob"));
        assertEquals(new HumanAnswer.Given<>(new Refund(99, "b"), "bob"), bobAsking.await());
        assertEquals(EffectStatus.COMMITTED, record("bob").status());
        assertEquals(EffectStatus.FAILED, record("alice").status(), "alice's step keeps no answer of bob's");

        var again = drive("alice");
        var aliceAsking = asking(() -> {
            try {
                return ask(again);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        var question = again.nextQuestion();
        assertEquals(aliceId, question.requestId(), "alice is asked again, under her own id");
        inputs.answer(respond(question.requestId(), "{\"amount\":1,\"reason\":\"a\"}"), as("alice"));
        assertEquals(new HumanAnswer.Given<>(new Refund(1, "a"), "alice"), aliceAsking.await());
    }

    @Test
    void aDriveThatLostTheLeaseAsksLiveAndRecordsNothing() throws Exception {
        var first = drive("alice");
        // Another node took the run over before the question was asked.
        journal.releaseLease(RUN, owner);
        journal.claimLease(RUN, "node-thief", TTL);
        var asking = asking(() -> {
            try {
                return ask(first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        inputs.answer(respond(first.nextQuestion().requestId(), "{\"amount\":6,\"reason\":\"l\"}"), as("alice"));

        assertEquals(new HumanAnswer.Given<>(new Refund(6, "l"), "alice"), asking.await(),
                "the body still receives its answer");
        assertTrue(journal.fold(RUN).stream().noneMatch(e -> e.kind() == EffectKind.HUMAN_INPUT),
                "a drive without the lease records no step");
    }

    /**
     * A question its turn has no time left to show expires without being
     * asked, and is not recorded: a resume with time left asks it.
     */
    @Test
    void aQuestionExpiredUnseenIsNotRecordedAndAResumeAsksIt() throws Exception {
        var first = drive("alice");
        first.session.setTurnDeadline(java.time.Instant.now().plusMillis(500));
        assertInstanceOf(HumanAnswer.Expired.class, ask(first));
        assertFalse(first.showedQuestionWithin(100), "a question with no time left is never shown");
        assertTrue(journal.fold(RUN).stream().noneMatch(e -> e.kind() == EffectKind.HUMAN_INPUT),
                "nobody saw it: no expiry is recorded");

        var resumed = drive("alice");
        var asking = asking(() -> {
            try {
                return ask(resumed);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        inputs.answer(respond(resumed.nextQuestion().requestId(), "{\"amount\":8,\"reason\":\"r\"}"),
                as("alice"));
        assertEquals(new HumanAnswer.Given<>(new Refund(8, "r"), "alice"), asking.await());
    }

    @Test
    void theDigestFoldsInTheQuestionTheAnswerTypeAndThePrincipal() throws Exception {
        var alice = DurableHumanInput.digest("refund", Refund.class, "alice");
        assertNotEquals(alice, DurableHumanInput.digest("refund", Refund.class, "bob"));
        assertNotEquals(alice, DurableHumanInput.digest("refund", String.class, "alice"));
        assertNotEquals(alice, DurableHumanInput.digest("other", Refund.class, "alice"));

        var first = drive("alice");
        var asking = asking(() -> {
            try {
                return ask(first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        inputs.answer(respond(first.nextQuestion().requestId(), "{\"amount\":1,\"reason\":\"a\"}"), as("alice"));
        asking.await();
        assertEquals(alice, record().requestDigest());
    }

    @Test
    void aJournalThatRejectsTheStepLeavesTheQuestionLiveAndUnrecorded() throws Exception {
        journal = mock(EffectJournal.class, AdditionalAnswers.delegatesTo(new InMemoryEffectJournal()));
        doThrow(new RejectedExecutionException("cap reached")).when(journal)
                .appendPending(eq(RUN), eq(EffectKind.HUMAN_INPUT), anyString(), anyString());
        var first = drive("alice");
        var asking = asking(() -> {
            try {
                return ask(first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        inputs.answer(respond(first.nextQuestion().requestId(), "{\"amount\":2,\"reason\":\"x\"}"), as("alice"));

        assertEquals(new HumanAnswer.Given<>(new Refund(2, "x"), "alice"), asking.await(),
                "the body still receives its answer");
        assertTrue(journal.fold(RUN).stream().noneMatch(e -> e.kind() == EffectKind.HUMAN_INPUT));
    }

    @Test
    void aJournalFailingAtSettleNeverChangesTheAnswer() throws Exception {
        journal = mock(EffectJournal.class, AdditionalAnswers.delegatesTo(new InMemoryEffectJournal()));
        doThrow(new IllegalStateException("disk full")).when(journal).commit(eq(RUN), anyString(), any());
        doThrow(new IllegalStateException("disk full")).when(journal).commitIfPending(eq(RUN), anyString(), any());
        var first = drive("alice");
        var asking = asking(() -> {
            try {
                return ask(first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        inputs.answer(respond(first.nextQuestion().requestId(), "{\"amount\":4,\"reason\":\"y\"}"), as("alice"));

        assertEquals(new HumanAnswer.Given<>(new Refund(4, "y"), "alice"), asking.await());
        assertEquals(EffectStatus.PENDING, record().status());
    }

    @Test
    void anEndingCommittedFirstIsKeptWhenTheAnswerSettlesAfterIt() throws Exception {
        var real = new InMemoryEffectJournal();
        journal = mock(EffectJournal.class, AdditionalAnswers.delegatesTo(real));
        var expired = AnswerCodec.encode(new HumanAnswer.Expired<Refund>(Instant.parse("2026-12-01T00:00:00Z")));
        // Another writer (an expiry) commits the step between the answer and
        // its commit: the conditional commit must keep the first ending.
        doAnswer(call -> {
            real.commit(RUN, call.getArgument(1), expired);
            return real.commitIfPending(RUN, call.getArgument(1), call.getArgument(2));
        }).when(journal).commitIfPending(eq(RUN), anyString(), anyString());
        var first = drive("alice");
        var asking = asking(() -> {
            try {
                return ask(first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        inputs.answer(respond(first.nextQuestion().requestId(), "{\"amount\":6,\"reason\":\"w\"}"), as("alice"));

        assertEquals(new HumanAnswer.Given<>(new Refund(6, "w"), "alice"), asking.await(),
                "the body still receives the answer it was given");
        assertEquals(EffectStatus.COMMITTED, record().status());
        assertEquals(expired, record().resultPayload(), "the ending committed first is not overwritten");
        var key = record().idempotencyKey();
        verify(journal, never()).commit(eq(RUN), eq(key), eq(AnswerCodec.encode(
                new HumanAnswer.Given<>(new Refund(6, "w"), "alice"))));
    }

    @Test
    void aJournalThatCannotCommitConditionallyStillRecordsTheAnswer() throws Exception {
        var real = new InMemoryEffectJournal();
        journal = mock(EffectJournal.class, AdditionalAnswers.delegatesTo(real));
        doReturn(false).when(journal).supportsCommitIfPending();
        doThrow(new UnsupportedOperationException("no")).when(journal)
                .commitIfPending(anyString(), anyString(), any());
        var first = drive("alice");
        var asking = asking(() -> {
            try {
                return ask(first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        inputs.answer(respond(first.nextQuestion().requestId(), "{\"amount\":8,\"reason\":\"v\"}"), as("alice"));

        assertEquals(new HumanAnswer.Given<>(new Refund(8, "v"), "alice"), asking.await());
        assertEquals(EffectStatus.COMMITTED, record().status(), "the lookup-then-commit path records it");
        verify(journal, never()).commitIfPending(anyString(), anyString(), any());
    }

    @Test
    void anUnreadableRecordIsAskedAgain() throws Exception {
        var first = drive("alice");
        var key = EffectKeys.humanInput(RUN, "refund", "alice", 0);
        journal.appendPending(RUN, EffectKind.HUMAN_INPUT, key,
                DurableHumanInput.digest("refund", Refund.class, "alice"));
        journal.commit(RUN, key, "{\"outcome\":\"GIVEN\"}");

        var asking = asking(() -> {
            try {
                return ask(first);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        var question = first.nextQuestion();
        inputs.answer(respond(question.requestId(), "{\"amount\":5,\"reason\":\"z\"}"), as("alice"));
        assertInstanceOf(HumanAnswer.Given.class, asking.await());
    }
}
