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
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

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
 * A question asked on a pipeline path (A2A, AG-UI, in-process) never parks,
 * even bound the way the {@code @Prompt} parameter binding binds it, on its
 * own thread, outliving its turn: it waits live and the pipeline answers it.
 */
class HumanDeskPipelineNeverParksTest {

    private final HumanInputs inputs = HumanInputs.create(10);

    @AfterEach
    void tearDown() {
        inputs.close();
    }

    @Test
    void aPipelineQuestionThatOutlivesItsTurnWaitsLive() throws Exception {
        var caller = new PipelineCaller("conversation", "alice");
        BlockingQueue<AiEvent> events = new LinkedBlockingQueue<>();
        var journal = new InMemoryEffectJournal();
        var scope = new DurableRunContext("run-pipeline", journal, false, "node", "alice", "/ai");
        journal.claimLease("run-pipeline", "node", Duration.ofMinutes(5));
        var session = mock(StreamingSession.class);
        when(session.sessionId()).thenReturn("pipeline-" + java.util.UUID.randomUUID());
        when(session.injectables()).thenReturn(Map.of(PipelineCaller.class, caller, DurableRunContext.class, scope));
        // A turn that ends long before the question would.
        when(session.turnDeadline()).thenReturn(Optional.of(Instant.now().plusSeconds(5)));
        doAnswer(invocation -> {
            events.add(invocation.getArgument(0));
            return null;
        }).when(session).emit(any());
        var pipeline = new AiPipeline(mock(AgentRuntime.class), "sys", "model", null, null,
                List.of(), List.of(), AiMetrics.NOOP);
        pipeline.setHumanInputs(inputs);

        var asking = HumanDeskTestSupport.asking(() -> HumanDesk.of(inputs).forPromptTurn(session)
                .ask(HumanQuestion.of("ship", "Ship?", Boolean.class).timeout(Duration.ofMinutes(10))));
        var question = assertInstanceOf(AiEvent.HumanInputRequired.class, events.poll(10, TimeUnit.SECONDS));
        assertNotNull(question);
        assertTrue(inputs.isPending(question.requestId()), "the question waits");
        assertFalse(inputs.isParked(question.requestId()), "live, not parked");
        assertTrue(question.expiresIn() <= 5, "cut short at its turn's deadline: " + question.expiresIn());

        assertTrue(pipeline.tryResolveApproval(HumanDeskTestSupport.respond(question.requestId(), "true"), caller));
        assertEquals(new HumanAnswer.Given<>(true, "alice"), asking.await());
    }
}
