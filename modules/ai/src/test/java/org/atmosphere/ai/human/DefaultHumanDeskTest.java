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
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.resume.RunReattachSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.atmosphere.ai.human.HumanDeskTestSupport.Turn;
import static org.atmosphere.ai.human.HumanDeskTestSupport.asking;
import static org.atmosphere.ai.human.HumanDeskTestSupport.deny;
import static org.atmosphere.ai.human.HumanDeskTestSupport.respond;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A {@code @Prompt} body asks a human through the desk of its turn: the
 * question is shown, waits for an answer from someone allowed to give it, and
 * ends exactly one way, leaving nothing pending.
 */
class DefaultHumanDeskTest {

    record Refund(int amount, String reason) {
    }

    private HumanInputs inputs;
    private Turn turn;

    @BeforeEach
    void setUp() {
        inputs = HumanInputs.create(HumanInputs.DEFAULT_CAPACITY);
        turn = new Turn("conn-alice", "alice");
    }

    @AfterEach
    void tearDown() {
        turn.close();
        inputs.close();
    }

    private HumanDesk desk() {
        return HumanDesk.of(inputs).forTurn(turn.session);
    }

    private static HumanInputs.Answerer alice() {
        return new HumanInputs.Answerer("alice", "conn-other", Set.of());
    }

