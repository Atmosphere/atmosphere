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
package org.atmosphere.ai.resume;

import org.atmosphere.ai.AiConfidence;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.Content;
import org.atmosphere.ai.DelegatingStreamingSession;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.TokenUsage;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The session a runtime writes one model turn of a durable run on: it forwards
 * every call to the turn's decorators and records it as a
 * {@link ModelTurnFrames.Frame}, raw, before any guardrail or output decorator
 * sees it. Token usage, from {@link #usage} or the usage map of an
 * {@link AiEvent.Complete} event, is forwarded and not recorded.
 *
 * <p>The turn cannot be recorded, and the recorder drops what it holds, once it
 * passes its byte bound, on binary content, an approval request, an error, a
 * handoff or a nested {@code stream}, a frame that does not survive the journal
 * encoding ({@link ModelTurnFrames#encode}), or a call the turn's decorators
 * fail. The calls are forwarded all the same.</p>
 *
 * @since 4.0
 */
public final class ModelTurnRecorder extends DelegatingStreamingSession {

    private final long maxBytes;
    private final List<String> frames = new ArrayList<>();
    private final StringBuilder text = new StringBuilder();
    private long textBytes;
    private long bytes;
    private String unrecordable;
    private boolean ended;

    /**
     * @param delegate the turn's decorated session
     * @param maxBytes the largest encoded turn recorded
     */
    public ModelTurnRecorder(StreamingSession delegate, long maxBytes) {
        super(delegate);
        this.maxBytes = maxBytes;
    }

    @Override
    public void send(String chunk) {
        recordText(chunk);
        forward(() -> delegate.send(chunk));
    }

    @Override
    public void sendContent(Content content) {
        if (content instanceof Content.Text t) {
            recordText(t.text());
        } else {
            refuse("binary content");
        }
        forward(() -> delegate.sendContent(content));
    }

    @Override
    public void sendMetadata(String key, Object value) {
        record(new ModelTurnFrames.Metadata(key, value));
        forward(() -> delegate.sendMetadata(key, value));
    }

    @Override
    public void usage(TokenUsage usage) {
        forward(() -> delegate.usage(usage));
    }

    @Override
    public void confidence(AiConfidence confidence) {
        record(new ModelTurnFrames.Confidence(confidence));
        forward(() -> delegate.confidence(confidence));
    }

    @Override
    public void toolCallDelta(String toolCallId, String argsChunk) {
        record(new ModelTurnFrames.ToolCallDelta(toolCallId, argsChunk));
        forward(() -> delegate.toolCallDelta(toolCallId, argsChunk));
    }

    @Override
    public void progress(String message) {
        record(new ModelTurnFrames.Progress(message));
        forward(() -> delegate.progress(message));
    }

    @Override
    public void emit(AiEvent event) {
        if (event instanceof AiEvent.ApprovalRequired) {
            refuse("an approval request");
        } else if (event instanceof AiEvent.HumanInputRequired) {
            refuse("a question to a human");
        } else if (event instanceof AiEvent.Error) {
            refuse("an error");
        } else if (event instanceof AiEvent.Complete complete) {
            // Usage is not recorded, as StreamingSession.usage is not: a
            // replayed turn reports and charges none.
            record(new ModelTurnFrames.Event(new AiEvent.Complete(complete.summary(), Map.of())));
            markEnded();
        } else {
            record(new ModelTurnFrames.Event(event));
        }
        forward(() -> delegate.emit(event));
    }

    @Override
    public void complete() {
        record(new ModelTurnFrames.Complete(false, null));
        markEnded();
        forward(delegate::complete);
    }

    @Override
    public void complete(String summary) {
        record(new ModelTurnFrames.Complete(true, summary));
        markEnded();
        forward(() -> delegate.complete(summary));
    }

    @Override
    public void error(Throwable t) {
        refuse("an error");
        delegate.error(t);
    }

    @Override
    public void stream(String message) {
        refuse("a nested stream");
        delegate.stream(message);
    }

    @Override
    public void stream(String message, List<Content> parts) {
        refuse("a nested stream");
        delegate.stream(message, parts);
    }

    @Override
    public void handoff(String agentName, String message) {
        refuse("a handoff");
        delegate.handoff(agentName, message);
    }

    /**
     * Why the turn cannot be recorded, or {@code null} when it can: it ended
     * with a {@code complete} and nothing refused it.
     */
    public synchronized String unrecordableReason() {
        if (unrecordable != null) {
            return unrecordable;
        }
        return ended ? null : "it did not complete";
    }

    /** The turn's encoded frames, in order; empty once it cannot be recorded. */
    public synchronized List<String> frames() {
        flushText();
        return unrecordable != null ? List.of() : List.copyOf(frames);
    }

    private synchronized void markEnded() {
        ended = true;
    }

    private synchronized void recordText(String chunk) {
        if (unrecordable != null || chunk == null) {
            return;
        }
        text.append(chunk);
        textBytes += chunk.getBytes(StandardCharsets.UTF_8).length;
        checkBound(bytes + textBytes);
    }

    private synchronized void record(ModelTurnFrames.Frame frame) {
        if (unrecordable != null) {
            return;
        }
        flushText();
        if (unrecordable == null) {
            append(frame);
        }
    }

    private void flushText() {
        if (unrecordable != null || text.isEmpty()) {
            return;
        }
        var joined = new ModelTurnFrames.Text(text.toString());
        text.setLength(0);
        textBytes = 0;
        append(joined);
    }

    private void append(ModelTurnFrames.Frame frame) {
        String json;
        try {
            json = ModelTurnFrames.encode(frame);
        } catch (IllegalArgumentException e) {
            refuseLocked(e.getMessage());
            return;
        }
        bytes += json.getBytes(StandardCharsets.UTF_8).length + 1;
        if (checkBound(bytes)) {
            frames.add(json);
        }
    }

    private boolean checkBound(long size) {
        if (size > maxBytes) {
            refuseLocked("it is larger than " + maxBytes + " bytes");
            return false;
        }
        return true;
    }

    private synchronized void refuse(String reason) {
        refuseLocked(reason);
    }

    private void refuseLocked(String reason) {
        if (unrecordable == null) {
            unrecordable = reason;
        }
        frames.clear();
        text.setLength(0);
        textBytes = 0;
    }

    private void forward(Runnable call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            refuse("its decorators failed a call: " + e);
            throw e;
        }
    }
}
