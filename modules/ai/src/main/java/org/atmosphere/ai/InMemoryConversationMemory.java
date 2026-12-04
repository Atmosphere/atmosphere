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

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Default in-memory implementation of {@link AiConversationMemory}.
 *
 * <p>Uses a {@link ConcurrentHashMap} keyed by conversation ID, with a sliding
 * window that evicts the oldest non-system messages when the limit is exceeded,
 * or the {@link AiCompactionStrategy} it is given.</p>
 */
public class InMemoryConversationMemory implements AiConversationMemory {

    private final ConcurrentMap<String, CompactingHistory> store = new ConcurrentHashMap<>();
    private final int maxMessages;
    private final AiCompactionStrategy compactionStrategy;

    public InMemoryConversationMemory() {
        this(20);
    }

    public InMemoryConversationMemory(int maxMessages) {
        this(maxMessages, new SlidingWindowCompaction());
    }

    public InMemoryConversationMemory(int maxMessages, AiCompactionStrategy compactionStrategy) {
        if (maxMessages < 2) {
            throw new IllegalArgumentException("maxMessages must be >= 2, got " + maxMessages);
        }
        this.maxMessages = maxMessages;
        this.compactionStrategy = compactionStrategy;
    }

    @Override
    public List<ChatMessage> getHistory(String conversationId) {
        var history = store.get(conversationId);
        return history == null ? List.of() : history.snapshot();
    }

    @Override
    public void addMessage(String conversationId, ChatMessage message) {
        store.computeIfAbsent(conversationId, k -> new CompactingHistory(List.of()))
                .append(message, maxMessages, compactionStrategy, changed -> { });
    }

    @Override
    public void clear(String conversationId) {
        var history = store.remove(conversationId);
        if (history != null) {
            history.clear();
        }
    }

    @Override
    public int maxMessages() {
        return maxMessages;
    }

    /**
     * The compaction strategy this memory evicts with. Exposed so the
     * processors' config-seam wiring ({@code org.atmosphere.ai.compaction})
     * is observable as runtime truth.
     */
    public AiCompactionStrategy compactionStrategy() {
        return compactionStrategy;
    }
}
