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
package org.atmosphere.ai;

import org.atmosphere.ai.approval.PendingApproval;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An approval a pipeline turn parks is answered by the turn's own approval
 * owner: knowing its id is not enough.
 */
class AiPipelineApprovalOwnerTest {

    private static final String ID = "apr_owned";
    private static final String APPROVE = "/__approval/" + ID + "/approve";

    private final AiPipeline pipeline = new AiPipeline(new ParkingRuntime(), null, null,
            null, null, List.of(), List.of(), List.of(), null, null);

    @Test
    void anotherConversationDoesNotApprove() throws Exception {
        var session = park(new PipelineCaller("conversation-a", null));

        assertFalse(pipeline.tryResolveApproval(APPROVE, new PipelineCaller("conversation-b", null)));
        assertTrue(pipeline.approvalRegistry().isPending(ID));
        assertTrue(pipeline.tryResolveApproval(APPROVE, new PipelineCaller("conversation-a", null)));

        session.await(Duration.ofSeconds(10));
        assertEquals("APPROVED", session.text());
    }

    @Test
    void theApprovalOwnerIsTheOneTheSurfaceNamed() throws Exception {
        var session = park(new PipelineCaller("task-1", null, "context"));

        assertFalse(pipeline.tryResolveApproval(APPROVE, new PipelineCaller("task-1", null)));
        assertTrue(pipeline.tryResolveApproval(APPROVE, new PipelineCaller("task-2", null, "context")));

        session.await(Duration.ofSeconds(10));
        assertEquals("APPROVED", session.text());
    }

    @Test
    void aTurnWithNoConversationIsApprovedOnlyByInProcessCode() throws Exception {
        var session = park(new PipelineCaller(null, null));

        assertFalse(pipeline.tryResolveApproval(APPROVE, new PipelineCaller(null, null)));
        assertFalse(pipeline.tryResolveApproval(APPROVE, new PipelineCaller("conversation-b", null)));
        assertTrue(pipeline.tryResolveApproval(APPROVE));

        session.await(Duration.ofSeconds(10));
        assertEquals("APPROVED", session.text());
    }

    private CollectingSession park(PipelineCaller caller) throws InterruptedException {
        var session = new CollectingSession();
        Thread.startVirtualThread(() -> pipeline.execute(caller, "delete it", session, Map.of()));
        awaitPending(pipeline);
        return session;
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
