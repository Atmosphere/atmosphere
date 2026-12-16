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

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiCapability;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiMetrics;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.PipelineCaller;
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.ModelTurnRecorder;
import org.atmosphere.ai.tool.DefaultToolRegistry;
import org.atmosphere.ai.tool.ToolDefinition;
import org.atmosphere.ai.tool.ToolExecutionHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.atmosphere.ai.human.HumanDeskTestSupport.Turn;
import static org.atmosphere.ai.human.HumanDeskTestSupport.deny;
import static org.atmosphere.ai.human.HumanDeskTestSupport.respond;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The built-in {@code ask_human} tool asks through the desk of the turn that
 * called it: the person's answer, decline or silence becomes the tool's
 * result; a withdrawn question ends the call as a cancelled turn's does; a
 * durable run records the call like any tool call and a resume replays it
 * without asking again; and the endpoint and pipeline paths end the same way.
 */
class AskHumanToolTest {

    private static final String RUN = "run-ask-human";
    private static final Duration TTL = Duration.ofMinutes(5);

    private final HumanInputs inputs = HumanInputs.create(100);
    private final ToolDefinition tool = AskHumanTool.definition();
    private final List<Turn> turns = new ArrayList<>();
    private final EffectJournal journal = new InMemoryEffectJournal();
    private String owner;
    private int drives;

    @AfterEach
    void tearDown() {
        turns.forEach(Turn::close);
        inputs.close();
    }

    /** An endpoint turn for {@code user}, with the tool scope its handler gives it. */
    private Turn turn(String user) {
        var turn = new Turn("conn-" + turns.size() + "-" + System.nanoTime(), user);
        turns.add(turn);
        var scope = new LinkedHashMap<Class<?>, Object>();
        scope.put(HumanDesk.class, HumanDesk.of(inputs));
        AskHumanTool.bindTurn(scope, turn.session);
        turn.session.setInjectables(scope);
        return turn;
    }

    /** The next drive of the durable run, for alice: a later one is a takeover in replay mode. */
    private Turn drive() {
        if (owner != null) {
            journal.releaseLease(RUN, owner);
        }
        owner = "node-" + (++drives);
        journal.claimLease(RUN, owner, TTL);
        var turn = turn("alice");
        turn.session.putInjectable(DurableRunContext.class,
                new DurableRunContext(RUN, journal, drives > 1, owner, "alice"));
        return turn;
    }

    /** Calls {@code ask_human} with {@code question} on {@code dispatch}, on a thread of its own, as a runtime does. */
    private static CompletableFuture<String> call(ToolDefinition tool, StreamingSession dispatch, String question) {
        var result = new CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            try {
                result.complete(ToolExecutionHelper.executeWithApproval(AskHumanTool.TOOL_NAME, tool,
                        Map.of("question", question), dispatch, null, null));
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result;
    }

    private CompletableFuture<String> call(StreamingSession dispatch, String question) {
        return call(tool, dispatch, question);
    }

    private static String await(CompletableFuture<String> result) throws Exception {
        return result.get(10, TimeUnit.SECONDS);
    }

    private void answer(String message) {
        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED,
                inputs.answer(message, new HumanInputs.Answerer("alice", "conn-answering", Set.of())));
    }

    private List<org.atmosphere.ai.resume.EffectRecord> records(EffectKind kind) {
        return journal.fold(RUN).stream().filter(e -> e.kind() == kind).toList();
    }

    @Test
    void theToolTakesAQuestionAndAnOptionalKeyAndIsNotBoundByTheGenericToolTimeout() {
        assertEquals("ask_human", tool.name());
        assertEquals(2, tool.parameters().size());
        assertEquals("question", tool.parameters().get(0).name());
        assertTrue(tool.parameters().get(0).required());
        assertEquals("key", tool.parameters().get(1).name());
        assertFalse(tool.parameters().get(1).required());
        assertTrue(tool.executionTimeout() < 0, "the desk bounds the wait, not the generic tool bound");
        assertFalse(tool.requiresApproval());
        assertTrue(AskHumanTool.isBuiltIn(tool));
        assertFalse(AskHumanTool.isBuiltIn(ToolDefinition.builder("ask_human", "an application's own")
                .executor(args -> "mine").build()));
    }

