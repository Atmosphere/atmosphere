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

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Compaction strategy that summarizes old messages into a single system-role
 * summary message. The most recent messages (within the recent window) are
 * preserved verbatim.
 *
 * <p>The summary is marked with {@link #SUMMARY_NAME}. The next compaction
 * folds the previous summary into the new one instead of keeping it as one
 * more system message, so a long conversation holds one summary, not one per
 * round. A summary written before the marker existed is recognized by its
 * {@value #SUMMARY_PREFIX} header.</p>
 *
 * <p>The default summarization is local (concatenation + truncation).
 * Override {@link #summarize(List)} for LLM-powered summarization.</p>
 */
public class SummarizingCompaction implements AiCompactionStrategy {

    /** The {@link ChatMessage#name()} that marks a summary this strategy wrote. */
    public static final String SUMMARY_NAME = "atmosphere.compaction.summary";

    static final String SUMMARY_PREFIX = "[Conversation summary of ";

    private static final Pattern SUMMARY_COUNT =
            Pattern.compile("^\\[Conversation summary of (\\d+) earlier messages]");

    private final int recentWindowSize;

    public SummarizingCompaction(int recentWindowSize) {
        this.recentWindowSize = recentWindowSize;
    }

    public SummarizingCompaction() {
        this(6);
    }

    /**
     * Whether {@code message} is a summary a summarizing compaction wrote.
     *
     * @param message the message to test
     * @return {@code true} for a system message carrying {@link #SUMMARY_NAME},
     *         or one starting with the summary header
     */
    public static boolean isSummary(ChatMessage message) {
        if (message == null || !"system".equals(message.role())) {
            return false;
        }
        return SUMMARY_NAME.equals(message.name())
                || (message.content() != null && message.content().startsWith(SUMMARY_PREFIX));
    }

    @Override
    public List<ChatMessage> compact(List<ChatMessage> messages, int maxMessages) {
        var systemMessages = new ArrayList<ChatMessage>();
        var previousSummaries = new ArrayList<ChatMessage>();
        var nonSystem = new ArrayList<ChatMessage>();
        for (var msg : messages) {
            if (isSummary(msg)) {
                previousSummaries.add(msg);
            } else if ("system".equals(msg.role())) {
                systemMessages.add(msg);
            } else {
                nonSystem.add(msg);
            }
        }
        // Budget for recent messages: maxMessages minus system messages minus 1 for the summary
        int recentBudget = maxMessages - systemMessages.size() - 1;
        int effectiveWindow = Math.min(recentWindowSize, Math.max(recentBudget, 0));

        if (nonSystem.size() <= effectiveWindow) {
            // Already within budget (system + non-system + summary won't exceed max)
            if (messages.size() <= maxMessages) {
                return new ArrayList<>(messages);
            }
            effectiveWindow = Math.min(nonSystem.size(), Math.max(recentBudget, 0));
        }
        if (recentBudget < 0 || (nonSystem.isEmpty() && previousSummaries.isEmpty())) {
            // No room for a summary next to the system messages, or nothing to
            // summarize: keep the system messages within the cap
            var result = new ArrayList<>(systemMessages);
            while (result.size() > maxMessages) {
                result.removeLast();
            }
            return result;
        }
        var splitPoint = nonSystem.size() - effectiveWindow;
        var oldMessages = nonSystem.subList(0, splitPoint);
        var recentMessages = nonSystem.subList(splitPoint, nonSystem.size());

        // The previous summaries come first: they cover what precedes the old messages.
        var folded = new ArrayList<ChatMessage>(previousSummaries.size() + oldMessages.size());
        folded.addAll(previousSummaries);
        folded.addAll(oldMessages);
        int covered = oldMessages.size();
        for (var previous : previousSummaries) {
            covered += summarizedCount(previous);
        }

        var summary = summarize(folded);
        var result = new ArrayList<ChatMessage>(systemMessages.size() + 1 + recentMessages.size());
        result.addAll(systemMessages);
        result.add(new ChatMessage("system",
                SUMMARY_PREFIX + covered + " earlier messages]\n" + summary, null, SUMMARY_NAME));
        result.addAll(recentMessages);
        return result;
    }

    /** How many messages a summary covers, read from its header; 1 when the header has no count. */
    private static int summarizedCount(ChatMessage summary) {
        var content = summary.content();
        if (content != null) {
            var matcher = SUMMARY_COUNT.matcher(content);
            if (matcher.find()) {
                try {
                    return Integer.parseInt(matcher.group(1));
                } catch (NumberFormatException e) {
                    return 1;
                }
            }
        }
        return 1;
    }

    /**
     * Summarize old messages into a condensed text. Override for LLM-powered
     * summarization.
     *
     * @param oldMessages the messages to summarize
     * @return the summary text
     */
    protected String summarize(List<ChatMessage> oldMessages) {
        var sb = new StringBuilder();
        for (var msg : oldMessages) {
            sb.append(msg.role()).append(": ");
            var content = msg.content();
            if (content != null && content.length() > 100) {
                sb.append(content, 0, 100).append("...");
            } else {
                sb.append(content);
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    @Override
    public String name() {
        return "summarizing";
    }
}
