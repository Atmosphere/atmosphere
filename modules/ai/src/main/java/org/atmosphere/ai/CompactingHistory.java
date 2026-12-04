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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * One conversation's history and the compact-and-trim loop both conversation
 * memories share, so a history kept in memory and one kept in a
 * {@link ConversationPersistence} store are compacted the same way.
 *
 * <p>A compaction strategy may call a model to summarize ({@link LlmSummarizingCompaction}),
 * which can take seconds. It runs outside the lock: the history is copied, the
 * strategy compacts the copy, and the result replaces the history only if no
 * other change landed meanwhile. When one did, the messages added since the copy
 * are kept after the compacted ones; when another compaction already replaced the
 * history, this one is dropped and the history is only trimmed. Every change is
 * handed to the {@code onChange} callback under the lock, so a store sees its
 * saves in order.</p>
 */
final class CompactingHistory {

    private static final Logger logger = LoggerFactory.getLogger(CompactingHistory.class);

    private final ReentrantLock lock = new ReentrantLock();
    private final List<ChatMessage> messages;
    private long revision;
    private boolean cleared;

    CompactingHistory(List<ChatMessage> initial) {
        this.messages = new ArrayList<>(initial);
    }

    /** The current messages, copied. */
    List<ChatMessage> snapshot() {
        lock.lock();
        try {
            return List.copyOf(messages);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Append a message and, when the history exceeds {@code maxMessages},
     * compact it with {@code strategy}.
     *
     * @param onChange receives the history after each change, under the lock;
     *                 not called once the history was {@link #clear() cleared}
     */
    void append(ChatMessage message, int maxMessages, AiCompactionStrategy strategy,
                Consumer<List<ChatMessage>> onChange) {
        List<ChatMessage> copy;
        long copiedAt;
        lock.lock();
        try {
            if (cleared) {
                return;
            }
            messages.add(message);
            revision++;
            if (messages.size() <= maxMessages) {
                onChange.accept(List.copyOf(messages));
                return;
            }
            copy = List.copyOf(messages);
            copiedAt = revision;
        } finally {
            lock.unlock();
        }

        var compacted = compact(copy, maxMessages, strategy);

        lock.lock();
        try {
            if (cleared) {
                return;
            }
            if (revision == copiedAt) {
                messages.clear();
                messages.addAll(compacted);
            } else if (startsWith(messages, copy)) {
                var combined = new ArrayList<>(compacted);
                combined.addAll(messages.subList(copy.size(), messages.size()));
                trim(combined, maxMessages);
                messages.clear();
                messages.addAll(combined);
            } else {
                trim(messages, maxMessages);
            }
            revision++;
            onChange.accept(List.copyOf(messages));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Drop the history. A compaction still running on it is discarded, so it
     * cannot write a cleared conversation back.
     */
    void clear() {
        lock.lock();
        try {
            cleared = true;
            messages.clear();
            revision++;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Compact {@code messages} with {@code strategy}, then drop the oldest
     * non-system messages while the result still exceeds the cap. A strategy
     * that throws leaves the plain trim, so a failing summarizer never loses
     * the turn being added.
     */
    static List<ChatMessage> compact(List<ChatMessage> messages, int maxMessages,
                                     AiCompactionStrategy strategy) {
        List<ChatMessage> compacted;
        try {
            compacted = new ArrayList<>(strategy.compact(messages, maxMessages));
        } catch (RuntimeException e) {
            logger.warn("Compaction strategy '{}' failed; dropping the oldest messages instead",
                    strategy.name(), e);
            compacted = new ArrayList<>(messages);
        }
        trim(compacted, maxMessages);
        return compacted;
    }

    /** Drop the oldest non-system messages until the list fits the cap or only system messages remain. */
    static void trim(List<ChatMessage> messages, int maxMessages) {
        while (messages.size() > maxMessages) {
            int oldest = -1;
            for (int i = 0; i < messages.size(); i++) {
                if (!"system".equals(messages.get(i).role())) {
                    oldest = i;
                    break;
                }
            }
            if (oldest < 0) {
                return;
            }
            messages.remove(oldest);
        }
    }

    private static boolean startsWith(List<ChatMessage> list, List<ChatMessage> prefix) {
        return list.size() >= prefix.size() && list.subList(0, prefix.size()).equals(prefix);
    }
}
