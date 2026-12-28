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
package org.atmosphere.channels;

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiCapability;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.approval.PendingApproval;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An approval a channel turn parks is answered from the platform conversation
 * it was asked in, by any of its members, and from nowhere else.
 */
class ChannelAiBridgeApprovalOwnerTest {

    private static final String ID = "apr_channel";
    private static final String APPROVE = "/__approval/" + ID + "/approve";

    private final AiPipeline pipeline = new AiPipeline(new ParkingRuntime(), null, null,
            null, null, List.of(), List.of(), List.of(), null, null);
    private final ChannelAiBridge bridge = new ChannelAiBridge(List.of(), new ChannelFilterChain(List.of()));

    @BeforeEach
    void register() {
        ChannelAiBridge.reset();
        ChannelAiBridge.registerAgent("ops", new Router(), null, "prompt", pipeline, List.of());
    }

    @AfterEach
    void reset() {
        ChannelAiBridge.reset();
    }

    @Test
    void aMemberOfTheConversationApprovesAndAnotherConversationDoesNot() throws Exception {
        var answer = CompletableFuture.supplyAsync(() -> callAi("alice", "room-1", "delete it"));
        awaitPending(pipeline);

        assertEquals("", callAi("alice", "room-2", APPROVE));
        assertTrue(pipeline.approvalRegistry().isPending(ID),
                "an answer from another conversation must leave the approval pending");

        assertEquals("", callAi("bob", "room-1", APPROVE));
        assertEquals("APPROVED", answer.get(10, TimeUnit.SECONDS));
    }

    private String callAi(String sender, String conversation, String text) {
        try {
            var callAi = ChannelAiBridge.class.getDeclaredMethod("callAi", IncomingMessage.class);
            callAi.setAccessible(true);
            return (String) callAi.invoke(bridge, new IncomingMessage(ChannelType.SLACK, sender,
                    Optional.empty(), text, conversation, "m1", Instant.now()));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A router with no command. */
    public static final class Router {
        public Object route(String clientId, String message) {
            return new Object();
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
