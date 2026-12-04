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
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A conversation kept in a {@link ConversationPersistence} store must be the
 * conversation the model saw: compacted with the configured strategy, stored
 * with every {@link ChatMessage} field, and bounded in memory. Before this,
 * persisted memory ignored the strategy, kept only role and content, and cached
 * every conversation for the life of the JVM.
 */
class PersistentConversationMemoryCompactionTest {

    static final class MapPersistence implements ConversationPersistence {
        final ConcurrentHashMap<String, String> store = new ConcurrentHashMap<>();

        @Override
        public Optional<String> load(String conversationId) {
            return Optional.ofNullable(store.get(conversationId));
        }

        @Override
        public void save(String conversationId, String data) {
            store.put(conversationId, data);
        }

        @Override
        public void remove(String conversationId) {
            store.remove(conversationId);
        }
    }

    private static long summaries(List<ChatMessage> history) {
        return history.stream().filter(SummarizingCompaction::isSummary).count();
    }

    @Test
    void theConfiguredStrategyCompactsAndTheCompactedHistoryIsWhatReloads() {
        var store = new MapPersistence();
        var memory = new PersistentConversationMemory(store, 4, new SummarizingCompaction(2));
        for (int i = 0; i < 6; i++) {
            memory.addMessage("c", ChatMessage.user("u" + i));
        }

        var history = memory.getHistory("c");
        assertTrue(history.size() <= 4, "the history must fit the cap: " + history);
        assertEquals(1, summaries(history), "summarizing compaction must have run: " + history);
        assertEquals("u5", history.getLast().content());

        var reloaded = new PersistentConversationMemory(store, 4, new SummarizingCompaction(2)).getHistory("c");
        assertEquals(history, reloaded, "a restart must return the compacted history the model saw");
    }

    @Test
    void toolTurnsKeepEveryFieldAcrossARestart() {
        var store = new MapPersistence();
        var memory = new PersistentConversationMemory(store, 20);
        var call = new ChatMessage.ToolCall("call_1", "weather", "{\"city\":\"Montr\\u00e9al\"}");
        memory.addMessage("c", ChatMessage.user("weather?"));
        memory.addMessage("c", ChatMessage.assistantToolCalls(List.of(call)));
        memory.addMessage("c", ChatMessage.tool("{\"temp\":-3}", "call_1", "weather"));
        memory.addMessage("c", ChatMessage.assistant("It is -3."));

        var reloaded = new PersistentConversationMemory(store, 20).getHistory("c");

        assertEquals(memory.getHistory("c"), reloaded);
        assertEquals(List.of(call), reloaded.get(1).toolCalls());
        assertEquals("call_1", reloaded.get(2).toolCallId());
        assertEquals("weather", reloaded.get(2).name());
    }

    @Test
    void theStoredFormIsTheVersionedEnvelope() {
        var store = new MapPersistence();
        new PersistentConversationMemory(store, 20).addMessage("c", ChatMessage.user("hi"));

        assertTrue(store.store.get("c").startsWith("{\"v\":2,\"messages\":["), store.store.get("c"));
    }

    @Test
    void aConversationStoredBeforeTheEnvelopeIsStillRead() {
        var store = new MapPersistence();
        store.store.put("c", "[{\"role\":\"user\",\"content\":\"say \\\"hi\\\"\\nplease\"},"
                + "{\"role\":\"assistant\",\"content\":\"hi\"}]");

        var history = new PersistentConversationMemory(store, 20).getHistory("c");

        assertEquals(List.of(ChatMessage.user("say \"hi\"\nplease"), ChatMessage.assistant("hi")), history);
    }

    @Test
    void unreadableDataReadsAsAnEmptyHistory() {
        var store = new MapPersistence();
        store.store.put("c", "{not json");

        assertTrue(new PersistentConversationMemory(store, 20).getHistory("c").isEmpty());
    }

    @Test
    void manyCompactionsKeepASingleSummary() {
        var memory = new PersistentConversationMemory(new MapPersistence(), 6, new SummarizingCompaction(3));
        memory.addMessage("c", ChatMessage.system("You are helpful."));
        for (int i = 0; i < 200; i++) {
            memory.addMessage("c", ChatMessage.user("u" + i));
        }

        var history = memory.getHistory("c");
        assertEquals(1, summaries(history), "summaries must fold into one: " + history);
        assertTrue(history.size() <= 6);
        assertEquals("You are helpful.", history.getFirst().content());
        var summary = history.stream().filter(SummarizingCompaction::isSummary).findFirst().orElseThrow();
        // 1 system + 200 user messages, of which the last 3 stay verbatim.
        assertTrue(summary.content().startsWith("[Conversation summary of 197 earlier messages]"),
                summary.content());
    }

