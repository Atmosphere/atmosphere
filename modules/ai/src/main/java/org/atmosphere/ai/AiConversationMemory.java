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
import java.util.Optional;

/**
 * SPI for conversation memory. Stores chat history per conversation (keyed by
 * {@link org.atmosphere.cpr.AtmosphereResource#uuid()}) so that AI adapters
 * can provide multi-turn context to the LLM.
 *
 * <p>The default implementation is {@link InMemoryConversationMemory}, which
 * uses a sliding window to cap memory usage.</p>
 */
public interface AiConversationMemory {

    /**
     * Retrieve the conversation history for the given conversation ID.
     *
     * @param conversationId typically {@code resource.uuid()}
     * @return an unmodifiable list of prior messages, oldest first
     */
    List<ChatMessage> getHistory(String conversationId);

    /**
     * Append a message to the conversation history.
     *
     * @param conversationId typically {@code resource.uuid()}
     * @param message        the message to store
     */
    void addMessage(String conversationId, ChatMessage message);

    /**
     * Clear the conversation history for the given conversation ID.
     * Should be called when a client disconnects to prevent memory leaks.
     *
     * @param conversationId typically {@code resource.uuid()}
     */
    void clear(String conversationId);

    /**
     * Maximum number of messages to retain per conversation.
     *
     * @return the sliding window size
     */
    int maxMessages();

    /**
     * Whether this memory keeps whose a conversation is with it
     * ({@link #stored}, {@link #getHistory(String, String)},
     * {@link #addMessage(String, ChatMessage, String)}), so
     * a conversation that outlives the process, or is read on another node,
     * is not continued by another identity. {@code false} by default: an
     * endpoint then goes by the connections it has seen itself.
     *
     * @return {@code true} when the owner of a conversation is stored
     */
    default boolean storesOwners() {
        return false;
    }

    /**
     * What this memory holds for a conversation before anyone goes on with
     * it. Asked for each connection under an id the endpoint knows no owner
     * of, so it neither caches the history nor displaces another
     * conversation. Meaningful only when {@link #storesOwners()}.
     *
     * @param conversationId typically {@code resource.uuid()}
     * @return the stored conversation, or empty when there is none
     * @throws RuntimeException if that could not be read: the connection is
     *                          then refused
     */
    default Optional<StoredConversation> stored(String conversationId) {
        return Optional.empty();
    }

    /**
     * The conversation history as {@code owner}'s: empty when the conversation
     * is another's. One id may have been taken for two identities on two nodes
     * before either stored a message, which {@link #stored} could not tell.
     *
     * @param conversationId typically {@code resource.uuid()}
     * @param owner          whose the connection is; {@code null} for nobody's
     * @return an unmodifiable list of prior messages, oldest first
     */
    default List<ChatMessage> getHistory(String conversationId, String owner) {
        return getHistory(conversationId);
    }

    /**
     * Append a message to the conversation history of {@code owner}, which a
     * memory that {@link #storesOwners()} stores with the first message. Such
     * a memory leaves a conversation that is another's as it is.
     *
     * @param conversationId typically {@code resource.uuid()}
     * @param message        the message to store
     * @param owner          whose the conversation is, in the form
     *                       {@link #stored} gives it back; {@code null} for
     *                       nobody's
     */
    default void addMessage(String conversationId, ChatMessage message, String owner) {
        addMessage(conversationId, message);
    }

    /**
     * A stored conversation.
     *
     * @param owner whose it is, as given to
     *              {@link #addMessage(String, ChatMessage, String)};
     *              {@code null} when it was stored without an owner
     */
    record StoredConversation(String owner) {
    }

    /**
     * Deep copy conversation history from one conversation to another.
     * Used during agent handoffs to transfer context to the target agent.
     *
     * <p>The default implementation reads the source history and appends
     * each message to the target. Implementations may override for efficiency.</p>
     *
     * @param fromConversationId source conversation
     * @param toConversationId   target conversation
     */
    default void copyTo(String fromConversationId, String toConversationId) {
        for (var message : getHistory(fromConversationId)) {
            addMessage(toConversationId, message);
        }
    }
}