    @Test
    void registeringKeepsAToolOfTheSameNameTheApplicationRegistered() {
        var registry = new DefaultToolRegistry();
        assertTrue(AskHumanTool.register(registry, "test"));
        assertTrue(AskHumanTool.isBuiltIn(registry.getTool("ask_human").orElseThrow()));

        var taken = new DefaultToolRegistry();
        taken.register(ToolDefinition.builder("ask_human", "an application's own").executor(args -> "mine").build());
        assertFalse(AskHumanTool.register(taken, "test"));
        assertFalse(AskHumanTool.isBuiltIn(taken.getTool("ask_human").orElseThrow()));
    }

    @Test
    void aGivenAnswerIsTheToolsResult() throws Exception {
        var turn = turn("alice");
        var result = call(turn.session, "Which channel?");
        var question = turn.nextQuestion();
        assertTrue(question.requestId().startsWith(HumanInputs.ID_PREFIX));
        assertEquals("Which channel?", question.prompt());
        assertTrue(question.questionKey().startsWith(AskHumanTool.DEFAULT_KEY + "."), question.questionKey());
        assertEquals("{\"type\":\"string\"}", question.jsonSchema());

        answer(respond(question.requestId(), "\"#launch\""));

        assertEquals("#launch", await(result));
        assertEquals(0, inputs.pendingCount());

        var bare = call(turn.session, "And the time?");
        answer(respond(turn.nextQuestion().requestId(), "noon, please"));
        assertEquals("noon, please", await(bare), "a bare answer is taken as written");
    }

    @Test
    void aDeclineIsToldToTheModel() throws Exception {
        var turn = turn("alice");
        var result = call(turn.session, "Publish now?");
        answer(deny(turn.nextQuestion().requestId(), "not before Monday"));
        assertEquals("The person declined: not before Monday", await(result));

        var silent = call(turn.session, "Publish later?");
        answer(deny(turn.nextQuestion().requestId(), null));
        assertEquals("The person declined to answer.", await(silent));
    }

    @Test
    void anExpiryIsToldToTheModel() throws Exception {
        var turn = turn("alice");
        // The turn ends in 2.5 s: the question expires at its deadline less the margin.
        turn.session.setTurnDeadline(Instant.now().plusMillis(2_500));
        var result = call(turn.session, "Anyone there?");
        turn.nextQuestion();

        var text = await(result);
        assertTrue(text.startsWith("No answer before "), text);
        Instant.parse(text.substring("No answer before ".length()));
        assertEquals(0, inputs.pendingCount());
    }

    @Test
    void thePersonMayTakeLongerThanTheGenericToolTimeout() throws Exception {
        var previous = System.getProperty(ToolExecutionHelper.TOOL_EXECUTION_TIMEOUT_PROPERTY);
        System.setProperty(ToolExecutionHelper.TOOL_EXECUTION_TIMEOUT_PROPERTY, "1");
        try {
            var turn = turn("alice");
            var result = call(turn.session, "Which channel?");
            var id = turn.nextQuestion().requestId();
            Thread.sleep(1_500);
            assertTrue(inputs.isPending(id), "the question still waits past the generic tool bound");
            answer(respond(id, "\"#launch\""));
            assertEquals("#launch", await(result));
        } finally {
            if (previous == null) {
                System.clearProperty(ToolExecutionHelper.TOOL_EXECUTION_TIMEOUT_PROPERTY);
            } else {
                System.setProperty(ToolExecutionHelper.TOOL_EXECUTION_TIMEOUT_PROPERTY, previous);
            }
        }
    }

