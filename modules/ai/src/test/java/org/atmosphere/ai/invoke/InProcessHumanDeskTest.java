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
package org.atmosphere.ai.invoke;

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.human.HumanQuestion;
import org.atmosphere.ai.processor.PromptMethodInvoker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code @Prompt} body asking a human through its {@link HumanDesk} on a real
 * pipeline turn ({@link InProcessAgent}, the path the A2A bridge takes): the
 * question shows on the turn's events, an answer sent as a turn of the run's
 * user ends it as on an endpoint turn, and such an answer is never a prompt.
 */
class InProcessHumanDeskTest {

    /** Asks once, then reports how the question ended. */
    public static class Asking {
        static final BlockingQueue<HumanAnswer<Boolean>> ENDINGS = new LinkedBlockingQueue<>();
        static final AtomicInteger PROMPTS = new AtomicInteger();

        @Prompt
        public void onPrompt(String message, StreamingSession session, HumanDesk desk) {
            PROMPTS.incrementAndGet();
            var timeout = "late".equals(message) ? Duration.ofMillis(200) : Duration.ofSeconds(20);
            var answer = desk.ask(HumanQuestion.of("ship", "Ship " + message + "?", Boolean.class).timeout(timeout));
            ENDINGS.add(answer);
            session.send("ended");
            session.complete();
        }
    }

    private HumanInputs inputs;
    private ScriptedRuntime runtime;
    private InProcessAgent agent;

    @BeforeEach
    void setUp() throws Exception {
        Asking.ENDINGS.clear();
        Asking.PROMPTS.set(0);
        inputs = HumanInputs.create(100);
        runtime = ScriptedRuntime.answering("the model answered");
        var pipeline = runtime.pipeline();
        pipeline.setHumanInputs(inputs);
        var method = Asking.class.getMethod("onPrompt", String.class, StreamingSession.class, HumanDesk.class);
        agent = InProcessAgent.forPrompt("asker", pipeline, PromptMethodInvoker.forMethod(new Asking(), method),
                Map.of(HumanDesk.class, HumanDesk.of(inputs)), null);
    }

    @AfterEach
    void tearDown() {
        inputs.close();
    }

    private static String questionOf(AiEventCursor<?> cursor) throws InterruptedException {
        while (true) {
            var event = cursor.poll(Duration.ofSeconds(10));
            assertTrue(event.isPresent(), "the turn must have shown its question");
            if (event.get() instanceof AiEvent.HumanInputRequired question) {
                return question.requestId();
            }
        }
    }

    private static HumanAnswer<Boolean> ending() throws InterruptedException {
        var ending = Asking.ENDINGS.poll(10, TimeUnit.SECONDS);
        assertNotNull(ending, "the body's question must have ended");
        return ending;
    }

    @Test
    void aPipelineTurnsQuestionEndsAsAnEndpointTurnsDoes() throws Exception {
        try (var given = agent.turn("order 1").principal("alice").open()) {
            var id = questionOf(given);
            assertEquals(TurnStatus.COMPLETED, agent.turn("/__approval/" + id + "/respond true")
                    .principal("alice").call().status());
            assertEquals(new HumanAnswer.Given<>(true, "alice"), ending());
        }
        try (var declined = agent.turn("order 2").principal("alice").open()) {
            var id = questionOf(declined);
            agent.turn("/__approval/" + id + "/deny not today").principal("alice").call();
            assertEquals(new HumanAnswer.Declined<>("alice", "not today"), ending());
        }
        try (var expired = agent.turn("late").principal("alice").open()) {
            questionOf(expired);
            assertInstanceOf(HumanAnswer.Expired.class, ending());
        }
        var withdrawn = agent.turn("order 3").principal("alice").open();
        var id = questionOf(withdrawn);
        withdrawn.close();
        // The cursor's cancel interrupts the turn and flags it cancelled; the
        // pipeline session carries no cancel reason, so the question reads it
        // as the caller's (the interrupt) or an operator's (the flag).
        var ending = assertInstanceOf(HumanAnswer.Withdrawn.class, ending());
        assertTrue(Set.of(RunCancelledException.Reason.CALLER, RunCancelledException.Reason.OPERATOR)
                .contains(ending.reason()), ending.toString());
        assertTrue(!inputs.isPending(id));

        assertEquals(TurnStatus.FAILED, agent.turn("/__approval/apr_gone/approve")
                .principal("alice").call().status());
        assertEquals(4, Asking.PROMPTS.get(), "no answer ran as a prompt");
        assertEquals(0, inputs.pendingCount());
        assertEquals(1, runtime.started.getCount(), "no answer reached the model");
    }

    @Test
    void anotherUsersAnswerLeavesThePipelineQuestionPending() throws Exception {
        try (var cursor = agent.turn("order 4").principal("alice").open()) {
            var id = questionOf(cursor);
            agent.turn("/__approval/" + id + "/respond true").principal("bob").call();
            agent.turn("/__approval/" + id + "/respond true").call();
            assertTrue(inputs.isPending(id), "bob, and an anonymous caller, may not answer alice's question");
            assertEquals(1, Asking.PROMPTS.get(), "a refused answer is not a prompt either");

            agent.turn("/__approval/" + id + "/respond false").principal("alice").call();
            assertEquals(new HumanAnswer.Given<>(false, "alice"), ending());
        }
    }

    @Test
    void anAgentOverABarePipelineNeverSendsAnAnswerToTheModel() {
        var bare = InProcessAgent.over("bare", runtime.pipeline());

        var outcome = bare.turn("/__approval/hin_" + "d".repeat(24) + "/respond true").principal("alice").call();

        assertEquals(TurnStatus.COMPLETED, outcome.status());
        assertEquals(1, runtime.started.getCount(), "a human-input answer is never a prompt to the model");
    }
}