    @Test
    void aSummaryWrittenBeforeTheMarkerIsFoldedToo() {
        var compaction = new SummarizingCompaction(1);
        var legacy = ChatMessage.system("[Conversation summary of 4 earlier messages]\nuser: old");

        var result = compaction.compact(List.of(legacy, ChatMessage.user("a"), ChatMessage.user("b"),
                ChatMessage.user("c")), 3);

        assertEquals(1, summaries(result), result.toString());
        assertTrue(result.getFirst().content().startsWith("[Conversation summary of 6 earlier messages]"),
                result.getFirst().content());
    }

    @Test
    void theCacheDropsTheLeastRecentlyUsedConversation() {
        var store = new MapPersistence();
        var memory = new PersistentConversationMemory(store, 20, new SlidingWindowCompaction(), 3);
        for (int i = 0; i < 10; i++) {
            memory.addMessage("c" + i, ChatMessage.user("m" + i));
        }

        assertEquals(3, memory.cachedConversations());
        assertEquals(List.of(ChatMessage.user("m0")), memory.getHistory("c0"),
                "a dropped conversation must load again from the store");
    }

    @Test
    void aSlowSummarizerBlocksNeitherReadsNorTheNextTurn() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var slow = new SummarizingCompaction(1) {
            @Override
            protected String summarize(List<ChatMessage> oldMessages) {
                if (calls.getAndIncrement() == 0) {
                    entered.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.summarize(oldMessages);
            }
        };
        var memory = new PersistentConversationMemory(new MapPersistence(), 3, slow);
        memory.addMessage("c", ChatMessage.user("u0"));
        memory.addMessage("c", ChatMessage.user("u1"));
        memory.addMessage("c", ChatMessage.user("u2"));

        var compacting = Thread.ofVirtual().start(() -> memory.addMessage("c", ChatMessage.user("u3")));
        assertTrue(entered.await(10, TimeUnit.SECONDS));

        var reader = Thread.ofVirtual().start(() -> memory.getHistory("c"));
        reader.join(TimeUnit.SECONDS.toMillis(5));
        assertFalse(reader.isAlive(), "a read must not wait for the summarizer");

        var nextTurn = Thread.ofVirtual().start(() -> memory.addMessage("c", ChatMessage.user("u4")));
        nextTurn.join(TimeUnit.SECONDS.toMillis(5));
        assertFalse(nextTurn.isAlive(), "the next turn must not wait for the summarizer");

        release.countDown();
        compacting.join(TimeUnit.SECONDS.toMillis(10));

        var history = memory.getHistory("c");
        assertTrue(history.size() <= 3, history.toString());
        assertEquals("u4", history.getLast().content(), "the turn added during compaction must survive");
    }

    @Test
    void aConversationClearedDuringCompactionIsNotWrittenBack() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var slow = new SummarizingCompaction(1) {
            @Override
            protected String summarize(List<ChatMessage> oldMessages) {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.summarize(oldMessages);
            }
        };
        var store = new MapPersistence();
        var memory = new PersistentConversationMemory(store, 2, slow);
        memory.addMessage("c", ChatMessage.user("u0"));
        memory.addMessage("c", ChatMessage.user("u1"));
        var compacting = Thread.ofVirtual().start(() -> memory.addMessage("c", ChatMessage.user("u2")));
        assertTrue(entered.await(10, TimeUnit.SECONDS));

        memory.clear("c");
        release.countDown();
        compacting.join(TimeUnit.SECONDS.toMillis(10));

        assertFalse(store.store.containsKey("c"), "a cleared conversation must stay cleared");
        assertTrue(memory.getHistory("c").isEmpty());
    }

    @Test
    void aFailingStrategyStillKeepsTheNewTurn() {
        AiCompactionStrategy failing = new AiCompactionStrategy() {
            @Override
            public List<ChatMessage> compact(List<ChatMessage> messages, int maxMessages) {
                throw new IllegalStateException("boom");
            }

            @Override
            public String name() {
                return "failing";
            }
        };
        var memory = new PersistentConversationMemory(new MapPersistence(), 2, failing);
        memory.addMessage("c", ChatMessage.user("u0"));
        memory.addMessage("c", ChatMessage.user("u1"));
        memory.addMessage("c", ChatMessage.user("u2"));

        assertEquals(List.of(ChatMessage.user("u1"), ChatMessage.user("u2")), memory.getHistory("c"));
    }

    @Test
    void compactionStrategyIsTheOneConfigured() {
        var strategy = new SummarizingCompaction();
        assertEquals(strategy, new PersistentConversationMemory(new MapPersistence(), 4, strategy)
                .compactionStrategy());
    }
}
