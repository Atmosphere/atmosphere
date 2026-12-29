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
package org.atmosphere.ai.processor;

import org.atmosphere.ai.AiConversationMemory;
import org.atmosphere.ai.llm.ChatMessage;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * An endpoint's conversation memory as one identity uses it: each message is
 * added as {@code owner}'s, so the first one stored records whose the
 * conversation is, and one that is another's is neither read, added to nor
 * cleared.
 *
 * @param memory the endpoint's memory, which stores owners, or not when only {@code taken} is to be asked
 * @param owner  whose the connection is ({@link AiEndpointHandler#ownerDigest}); {@code null} for nobody's
 * @param taken  whether another holds the id of a conversation: a run going on without its connection then reads
 *               nothing of it, and what it says is dropped, as it would make the conversation {@code owner}'s
 */
record OwnedConversationMemory(AiConversationMemory memory, String owner, Predicate<String> taken)
        implements AiConversationMemory {

    OwnedConversationMemory(AiConversationMemory memory, String owner) {
        this(memory, owner, conversationId -> false);
    }

    @Override
    public List<ChatMessage> getHistory(String conversationId) {
        return getHistory(conversationId, owner);
    }

    @Override
    public List<ChatMessage> getHistory(String conversationId, String owner) {
        return taken.test(conversationId) ? List.of() : memory.getHistory(conversationId, owner);
    }

    @Override
    public void addMessage(String conversationId, ChatMessage message) {
        addMessage(conversationId, message, owner);
    }

    @Override
    public void addMessage(String conversationId, ChatMessage message, String owner) {
        if (!taken.test(conversationId)) {
            memory.addMessage(conversationId, message, owner);
        }
    }

    /** Only when the conversation is {@code owner}'s: another node may have stored another's under the id. */
    @Override
    public void clear(String conversationId) {
        var stored = memory.stored(conversationId);
        if (stored.isEmpty() || Objects.equals(stored.get().owner(), owner)) {
            memory.clear(conversationId);
        }
    }

    @Override
    public int maxMessages() {
        return memory.maxMessages();
    }

    @Override
    public boolean storesOwners() {
        return memory.storesOwners();
    }

    @Override
    public Optional<StoredConversation> stored(String conversationId) {
        return memory.stored(conversationId);
    }

    /** The copy is the memory's own: a handoff's target is keyed by an id no connection can name. */
    @Override
    public void copyTo(String fromConversationId, String toConversationId) {
        for (var message : getHistory(fromConversationId)) {
            memory.addMessage(toConversationId, message);
        }
    }
}