    @Test
    void aWithdrawnQuestionEndsTheCallAsACancelledTurnWithNoAnswer() throws Exception {
        var turn = turn("alice");
        var result = call(turn.session, "Which channel?");
        turn.nextQuestion();

        turn.session.cancelInflight(RunCancelledException.Reason.OPERATOR);

        var text = await(result);
        assertTrue(text.contains("cancelled"), text);
        assertFalse(text.contains("declined"), "a withdrawn question is never a person's no: " + text);
        assertEquals(0, inputs.pendingCount());
    }

    @Test
    void withNoDeskToAskThroughTheCallSaysSoAtOnce() throws Exception {
        var session = mock(StreamingSession.class);
        when(session.sessionId()).thenReturn("no-desk");
        when(session.injectables()).thenReturn(Map.of());
        when(session.turnDeadline()).thenReturn(Optional.empty());

        var text = await(call(session, "Which channel?"));

        assertTrue(text.contains("Nobody can be asked here"), text);
        assertEquals(0, inputs.pendingCount());
    }

    @Test
    void theQuestionKeyIsTheLabelAndTheDigestOfTheCallOrOfTheQuestion() {
        var a = AskHumanTool.questionKey(null, "Which channel?", null);
        assertEquals(a, AskHumanTool.questionKey(null, "Which channel?", null));
        assertNotEquals(a, AskHumanTool.questionKey(null, "Publish now?", null));
        assertTrue(AskHumanTool.questionKey("channel", "Which channel?", null).startsWith("channel."));
        assertTrue(AskHumanTool.questionKey("not a key!", "Which channel?", null).startsWith("ask_human."),
                "a label that is not a key is replaced by the default");
        HumanQuestion.of(AskHumanTool.questionKey("x".repeat(40), "q", null), "q", String.class);
        HumanQuestion.of(AskHumanTool.questionKey("x".repeat(40), "q", "k".repeat(64)), "q", String.class);

        // Under a durable run the key follows the call, not the text: the same
        // question asked by two calls has two keys.
        var first = AskHumanTool.questionKey(null, "Proceed?", "call-0");
        assertNotEquals(first, AskHumanTool.questionKey(null, "Proceed?", "call-1"));
        assertEquals(first, AskHumanTool.questionKey(null, "Proceed?", "call-0"));
    }

    /**
     * The card goes through the session the tool call writes to: the recorder
     * of a model turn wrapping the turn's session sees the question, so a turn
     * that asked a person is never memoized as a model turn.
     */
    @Test
    void theQuestionIsSeenByTheModelTurnRecorderSoTheTurnIsNotMemoized() throws Exception {
        var turn = turn("alice");
        var recorder = new ModelTurnRecorder(turn.session, 1 << 20);
        var result = call(recorder, "Which channel?");
        answer(respond(turn.nextQuestion().requestId(), "\"#launch\""));
        assertEquals("#launch", await(result));

        assertNotNull(recorder.unrecordableReason(), "the turn that asked a person is not recorded");
        assertTrue(recorder.unrecordableReason().contains("human"), recorder.unrecordableReason());
    }

    /**
     * A resumed run replays a recorded {@code ask_human} call without asking,
     * and a later call with another question is asked live: it never receives
     * the replayed call's answer.
     */
    @Test
    void aResumeReplaysARecordedCallWithoutAskingAndAsksANewQuestionLive() throws Exception {
        var first = drive();
        var asked = call(first.session, "Which channel?");
        answer(respond(first.nextQuestion().requestId(), "\"#launch\""));
        assertEquals("#launch", await(asked));
        assertEquals(List.of(EffectStatus.COMMITTED),
                records(EffectKind.TOOL_CALL).stream().map(e -> e.status()).toList());
        assertEquals(List.of(EffectStatus.COMMITTED),
                records(EffectKind.HUMAN_INPUT).stream().map(e -> e.status()).toList());

        // The node crashed; another node resumes the run.
        var resumed = drive();
        assertEquals("#launch", await(call(resumed.session, "Which channel?")));
        assertFalse(resumed.showedQuestionWithin(200), "a recorded call is replayed without asking");

        var later = call(resumed.session, "Publish now?");
        var question = resumed.nextQuestion();
        assertEquals("Publish now?", question.prompt());
        answer(respond(question.requestId(), "\"yes\""));
        assertEquals("yes", await(later), "the new question is asked live, not answered with a recorded answer");
    }

