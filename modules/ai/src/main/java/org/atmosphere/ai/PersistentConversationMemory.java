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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link AiConversationMemory} implementation backed by a
 * {@link ConversationPersistence} store. Maintains a write-through cache
 * in memory and persists after each mutation.
 *
 * <p>This bridges Atmosphere's durable session infrastructure to AI
 * conversation memory. Plug in a {@code ConversationPersistence} backed
 * by Redis, SQLite, or DurableSession metadata, and conversations survive
 * server restarts.</p>
 *
 * <p>Compaction is the same as {@link InMemoryConversationMemory}'s: the
 * {@link AiCompactionStrategy} it is given (sliding window by default) runs
 * when the history exceeds {@link #maxMessages()}, and what is stored is the
 * compacted history, so a reload returns what the model last saw.</p>
 *
 * <p>The stored form is a versioned JSON envelope,
 * {@code {"v":2,"messages":[...]}}, keeping every {@link ChatMessage} field, so
 * a tool result still pairs with the call it answers after a restart. A bare
 * JSON array of {@code {"role","content"}} objects, the form stored before the
 * envelope, is still read.</p>
 *
 * <p>The cache holds at most {@code maxCachedConversations} conversations and
 * drops the least recently used one beyond that; a dropped conversation is
 * loaded again from the store on its next use.</p>
 *
 * <p>Whose a conversation is ({@link #storesOwners()}) is stored beside the
 * history, under a key of its own that no conversation id can name, so a node of a
 * version that stores no owner rewrites the history without erasing it. It is
 * written before the first message is, written again with each later one, so a
 * store that expires its entries does not drop it first, and removed after the
 * history. A conversation that is another's is neither read nor added to by a
 * caller that names its owner, nor is its stored history written over.</p>
 */
public class PersistentConversationMemory implements AiConversationMemory {

    private static final Logger logger = LoggerFactory.getLogger(PersistentConversationMemory.class);

    /** The conversations kept in the cache when no bound is given. */
    public static final int DEFAULT_MAX_CACHED_CONVERSATIONS = 10_000;

    static final int ENVELOPE_VERSION = 2;

    /** The owner of conversation {@code id} is stored under this and {@code id}. */
    static final String OWNER_KEY_PREFIX = "atmosphere.owner/";

    /**
     * The history of a conversation whose id starts with {@link #OWNER_KEY_PREFIX} or this is stored under this
     * and its id: a client may choose any id ({@link #historyKey}).
     */
    static final String ESCAPED_KEY_PREFIX = "atmosphere.conversation/";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ConversationPersistence persistence;
    private final int maxMessages;
    private final AiCompactionStrategy compactionStrategy;
    private final Map<String, Conversation> cache;

    public PersistentConversationMemory(ConversationPersistence persistence) {
        this(persistence, 20);
    }

    public PersistentConversationMemory(ConversationPersistence persistence, int maxMessages) {
        this(persistence, maxMessages, new SlidingWindowCompaction());
    }

    /**
     * @param persistence        where conversations are stored
     * @param maxMessages        the history size that triggers compaction
     * @param compactionStrategy how an oversized history is compacted
     */
    public PersistentConversationMemory(ConversationPersistence persistence, int maxMessages,
                                        AiCompactionStrategy compactionStrategy) {
        this(persistence, maxMessages, compactionStrategy, DEFAULT_MAX_CACHED_CONVERSATIONS);
    }

    /**
     * @param persistence            where conversations are stored
     * @param maxMessages            the history size that triggers compaction
     * @param compactionStrategy     how an oversized history is compacted
     * @param maxCachedConversations the conversations kept in memory; the least
     *                               recently used one is dropped beyond it
     */
    public PersistentConversationMemory(ConversationPersistence persistence, int maxMessages,
                                        AiCompactionStrategy compactionStrategy,
                                        int maxCachedConversations) {
        if (maxMessages < 2) {
            throw new IllegalArgumentException("maxMessages must be >= 2, got " + maxMessages);
        }
        if (maxCachedConversations < 1) {
            throw new IllegalArgumentException(
                    "maxCachedConversations must be >= 1, got " + maxCachedConversations);
        }
        if (persistence == null || compactionStrategy == null) {
            throw new IllegalArgumentException("persistence and compactionStrategy are required");
        }
        this.persistence = persistence;
        this.maxMessages = maxMessages;
        this.compactionStrategy = compactionStrategy;
        this.cache = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Conversation> eldest) {
                return size() > maxCachedConversations;
            }
        };
    }

    @Override
    public List<ChatMessage> getHistory(String conversationId) {
        var conversation = held(conversationId);
        return conversation != null ? conversation.history.snapshot() : List.of();
    }

    @Override
    public List<ChatMessage> getHistory(String conversationId, String owner) {
        var conversation = held(conversationId);
        if (conversation == null) {
            return List.of();
        }
        if (!Objects.equals(conversation.owner, owner)) {
            logger.warn("Conversation {} is another's: not read", conversationId);
            return List.of();
        }
        return conversation.history.snapshot();
    }

    /** The conversation, from the cache or the store; {@code null} for none. */
    private Conversation held(String conversationId) {
        var cached = cached(conversationId);
        if (cached != null) {
            return cached;
        }
        var stored = persistence.load(historyKey(conversationId));
        return stored.isEmpty() ? null : cache(conversationId, loaded(conversationId, stored.get()));
    }

    @Override
    public void addMessage(String conversationId, ChatMessage message) {
        append(conversationId, heldOrNew(conversationId), message);
    }

    @Override
    public void addMessage(String conversationId, ChatMessage message, String owner) {
        var conversation = heldOrNew(conversationId);
        synchronized (conversation) {
            if (conversation.owner == null && conversation.history.snapshot().isEmpty()) {
                conversation.owner = owner;
            }
        }
        if (!Objects.equals(conversation.owner, owner)) {
            logger.warn("Conversation {} is another's: a message was not added to it", conversationId);
            return;
        }
        append(conversationId, conversation, message);
    }

    private Conversation heldOrNew(String conversationId) {
        // Loaded outside the cache lock: a slow store must not stall other conversations.
        var conversation = held(conversationId);
        return conversation != null ? conversation : cache(conversationId, loaded(conversationId, null));
    }

    private void append(String conversationId, Conversation conversation, ChatMessage message) {
        conversation.history.append(message, maxMessages, compactionStrategy,
                changed -> persist(conversationId, conversation, changed));
    }

    @Override
    public boolean storesOwners() {
        return true;
    }

    @Override
    public Optional<StoredConversation> stored(String conversationId) {
        var owner = persistence.loadOrFail(ownerKey(conversationId));
        if (owner.isEmpty()) {
            boolean cached;
            synchronized (cache) {
                cached = cache.containsKey(conversationId);
            }
            if (!cached && persistence.loadOrFail(historyKey(conversationId)).isEmpty()) {
                return Optional.empty();
            }
            // Again: another node may have stored both since, the owner first.
            owner = persistence.loadOrFail(ownerKey(conversationId));
        }
        var stored = owner.orElse(null);
        synchronized (cache) {
            // A copy left here by a connection that never departed, while the
            // conversation became another's on another node, is not gone on with.
            cache.computeIfPresent(conversationId,
                    (id, copy) -> Objects.equals(copy.owner, stored) ? copy : null);
        }
        return Optional.of(new StoredConversation(stored));
    }

    @Override
    public void clear(String conversationId) {
        Conversation conversation;
        synchronized (cache) {
            conversation = cache.remove(conversationId);
        }
        if (conversation != null) {
            conversation.history.clear();
        }
        // The history first: left alone, it would be nobody's.
        persistence.remove(historyKey(conversationId));
        persistence.remove(ownerKey(conversationId));
    }

    @Override
    public int maxMessages() {
        return maxMessages;
    }

    /**
     * The compaction strategy this memory compacts with. Exposed so the
     * processors' config-seam wiring ({@code org.atmosphere.ai.compaction})
     * is observable as runtime truth.
     */
    public AiCompactionStrategy compactionStrategy() {
        return compactionStrategy;
    }

    /** How many conversations the cache holds now. */
    int cachedConversations() {
        synchronized (cache) {
            return cache.size();
        }
    }

    /** A conversation in the cache, and whose it is; {@code null} for nobody's. */
    private static final class Conversation {
        private final CompactingHistory history;
        private volatile String owner;

        private Conversation(CompactingHistory history, String owner) {
            this.history = history;
            this.owner = owner;
        }
    }

    private static String ownerKey(String conversationId) {
        return OWNER_KEY_PREFIX + conversationId;
    }

    /** Where the history of a conversation is stored: under its id, unless that could name an owner's key. */
    private static String historyKey(String conversationId) {
        return conversationId.startsWith(OWNER_KEY_PREFIX) || conversationId.startsWith(ESCAPED_KEY_PREFIX)
                ? ESCAPED_KEY_PREFIX + conversationId : conversationId;
    }

    /** The conversation stored as {@code json} ({@code null} for none), with its stored owner. */
    private Conversation loaded(String conversationId, String json) {
        return new Conversation(new CompactingHistory(deserialize(json)),
                json == null ? null : persistence.loadOrFail(ownerKey(conversationId)).orElse(null));
    }

    private Conversation cached(String conversationId) {
        synchronized (cache) {
            return cache.get(conversationId);
        }
    }

    private Conversation cache(String conversationId, Conversation loaded) {
        synchronized (cache) {
            var existing = cache.putIfAbsent(conversationId, loaded);
            return existing != null ? existing : loaded;
        }
    }

    private void persist(String conversationId, Conversation conversation, List<ChatMessage> messages) {
        try {
            var owner = conversation.owner;
            var stored = persistence.loadOrFail(ownerKey(conversationId)).orElse(null);
            if (stored == null && owner != null) {
                // Before the history, and read back: a store may only log a failed save.
                persistence.save(ownerKey(conversationId), owner);
                stored = persistence.loadOrFail(ownerKey(conversationId)).orElse(null);
            }
            if (!Objects.equals(stored, owner)) {
                logger.warn("Conversation {} not persisted: its owner could not be stored, or it is stored as "
                        + "another's", conversationId);
                return;
            }
            persistence.save(historyKey(conversationId), serialize(messages));
            if (owner != null) {
                // After the history: what expires with age then expires no sooner.
                persistence.save(ownerKey(conversationId), owner);
            }
        } catch (RuntimeException e) {
            logger.warn("Failed to persist conversation {}: {}", conversationId, e.toString());
        }
    }

    /**
     * Serialize chat messages to the versioned envelope
     * {@code {"v":2,"messages":[{"role","content","toolCallId","name","toolCalls"}]}};
     * absent fields are left out.
     */
    static String serialize(List<ChatMessage> messages) {
        var root = MAPPER.createObjectNode();
        root.put("v", ENVELOPE_VERSION);
        var array = root.putArray("messages");
        for (var msg : messages) {
            var node = array.addObject();
            node.put("role", msg.role());
            if (msg.content() != null) {
                node.put("content", msg.content());
            }
            if (msg.toolCallId() != null) {
                node.put("toolCallId", msg.toolCallId());
            }
            if (msg.name() != null) {
                node.put("name", msg.name());
            }
            if (!msg.toolCalls().isEmpty()) {
                var calls = node.putArray("toolCalls");
                for (var call : msg.toolCalls()) {
                    var callNode = calls.addObject();
                    callNode.put("id", call.id());
                    callNode.put("name", call.name());
                    callNode.put("arguments", call.argumentsJson());
                }
            }
        }
        return MAPPER.writeValueAsString(root);
    }

    /**
     * Read chat messages from the versioned envelope, or from the bare
     * {@code [{"role","content"}]} array stored before it. Unreadable data
     * is logged and read as an empty history.
     */
    static List<ChatMessage> deserialize(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (JacksonException e) {
            logger.warn("Stored conversation is not valid JSON; reading it as empty: {}", e.getOriginalMessage());
            return new ArrayList<>();
        }
        JsonNode array;
        if (root.isArray()) {
            array = root;
        } else if (root.isObject() && root.path("messages").isArray()) {
            int version = root.path("v").asInt(0);
            if (version > ENVELOPE_VERSION) {
                logger.warn("Stored conversation has envelope version {}, newer than {}; reading the fields it knows",
                        version, ENVELOPE_VERSION);
            }
            array = root.path("messages");
        } else {
            logger.warn("Stored conversation has no messages array; reading it as empty");
            return new ArrayList<>();
        }
        var messages = new ArrayList<ChatMessage>(array.size());
        for (int i = 0; i < array.size(); i++) {
            var node = array.get(i);
            var role = text(node, "role");
            if (role == null) {
                continue;
            }
            var calls = new ArrayList<ChatMessage.ToolCall>();
            var callsNode = node.path("toolCalls");
            for (int c = 0; c < callsNode.size(); c++) {
                var call = callsNode.get(c);
                calls.add(new ChatMessage.ToolCall(text(call, "id"), text(call, "name"), text(call, "arguments")));
            }
            messages.add(new ChatMessage(role, text(node, "content"), text(node, "toolCallId"),
                    text(node, "name"), calls));
        }
        return messages;
    }

    private static String text(JsonNode node, String field) {
        var value = node.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }
}
