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

import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.ai.resume.ModelTurnMemo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link StreamingSession} wrapper that captures streamed streaming texts and saves
 * the full conversation turn (user message + assistant response) to an
 * {@link AiConversationMemory} when streaming completes.
 *
 * <p>This solves the core challenge of async streaming: the LLM response arrives
 * streaming-text-by-streaming-text via callbacks, so we need to accumulate the full
 * response before we can store it in memory.</p>
 *
 * <p>On a durable run, the turn it captures is bound to its
 * {@link ModelTurnMemo} ({@link #bindTurn}): each message is then written once
 * per run ({@link ModelTurnMemo#writeMemoryOnce}), so a resume that drives the
 * turn again does not write it to the memory a second time.</p>
 */
class MemoryCapturingSession extends DelegatingStreamingSession {

    private static final Logger logger = LoggerFactory.getLogger(MemoryCapturingSession.class);

    private final AiConversationMemory memory;
    private final String conversationId;
    private final String userMessage;
    private final StringBuffer accumulated = new StringBuffer();
    private volatile ModelTurnMemo turn;

    MemoryCapturingSession(StreamingSession delegate, AiConversationMemory memory,
                           String conversationId, String userMessage) {
        super(delegate);
        this.memory = memory;
        this.conversationId = conversationId;
        this.userMessage = userMessage;
    }

    /**
     * Bind the durable model turn this session captures, once its ordinal in
     * the run is taken; unbound, every message is written as it ends.
     */
    void bindTurn(ModelTurnMemo memo) {
        this.turn = memo;
    }

    @Override
    public void send(String text) {
        accumulated.append(text);
        delegate.send(text);
    }

    @Override
    public void sendContent(Content content) {
        // Tee the textual shape of Content.Text into the memory buffer so
        // assistant text arriving via sendContent() (not just send()) is
        // persisted. Binary variants have no text projection for memory
        // storage — forward them to the delegate so the leaf session emits
        // the binary frame on the wire.
        if (content instanceof Content.Text text) {
            accumulated.append(text.text());
        }
        delegate.sendContent(content);
    }

    @Override
    public void complete() {
        saveToMemory(accumulated.toString());
        delegate.complete();
    }

    @Override
    public void complete(String summary) {
        saveToMemory(summary);
        delegate.complete(summary);
    }

    @Override
    public void error(Throwable t) {
        // On error, save only the user message (no partial assistant response)
        try {
            write("user", () -> memory.addMessage(conversationId, ChatMessage.user(userMessage)));
        } catch (Exception e) {
            logger.error("Failed to save user message to memory on error", e);
        }
        delegate.error(t);
    }

    @Override
    public void emit(AiEvent event) {
        if (event instanceof AiEvent.TextDelta delta) {
            accumulated.append(delta.text());
        }
        delegate.emit(event);
    }

    private void saveToMemory(String assistantResponse) {
        write("user", () -> memory.addMessage(conversationId, ChatMessage.user(userMessage)));
        if (!assistantResponse.isEmpty()) {
            write("assistant", () -> memory.addMessage(conversationId, ChatMessage.assistant(assistantResponse)));
        }
    }

    private void write(String part, Runnable write) {
        var memo = turn;
        if (memo == null) {
            write.run();
        } else {
            memo.writeMemoryOnce(part, conversationId, userMessage, write);
        }
    }
}