    @Test
    void aGivenAnswerIsReadAsTheQuestionsRecordType() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("refund", "How much?", Refund.class)));
        var question = turn.nextQuestion();
        assertTrue(question.requestId().matches("hin_[0-9a-f]{24}"), question.requestId());
        assertEquals("refund", question.questionKey());
        assertTrue(question.jsonSchema().contains("\"amount\""), question.jsonSchema());
        assertTrue(inputs.isPending(question.requestId()));

        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED,
                inputs.answer(respond(question.requestId(), "{\"amount\":5,\"reason\":\"late\"}"), alice()));

        var answer = asking.await();
        assertEquals(new HumanAnswer.Given<>(new Refund(5, "late"), "alice"), answer);
        assertEquals(new Refund(5, "late"), answer.value().orElseThrow());
        assertEquals(0, inputs.pendingCount(), "an answered question leaves nothing pending");
    }

    @Test
    void aStringAnswerTakesABareStringOrAJsonOne() throws Exception {
        var bare = asking(() -> desk().ask(HumanQuestion.of("name", "Name?", String.class)));
        var first = turn.nextQuestion();
        assertEquals("{\"type\":\"string\"}", first.jsonSchema());
        inputs.answer(respond(first.requestId(), "Alice Liddell"), alice());
        assertEquals(new HumanAnswer.Given<>("Alice Liddell", "alice"), bare.await());

        var json = asking(() -> desk().ask(HumanQuestion.of("name", "Name?", String.class)));
        var second = turn.nextQuestion();
        inputs.answer(respond(second.requestId(), "\"quoted\""), alice());
        assertEquals(new HumanAnswer.Given<>("quoted", "alice"), json.await());
    }

    @Test
    void aDenyIsDeclinedWithItsTrimmedAndCappedReason() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        var question = turn.nextQuestion();
        inputs.answer(deny(question.requestId(), "  " + "x".repeat(5000) + "  "), alice());

        var answer = assertInstanceOf(HumanAnswer.Declined.class, asking.await());
        assertEquals("alice", answer.answeredBy());
        assertEquals(HumanInputs.MAX_REASON_CHARS, answer.reason().length());
        assertTrue(answer.value().isEmpty());
        assertEquals(0, inputs.pendingCount());
    }

    @Test
    void aDenyWithoutReasonIsDeclinedWithNone() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        inputs.answer(deny(turn.nextQuestion().requestId(), null), alice());
        assertEquals(new HumanAnswer.Declined<>("alice", null), asking.await());
    }

    @Test
    void anUnansweredQuestionExpiresAtItsTimeout() throws Exception {
        var started = Instant.now();
        var asking = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)
                .timeout(Duration.ofMillis(300))));
        var question = turn.nextQuestion();
        assertEquals(1, question.expiresIn());

        var answer = assertInstanceOf(HumanAnswer.Expired.class, asking.await());
        assertFalse(answer.deadline().isBefore(started.plusMillis(300)));
        assertFalse(inputs.isPending(question.requestId()), "an expired question leaves nothing pending");
        assertEquals(HumanInputs.AnswerOutcome.UNKNOWN,
                inputs.answer(respond(question.requestId(), "true"), alice()), "a late answer finds nothing");
    }

    @Test
    void aQuestionExpiresBeforeItsTurnsDeadline() throws Exception {
        var turnDeadline = Instant.now().plusMillis(2_500);
        turn.session.setTurnDeadline(turnDeadline);
        var asking = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        turn.nextQuestion();

        var answer = assertInstanceOf(HumanAnswer.Expired.class, asking.await());
        assertEquals(turnDeadline.minus(DefaultHumanDesk.TURN_MARGIN), answer.deadline(),
                "the turn's deadline less the margin bounds a question's five-minute timeout");
    }

    @Test
    void aCancelledTurnWithdrawsItsQuestionNeverDeclinesIt() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        var question = turn.nextQuestion();

        turn.session.cancelInflight(RunCancelledException.Reason.DISCONNECT);
        // The cancel withdrew the question on the cancelling thread, before
        // returning: an answer right after it finds the question ended.
        assertEquals(HumanInputs.AnswerOutcome.UNKNOWN, inputs.answer(respond(question.requestId(), "true"), alice()),
                "the cancel ends the question at once, not at the asker's next look");

        assertEquals(new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.DISCONNECT), asking.await());
        assertFalse(inputs.isPending(question.requestId()));
    }

    @Test
    void aCallersCancelDoesNotWithdrawTheQuestion() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        var question = turn.nextQuestion();

        // A CALLER cancel only cuts a model call short: the turn goes on.
        turn.session.cancelInflight(RunCancelledException.Reason.CALLER);
        Thread.sleep(400);
        assertTrue(inputs.isPending(question.requestId()));

        inputs.answer(respond(question.requestId(), "true"), alice());
        assertEquals(new HumanAnswer.Given<>(true, "alice"), asking.await());
    }

    @Test
    void aTurnCancelledBeforeTheQuestionIsWithdrawnWithoutShowingIt() throws Exception {
        turn.session.cancelInflight(RunCancelledException.Reason.OPERATOR);

        var answer = desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class));

        assertEquals(new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.OPERATOR), answer);
        assertFalse(turn.showedQuestionWithin(100));
        assertEquals(0, inputs.pendingCount());
    }

    @Test
    void anInterruptedAskerWithdrawsItsQuestionAndKeepsItsInterrupt() throws Exception {
        var stillInterrupted = new java.util.concurrent.atomic.AtomicBoolean();
        var asking = asking(() -> {
            var answer = desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class));
            stillInterrupted.set(Thread.currentThread().isInterrupted());
            return answer;
        });
        var question = turn.nextQuestion();

        asking.thread().interrupt();

        assertEquals(new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.CALLER), asking.await());
        assertTrue(stillInterrupted.get(), "the interrupt must be re-asserted for the body");
        assertFalse(inputs.isPending(question.requestId()));
    }

    @Test
    void aMalformedAnswerLeavesTheQuestionPending() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("refund", "How much?", Refund.class)));
        var id = turn.nextQuestion().requestId();

        assertEquals(HumanInputs.AnswerOutcome.MALFORMED, inputs.answer(respond(id, "{not json"), alice()));
        assertEquals(HumanInputs.AnswerOutcome.MALFORMED, inputs.answer(respond(id, "null"), alice()));
        assertEquals(HumanInputs.AnswerOutcome.MALFORMED, inputs.answer(respond(id, ""), alice()));
        assertEquals(HumanInputs.AnswerOutcome.MALFORMED,
                inputs.answer(respond(id, "{\"amount\":5,\"reason\":\"x\",\"extra\":1}"), alice()));
        assertEquals(HumanInputs.AnswerOutcome.MALFORMED,
                inputs.answer("/__approval/" + id + "/approve", alice()),
                "an action other than respond or deny is not an answer, and never a decline");
        assertTrue(inputs.isPending(id));
        assertFalse(asking.answer().isDone());

        inputs.answer(respond(id, "{\"amount\":1,\"reason\":\"ok\"}"), alice());
        assertEquals(new HumanAnswer.Given<>(new Refund(1, "ok"), "alice"), asking.await());
    }

    @Test
    void anAnswerOverSixtyFourKibibytesIsRefusedAndTheQuestionStaysPending() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("note", "Note?", String.class)));
        var id = turn.nextQuestion().requestId();

        assertEquals(HumanInputs.AnswerOutcome.TOO_LARGE,
                inputs.answer(respond(id, "x".repeat(65 * 1024)), alice()));
        assertEquals(HumanInputs.AnswerOutcome.TOO_LARGE,
                inputs.answer(respond(id, "é".repeat(33 * 1024)), alice()),
                "the bound is in UTF-8 bytes, not characters");
        assertTrue(inputs.isPending(id));

        inputs.answer(respond(id, "x".repeat(64 * 1024)), alice());
        assertEquals(64 * 1024, asking.await().value().orElseThrow().length());
    }

    @Test
    void anotherPrincipalIsRefusedAndTheQuestionStaysPending() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        var id = turn.nextQuestion().requestId();

        assertEquals(HumanInputs.AnswerOutcome.REFUSED,
                inputs.answer(respond(id, "true"), new HumanInputs.Answerer("bob", "conn-alice", Set.of())));
        assertEquals(HumanInputs.AnswerOutcome.REFUSED,
                inputs.answer(deny(id, "no"), HumanInputs.Answerer.pipeline("bob")));
        assertEquals(HumanInputs.AnswerOutcome.REFUSED,
                inputs.answer(respond(id, "true"), new HumanInputs.Answerer("bob", null, Set.of("lead"))),
                "a role the question does not name grants nothing");
        assertTrue(inputs.isPending(id));
        assertFalse(asking.answer().isDone());

        inputs.answer(respond(id, "false"), alice());
        assertEquals(new HumanAnswer.Given<>(false, "alice"), asking.await());
    }

    @Test
    void aHolderOfAReviewerRoleMayAnswer() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)
                .reviewers("lead", "ops")));
        var id = turn.nextQuestion().requestId();

        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED,
                inputs.answer(respond(id, "true"), new HumanInputs.Answerer("bob", "conn-bob", Set.of("ops"))));
        assertEquals(new HumanAnswer.Given<>(true, "bob"), asking.await());
    }

    @Test
    void anEndpointQuestionIsNeverAnsweredThroughAPipelineNorThePipelinesThroughAConnection() throws Exception {
        var endpoint = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)
                .reviewers("lead")));
        var endpointId = turn.nextQuestion().requestId();
        assertEquals(HumanInputs.AnswerOutcome.REFUSED,
                inputs.answer(respond(endpointId, "true"), HumanInputs.Answerer.pipeline("alice")),
                "the run's own user, asserted by a pipeline, does not answer an endpoint question");
        assertEquals(HumanInputs.AnswerOutcome.REFUSED,
                inputs.answer(respond(endpointId, "true"), new HumanInputs.Answerer("bob", null, Set.of("lead"))),
                "nor does a reviewer through a pipeline");
        assertTrue(inputs.isPending(endpointId));
        inputs.answer(respond(endpointId, "true"), alice());
        assertEquals(new HumanAnswer.Given<>(true, "alice"), endpoint.await());

        var pipelineSession = mock(StreamingSession.class);
        when(pipelineSession.sessionId()).thenReturn("pipeline-" + UUID.randomUUID());
        when(pipelineSession.turnDeadline()).thenReturn(Optional.empty());
        when(pipelineSession.injectables()).thenReturn(
                Map.of(org.atmosphere.ai.PipelineCaller.class, new org.atmosphere.ai.PipelineCaller("c", "alice")));
        var shown = new CompletableFuture<String>();
        doAnswer(invocation -> {
            shown.complete(((AiEvent.HumanInputRequired) invocation.getArgument(0)).requestId());
            return null;
        }).when(pipelineSession).emit(any(AiEvent.HumanInputRequired.class));
        var pipeline = asking(() -> HumanDesk.of(inputs).forTurn(pipelineSession)
                .ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        var pipelineId = shown.get(10, TimeUnit.SECONDS);
        assertEquals(HumanInputs.AnswerOutcome.REFUSED,
                inputs.answer(respond(pipelineId, "true"), new HumanInputs.Answerer("alice", "conn-alice", Set.of())),
                "the pipeline caller's user, on an endpoint connection, does not answer a pipeline question");
        assertTrue(inputs.isPending(pipelineId));
        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED,
                inputs.answer(respond(pipelineId, "false"), HumanInputs.Answerer.pipeline("alice")));
        assertEquals(new HumanAnswer.Given<>(false, "alice"), pipeline.await());
    }

    @Test
    void theFirstAcceptedAnswerWins() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)
                .reviewers("lead")));
        var id = turn.nextQuestion().requestId();
        var bob = new HumanInputs.Answerer("bob", "conn-bob", Set.of("lead"));

        var first = inputs.answer(respond(id, "true"), alice());
        var second = inputs.answer(deny(id, "no"), bob);

        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED, first);
        assertEquals(HumanInputs.AnswerOutcome.UNKNOWN, second);
        assertEquals(new HumanAnswer.Given<>(true, "alice"), asking.await());
    }

    @Test
    void anAnonymousRunIsAnsweredOnlyOnTheConnectionItsTurnIsRegisteredOn() throws Exception {
        try (var anonymous = new Turn("conn-anon", null)) {
            var asking = asking(() -> HumanDesk.of(inputs).forTurn(anonymous.session)
                    .ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
            var id = anonymous.nextQuestion().requestId();

            assertEquals(HumanInputs.AnswerOutcome.REFUSED, inputs.answer(respond(id, "true"),
                    new HumanInputs.Answerer(HumanInputs.ANONYMOUS, "conn-stranger", Set.of())));
            assertEquals(HumanInputs.AnswerOutcome.REFUSED, inputs.answer(respond(id, "true"),
                    HumanInputs.Answerer.pipeline(null)), "an anonymous pipeline caller never answers an endpoint turn");
            assertTrue(inputs.isPending(id));

            assertEquals(HumanInputs.AnswerOutcome.ACCEPTED, inputs.answer(respond(id, "true"),
                    new HumanInputs.Answerer(HumanInputs.ANONYMOUS, "conn-anon", Set.of())));
            assertEquals(new HumanAnswer.Given<>(true, HumanInputs.ANONYMOUS), asking.await());
        }
    }

    @Test
    void aReloadedPageAnswersAnAnonymousRunFromTheConnectionItReattachedOn() throws Exception {
        try (var anonymous = new Turn("conn-before-reload", null)) {
            var runId = "run-" + UUID.randomUUID();
            anonymous.session.setRunId(runId);
            var asking = asking(() -> HumanDesk.of(inputs).forTurn(anonymous.session)
                    .ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
            var id = anonymous.nextQuestion().requestId();
            var reloaded = new HumanInputs.Answerer(HumanInputs.ANONYMOUS, "conn-after-reload", Set.of());

            assertEquals(HumanInputs.AnswerOutcome.REFUSED, inputs.answer(respond(id, "true"), reloaded),
                    "before the page reattached, its new connection is a stranger's");
            AiStreamingSession.reattached(runId, "conn-after-reload");
            try {
                assertEquals(HumanInputs.AnswerOutcome.ACCEPTED, inputs.answer(respond(id, "true"), reloaded));
                assertEquals(new HumanAnswer.Given<>(true, HumanInputs.ANONYMOUS), asking.await());
            } finally {
                AiStreamingSession.removeAllForResource("conn-after-reload");
            }
        }
    }

    @Test
    void theQuestionIsPendingBeforeItsFrameIsShown() throws Exception {
        var pendingWhenShown = new CompletableFuture<Boolean>();
        var session = mock(StreamingSession.class);
        when(session.sessionId()).thenReturn("pipeline-" + UUID.randomUUID());
        when(session.turnDeadline()).thenReturn(Optional.empty());
        doAnswer(invocation -> {
            AiEvent.HumanInputRequired question = invocation.getArgument(0);
            pendingWhenShown.complete(inputs.isPending(question.requestId()));
            return null;
        }).when(session).emit(any(AiEvent.HumanInputRequired.class));

        var answer = HumanDesk.of(inputs).forTurn(session)
                .ask(HumanQuestion.of("ship", "Ship?", Boolean.class).timeout(Duration.ofMillis(100)));

        assertTrue(pendingWhenShown.get(5, TimeUnit.SECONDS),
                "an answer racing the frame must find the question");
        assertInstanceOf(HumanAnswer.Expired.class, answer);
    }

    @Test
    void anUnresolvedPrincipalMatchesNobodyButAReviewer() throws Exception {
        try (var unresolved = new Turn("conn-unresolved", RunReattachSupport.UNRESOLVED)) {
            var asking = asking(() -> HumanDesk.of(inputs).forTurn(unresolved.session)
                    .ask(HumanQuestion.of("ship", "Ship?", Boolean.class).reviewers("lead")));
            var id = unresolved.nextQuestion().requestId();

            assertEquals(HumanInputs.AnswerOutcome.REFUSED, inputs.answer(respond(id, "true"),
                    new HumanInputs.Answerer(RunReattachSupport.UNRESOLVED, "conn-unresolved", Set.of())));
            assertEquals(HumanInputs.AnswerOutcome.ACCEPTED, inputs.answer(respond(id, "true"),
                    new HumanInputs.Answerer("carol", "conn-carol", Set.of("lead"))));
            assertEquals(new HumanAnswer.Given<>(true, "carol"), asking.await());
        }
    }

    @Test
    void aQuestionPastTheCapacityIsRefusedNotDropped() throws Exception {
        var small = HumanInputs.create(1);
        try {
            var first = asking(() -> HumanDesk.of(small).forTurn(turn.session)
                    .ask(HumanQuestion.of("one", "One?", Boolean.class)));
            var id = turn.nextQuestion().requestId();

            var refused = assertThrows(RejectedExecutionException.class, () -> HumanDesk.of(small)
                    .forTurn(turn.session).ask(HumanQuestion.of("two", "Two?", Boolean.class)));
            assertTrue(refused.getMessage().contains("1 pending"), refused.getMessage());
            assertFalse(turn.showedQuestionWithin(100), "a refused question is never shown");
            assertEquals(1, small.pendingCount());

            small.answer(respond(id, "true"), alice());
            assertEquals(new HumanAnswer.Given<>(true, "alice"), first.await());
            assertEquals(0, small.pendingCount());
        } finally {
            small.close();
        }
    }

    @Test
    void closingTheRegistryWithdrawsWhatIsPendingAndWhatIsAskedAfter() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        var id = turn.nextQuestion().requestId();

        inputs.close();

        assertEquals(new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.OPERATOR), asking.await());
        assertFalse(inputs.isPending(id));
        assertEquals(new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.OPERATOR),
                desk().ask(HumanQuestion.of("again", "Again?", Boolean.class)));
    }

    @Test
    void theApplicationsOwnDeskAsksNothing() {
        var unbound = HumanDesk.of(inputs);
        var refused = assertThrows(IllegalStateException.class,
                () -> unbound.ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        assertTrue(refused.getMessage().contains("not bound to a turn"));
        assertEquals(Set.of(org.atmosphere.ai.resume.EffectKind.HUMAN_INPUT), unbound.durableSteps());
    }

    @Test
    void aMessageNotNamingAWellFormedQuestionIsNotTaken() {
        assertEquals(HumanInputs.AnswerOutcome.NOT_HUMAN_INPUT,
                inputs.answer("/__approval/apr_123/approve", alice()));
        assertEquals(HumanInputs.AnswerOutcome.UNKNOWN,
                inputs.answer("/__approval/hin_nothex/respond 1", alice()));
        assertEquals(HumanInputs.AnswerOutcome.UNKNOWN,
                inputs.answer(respond("hin_" + "a".repeat(24), "1"), alice()));
        assertTrue(HumanInputs.isHumanInputMessage("/__approval/hin_x/deny"));
        assertFalse(HumanInputs.isHumanInputMessage("/__approval/apr_x/deny"));
    }

    @Test
    void theContextIsShownBesideThePrompt() throws Exception {
        var asking = asking(() -> desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)
                .context(Map.of("order", 42))));
        var question = turn.nextQuestion();
        assertEquals(Map.of("order", 42), question.context());
        assertEquals("Ship?", question.prompt());
        inputs.answer(respond(question.requestId(), "true"), alice());
        assertNotNull(asking.await());
    }
}
