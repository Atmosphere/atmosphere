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

import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiMetrics;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.PipelineCaller;
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.StreamingSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.atmosphere.ai.human.HumanDeskTestSupport.asking;
import static org.atmosphere.ai.human.HumanDeskTestSupport.deny;
import static org.atmosphere.ai.human.HumanDeskTestSupport.respond;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The same body asking the same questions ends the same way whether it runs
 * on an {@code @AiEndpoint} turn ({@code AiStreamingSession}, answered through
 * the endpoint) or on a pipeline turn (A2A, AG-UI, in-process; answered
 * through {@link AiPipeline#tryResolveApproval(String, PipelineCaller)})
 * (Correctness Invariant #7).
 */
class HumanDeskModeParityTest {

    enum Mode { ENDPOINT, PIPELINE }

    private final HumanInputs inputs = HumanInputs.create(100);
    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (var c : closing) {
            c.close();
        }
        inputs.close();
    }

    /** A turn of {@code mode} for alice: where its questions show, and how alice answers them. */
    private interface ModeTurn {
        HumanDesk desk();

        AiEvent.HumanInputRequired nextQuestion() throws InterruptedException;

        void answer(String message);
    }

    private ModeTurn turn(Mode mode) {
        return switch (mode) {
            case ENDPOINT -> {
                var turn = new HumanDeskTestSupport.Turn("conn-parity", "alice");
                closing.add(turn);
                yield new ModeTurn() {
                    @Override
                    public HumanDesk desk() {
                        return HumanDesk.of(inputs).forTurn(turn.session);
                    }

                    @Override
                    public AiEvent.HumanInputRequired nextQuestion() throws InterruptedException {
                        return turn.nextQuestion();
                    }

                    @Override
                    public void answer(String message) {
                        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED,
                                inputs.answer(message, new HumanInputs.Answerer("alice", "conn-parity", Set.of())));
                    }
                };
            }
            case PIPELINE -> {
                var caller = new PipelineCaller("conversation", "alice");
                BlockingQueue<AiEvent> events = new LinkedBlockingQueue<>();
                var session = mock(StreamingSession.class);
                when(session.sessionId()).thenReturn("pipeline-" + java.util.UUID.randomUUID());
                when(session.injectables()).thenReturn(Map.of(PipelineCaller.class, caller));
                when(session.turnDeadline()).thenReturn(java.util.Optional.empty());
                doAnswer(invocation -> {
                    events.add(invocation.getArgument(0));
                    return null;
                }).when(session).emit(any());
                var pipeline = new AiPipeline(mock(AgentRuntime.class), "sys", "model", null, null,
                        List.of(), List.of(), AiMetrics.NOOP);
                pipeline.setHumanInputs(inputs);
                yield new ModeTurn() {
                    @Override
                    public HumanDesk desk() {
                        return HumanDesk.of(inputs).forTurn(session);
                    }

                    @Override
                    public AiEvent.HumanInputRequired nextQuestion() throws InterruptedException {
                        var event = events.poll(10, TimeUnit.SECONDS);
                        assertNotNull(event, "the turn must have shown its question");
                        return assertInstanceOf(AiEvent.HumanInputRequired.class, event);
                    }

                    @Override
                    public void answer(String message) {
                        assertTrue(pipeline.tryResolveApproval(message, caller));
                    }
                };
            }
        };
    }

    /** The body: four questions, ended by an answer, a decline, the clock and an interrupt. */
    private List<String> run(Mode mode) throws Exception {
        var turn = turn(mode);
        var endings = new ArrayList<String>();

        var given = asking(() -> turn.desk().ask(HumanQuestion.of("ship", "Ship?", Boolean.class)));
        turn.answer(respond(turn.nextQuestion().requestId(), "true"));
        endings.add(normalized(given.await()));

        var declined = asking(() -> turn.desk().ask(HumanQuestion.of("ship", "Really?", Boolean.class)));
        turn.answer(deny(turn.nextQuestion().requestId(), "not today"));
        endings.add(normalized(declined.await()));

        var expired = turn.desk().ask(HumanQuestion.of("late", "Anyone?", Boolean.class)
                .timeout(Duration.ofMillis(200)));
        turn.nextQuestion();
        endings.add(normalized(expired));

        var withdrawn = asking(() -> turn.desk().ask(HumanQuestion.of("gone", "Still there?", Boolean.class)));
        turn.nextQuestion();
        withdrawn.thread().interrupt();
        endings.add(normalized(withdrawn.await()));

        assertEquals(0, inputs.pendingCount(), mode + ": nothing is left pending");
        return endings;
    }

    private static String normalized(HumanAnswer<?> answer) {
        return switch (answer) {
            case HumanAnswer.Expired<?> e -> "Expired";
            default -> answer.toString();
        };
    }

    @Test
    void anEndpointTurnAndAPipelineTurnEndTheSameWay() throws Exception {
        var endpoint = run(Mode.ENDPOINT);
        var pipeline = run(Mode.PIPELINE);

        assertEquals(List.of("Given[answer=true, answeredBy=alice]",
                "Declined[answeredBy=alice, reason=not today]", "Expired",
                "Withdrawn[reason=" + RunCancelledException.Reason.CALLER + "]"), endpoint);
        assertEquals(endpoint, pipeline);
    }

    @Test
    void aPipelineAnswerNeverReachesAnEndpointQuestionOfAnAnonymousRun() throws Exception {
        var pipeline = new AiPipeline(mock(AgentRuntime.class), "sys", "model", null, null,
                List.of(), List.of(), AiMetrics.NOOP);
        pipeline.setHumanInputs(inputs);
        try (var anonymous = new HumanDeskTestSupport.Turn("conn-anon-parity", null)) {
            var asking = asking(() -> HumanDesk.of(inputs).forTurn(anonymous.session)
                    .ask(HumanQuestion.of("ship", "Ship?", Boolean.class).timeout(Duration.ofSeconds(5))));
            var id = anonymous.nextQuestion().requestId();

            assertFalse(pipeline.tryResolveApproval(respond(id, "true"), null));
            assertFalse(pipeline.tryResolveApproval(respond(id, "true")));
            assertTrue(inputs.isPending(id));
            anonymous.session.cancelInflight(RunCancelledException.Reason.OPERATOR);
            assertEquals(new HumanAnswer.Withdrawn<>(RunCancelledException.Reason.OPERATOR), asking.await());
        }
    }

    @Test
    void aPipelineFindsTheRegistryOfTheDeskItsTurnsReceive() {
        var pipeline = new AiPipeline(mock(AgentRuntime.class), "sys", "model", null, null,
                List.of(), List.of(), AiMetrics.NOOP);
        assertEquals(null, pipeline.humanInputs());
        pipeline.setToolInjectables(Map.of(HumanDesk.class, HumanDesk.of(inputs)));
        assertEquals(inputs, pipeline.humanInputs());
    }
}
