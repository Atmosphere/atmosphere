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
package org.atmosphere.coordinator.processor;

import org.atmosphere.a2a.runtime.TaskContext;
import org.atmosphere.a2a.types.TaskState;
import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiCapability;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.approval.PendingApproval;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An A2A answer to an approval arrives as a new task: it resolves the approval
 * only when that task is of the context the parked task belongs to.
 */
class CoordinatorProtocolApprovalOwnerTest {

    private static final String ID = "apr_a2a";

    private final AiPipeline pipeline = new AiPipeline(new ParkingRuntime(), null, null,
            null, null, List.of(), List.of(), List.of(), null, null);

    @Test
    void theContextThatParkedAnApprovalAnswersIt() throws Exception {
        var bridge = bridge();
        var parked = new TaskContext("task-1", "context-1");
        var turn = Thread.startVirtualThread(() -> bridge.handlePrompt(parked, "delete it"));
        awaitPending(pipeline);

        var answer = new TaskContext("task-2", "context-1");
        bridge.handlePrompt(answer, "/__approval/" + ID + "/approve");
        turn.join(TimeUnit.SECONDS.toMillis(10));

        assertEquals(TaskState.COMPLETED, answer.state());
        assertEquals("APPROVED", parked.statusMessage());
    }

    @Test
    void anotherContextDoesNotAnswerIt() throws Exception {
        var bridge = bridge();
        var parked = new TaskContext("task-1", "context-1");
        var turn = Thread.startVirtualThread(() -> bridge.handlePrompt(parked, "delete it"));
        awaitPending(pipeline);

        // No answer from this context, so it runs as a prompt, which parks too.
        var other = new TaskContext("task-2", "context-2");
        var stranger = Thread.startVirtualThread(
                () -> bridge.handlePrompt(other, "/__approval/" + ID + "/deny"));
        turn.join(500);
        assertTrue(turn.isAlive(), "another context's answer must not end the parked turn: "
                + parked.statusMessage());

        stranger.interrupt();
        turn.interrupt();
        stranger.join(TimeUnit.SECONDS.toMillis(10));
        turn.join(TimeUnit.SECONDS.toMillis(10));
    }

    private CoordinatorProcessor.A2aCoordinatorBridge bridge() throws NoSuchMethodException {
        var bridge = new CoordinatorProcessor.A2aCoordinatorBridge(new Echo(),
                Echo.class.getMethod("onPrompt", String.class, StreamingSession.class), Map.of());
        bridge.setPipeline(pipeline);
        return bridge;
    }

    /** An agent that hands its message to the pipeline. */
    public static final class Echo {
        public void onPrompt(String message, StreamingSession session) {
            session.stream(message);
        }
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