    /**
     * The same question asked twice: the first call answered, the second left
     * waiting when the node crashed. The resume replays the first call and
     * asks the second again under its original request id: it never receives
     * the first call's answer.
     */
    @Test
    void aResumeAsksARepeatedQuestionThatWasStillWaitingAgainUnderItsRequestId() throws Exception {
        var first = drive();
        var asked = call(first.session, "Proceed?");
        answer(respond(first.nextQuestion().requestId(), "\"yes\""));
        assertEquals("yes", await(asked));
        var waiting = call(first.session, "Proceed?");
        var waitingId = first.nextQuestion().requestId();
        assertEquals(List.of(EffectStatus.COMMITTED, EffectStatus.PENDING),
                records(EffectKind.HUMAN_INPUT).stream().map(e -> e.status()).toList());

        // The node crashed with the second question waiting; another node resumes.
        var resumed = drive();
        assertEquals("yes", await(call(resumed.session, "Proceed?")));
        var again = call(resumed.session, "Proceed?");
        var question = resumed.nextQuestion();
        assertEquals(waitingId, question.requestId(), "the waiting question is asked again under its request id");
        assertFalse(again.isDone(), "the second call waits for its own answer");
        answer(respond(question.requestId(), "\"no\""));
        assertEquals("no", await(again));
        first.session.cancelInflight(RunCancelledException.Reason.DISCONNECT);
        await(waiting);
    }

    /**
     * A question its turn had no time left to show expires unshown: the call
     * fails, a durable run does not record it, and a resume with time left
     * asks.
     */
    @Test
    void anExpiryNobodySawIsNotRecordedSoAResumeAsks() throws Exception {
        var first = drive();
        first.session.setTurnDeadline(Instant.now().plusMillis(500));
        var text = await(call(first.session, "Anyone there?"));
        assertTrue(text.startsWith("No answer before "), text);
        assertFalse(first.showedQuestionWithin(100), "no time left: the question is never shown");
        assertEquals(List.of(EffectStatus.FAILED),
                records(EffectKind.TOOL_CALL).stream().map(e -> e.status()).toList(),
                "an expiry nobody saw is never committed as the call's outcome");

        var resumed = drive();
        var again = call(resumed.session, "Anyone there?");
        var question = resumed.nextQuestion();
        answer(respond(question.requestId(), "\"here\""));
        assertEquals("here", await(again));
    }

    @Test
    void aWithdrawnCallOfADurableRunIsNotRecordedSoAResumeAsksAgain() throws Exception {
        var first = drive();
        var asked = call(first.session, "Which channel?");
        var firstId = first.nextQuestion().requestId();
        first.session.cancelInflight(RunCancelledException.Reason.DISCONNECT);
        assertTrue(await(asked).contains("cancelled"));
        assertEquals(List.of(EffectStatus.FAILED),
                records(EffectKind.TOOL_CALL).stream().map(e -> e.status()).toList(),
                "the cancelled call is marked failed, never committed");
        assertEquals(List.of(EffectStatus.FAILED),
                records(EffectKind.HUMAN_INPUT).stream().map(e -> e.status()).toList());

        var resumed = drive();
        var again = call(resumed.session, "Which channel?");
        var question = resumed.nextQuestion();
        assertEquals(firstId, question.requestId(), "the resumed question keeps its request id");
        answer(respond(question.requestId(), "\"#launch\""));
        assertEquals("#launch", await(again));
    }

