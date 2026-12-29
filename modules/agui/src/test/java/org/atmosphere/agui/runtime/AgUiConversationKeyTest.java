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
import org.atmosphere.ai.CollectingSession;
import org.atmosphere.ai.InMemoryConversationMemory;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.llm.ChatMessage;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** An agent's AG-UI threads share its memory with its connections, not their conversations. */
class AgUiConversationKeyTest {

    private static final String TRACKING_ID = "0b6f5a52-alice";

    @Test
    void aThreadNamedLikeATrackingIdIsAConversationOfItsOwn() throws Exception {
        var memory = new InMemoryConversationMemory(20);
        memory.addMessage(TRACKING_ID, ChatMessage.user("my secret"));
        var pipeline = new AiPipeline(new HistoryRuntime(), null, null,
                memory, null, List.of(), List.of(), List.of(), null, null);

        assertEquals("[]", ask(pipeline, "first"), "another client's conversation is not gone on with");
        assertEquals("[first, []]", ask(pipeline, "second"), "the thread goes on with its own");

        assertEquals(List.of("my secret"),
                memory.getHistory(TRACKING_ID).stream().map(ChatMessage::content).toList(), "nor added to");
    }

    private static String ask(AiPipeline pipeline, String message) throws Exception {
        var session = new CollectingSession();
        AgUiHandler.streamThroughPipeline(pipeline,
                new RunContext(TRACKING_ID, "run-1", List.of(), Map.of(), Map.of(), List.of()), message, session);
        session.await(Duration.ofSeconds(10));
        return session.text();
    }

    /** Answers with the history it was given. */
    private static final class HistoryRuntime implements AgentRuntime {
        @Override public String name() { return "history"; }
        @Override public boolean isAvailable() { return true; }
        @Override public int priority() { return 0; }
        @Override public void configure(AiConfig.LlmSettings settings) { }
        @Override public Set<AiCapability> capabilities() {
            return Set.of(AiCapability.TEXT_STREAMING);
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            session.send(context.history().stream().map(ChatMessage::content).toList().toString());
            session.complete();
        }
    }
}
