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
package org.atmosphere.agui.runtime;

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiCapability;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.approval.PendingApproval;
import org.atmosphere.ai.CollectingSession;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An AG-UI answer to an approval resolves it only from the thread that parked it. */
class AgUiApprovalOwnerTest {

    private static final String ID = "apr_agui";
    private static final String APPROVE = "/__approval/" + ID + "/approve";

    private final AiPipeline pipeline = new AiPipeline(new ParkingRuntime(), null, null,
            null, null, List.of(), List.of(), List.of(), null, null);

    @Test
    void anotherThreadDoesNotAnswerIt() throws Exception {
        var parked = new CollectingSession();
        var turn = Thread.startVirtualThread(() -> AgUiHandler.streamThroughPipeline(
                pipeline, run("thread-1"), "delete it", parked));
        awaitPending(pipeline);

        // No answer from this thread, so it runs as a prompt, which parks too.
        var stranger = Thread.startVirtualThread(() -> AgUiHandler.streamThroughPipeline(
                pipeline, run("thread-2"), "/__approval/" + ID + "/deny", new CollectingSession()));
        turn.join(500);
        assertTrue(turn.isAlive(), "another thread's answer must not end the parked turn: " + parked.text());

        stranger.interrupt();
        turn.interrupt();
        stranger.join(TimeUnit.SECONDS.toMillis(10));
        turn.join(TimeUnit.SECONDS.toMillis(10));
    }

    @Test
    void theOwnThreadApproves() throws Exception {
        var parked = new CollectingSession();
        Thread.startVirtualThread(() -> AgUiHandler.streamThroughPipeline(
                pipeline, run("thread-1"), "delete it", parked));
        awaitPending(pipeline);

        AgUiHandler.streamThroughPipeline(pipeline, run("thread-1"), APPROVE, new CollectingSession());

        parked.await(Duration.ofSeconds(10));
        assertEquals("APPROVED", parked.text());
    }

    private static RunContext run(String threadId) {
        return new RunContext(threadId, "run-1", List.of(), Map.of(), Map.of(), List.of());
    }

    private static void awaitPending(AiPipeline pipeline) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!pipeline.approvalRegistry().isPending(ID)) {
            assertTrue(System.nanoTime() < deadline, "the turn never parked its approval");
            Thread.sleep(10);
        }
    }

    /** Parks each turn on one approval, as a tool that requires one does, and sends its outcome. */
    private static final class ParkingRuntime implements AgentRuntime {
        @Override public String name() { return "parking"; }
        @Override public boolean isAvailable() { return true; }
        @Override public int priority() { return 0; }
        @Override public void configure(AiConfig.LlmSettings settings) { }
        @Override public Set<AiCapability> capabilities() {
            return Set.of(AiCapability.TEXT_STREAMING, AiCapability.TOOL_CALLING);
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            var approval = new PendingApproval(ID, "delete_record", Map.of(), "Delete?",
                    session.sessionId(), Instant.now().plusSeconds(20));
            session.send(context.approvalStrategy().awaitApproval(approval, session).name());
            session.complete();
        }
    }
}