    /** The answers of one call per ending, on the endpoint path or the pipeline path. */
    private List<String> endings(boolean pipeline) throws Exception {
        var endings = new ArrayList<String>();
        if (!pipeline) {
            var turn = turn("alice");
            var given = call(turn.session, "Which channel?");
            answer(respond(turn.nextQuestion().requestId(), "\"#launch\""));
            endings.add(await(given));
            var declined = call(turn.session, "Publish now?");
            answer(deny(turn.nextQuestion().requestId(), "not today"));
            endings.add(await(declined));
            return endings;
        }
        var caller = new PipelineCaller("conversation", "alice");
        var runtime = new AskingRuntime(tool);
        var pipelineUnderTest = new AiPipeline(runtime, "sys", "model", null, null, List.of(), List.of(),
                AiMetrics.NOOP);
        pipelineUnderTest.setToolInjectables(Map.of(HumanDesk.class, HumanDesk.of(inputs)));
        for (var entry : List.of(Map.entry("Which channel?", "respond"), Map.entry("Publish now?", "deny"))) {
            BlockingQueue<AiEvent> events = new LinkedBlockingQueue<>();
            var text = new StringBuffer();
            var sink = mock(StreamingSession.class);
            when(sink.sessionId()).thenReturn("pipeline-" + System.nanoTime());
            when(sink.injectables()).thenReturn(Map.of());
            when(sink.turnDeadline()).thenReturn(Optional.empty());
            doAnswer(invocation -> events.add(invocation.getArgument(0))).when(sink).emit(any());
            doAnswer(invocation -> text.append((String) invocation.getArgument(0))).when(sink).send(any());
            var done = new CompletableFuture<Void>();
            Thread.ofVirtual().start(() -> {
                try {
                    pipelineUnderTest.execute(caller, entry.getKey(), sink, Map.of());
                    done.complete(null);
                } catch (Throwable t) {
                    done.completeExceptionally(t);
                }
            });
            AiEvent.HumanInputRequired question = null;
            while (question == null) {
                var event = events.poll(10, TimeUnit.SECONDS);
                assertNotNull(event, "the pipeline turn must have shown its question");
                if (event instanceof AiEvent.HumanInputRequired q) {
                    question = q;
                }
            }
            var message = "respond".equals(entry.getValue()) ? respond(question.requestId(), "\"#launch\"")
                    : deny(question.requestId(), "not today");
            assertTrue(pipelineUnderTest.tryResolveApproval(message, caller),
                    "the pipeline caller answers the question its turn asked");
            done.get(10, TimeUnit.SECONDS);
            endings.add(text.toString());
        }
        return endings;
    }

    @Test
    void anEndpointTurnAndAPipelineTurnEndTheSameWay() throws Exception {
        var endpoint = endings(false);
        var pipeline = endings(true);

        assertEquals(List.of("#launch", "The person declined: not today"), endpoint);
        assertEquals(endpoint, pipeline);
        assertEquals(0, inputs.pendingCount());
    }

    /** A runtime whose model calls {@code ask_human} with the turn's message and sends the result. */
    private static final class AskingRuntime implements AgentRuntime {
        private final ToolDefinition tool;

        AskingRuntime(ToolDefinition tool) {
            this.tool = tool;
        }

        @Override
        public String name() {
            return "asking";
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public void configure(AiConfig.LlmSettings settings) {
        }

        @Override
        public Set<AiCapability> capabilities() {
            return Set.of(AiCapability.TEXT_STREAMING, AiCapability.TOOL_CALLING);
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            var result = ToolExecutionHelper.executeWithApproval(AskHumanTool.TOOL_NAME, tool,
                    Map.of("question", context.message()), session, context.approvalStrategy());
            session.send(result);
            session.complete();
        }
    }
}
