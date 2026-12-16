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

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiException;
import org.atmosphere.ai.Content;
import org.atmosphere.ai.DefaultStreamingSession;
import org.atmosphere.ai.DelegatingStreamingSession;
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.filter.AiStreamMessage;

import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * {@link StreamingSession} decorator that mirrors the text and the terminal
 * frame a client receives into the run's {@link RunEventReplayBuffer}. This is
 * the producer side of the reattach wire — without it the buffer stays empty in
 * production and {@link RunReattachSupport#replayPendingRun} has nothing to
 * drain on reconnect.
 *
 * <p>The endpoint handler installs it directly above the connection's leaf
 * session, below {@code AiStreamingSession}, where every outbound frame of the
 * run passes: what the {@code @Prompt} method sends itself and what the runtime
 * streams for {@code session.stream(...)} alike. Text arrives as
 * {@code send}, {@code sendContent} with a text part, or an
 * {@link AiEvent.TextDelta}; the terminal frame as {@code complete},
 * {@code error} (a {@link RunCancelledException} is captured as the
 * {@code cancelled} frame), {@link AiEvent.Complete} or {@link AiEvent.Error}; the
 * echo of the run's prompt to a {@code broadcastReply} room as
 * {@link #sendPrompt}; tool events and metadata ({@link #sendMetadata}) as
 * well. Other frames (progress) are not captured.</p>
 *
 * <p>The capture happens BEFORE the delegate write so the client sees
 * the live stream unchanged and a disconnect between the buffer write
 * and the transport write still preserves the event for replay.
 * Complement / error paths are captured too so reconnecting clients
 * can reconstruct the complete dialog state, including terminal
 * markers.</p>
 *
 * <p>The run's end is decided once, by the replay buffer: the first terminal
 * event it records is the run's end, and the delegate is written exactly one
 * terminal frame, the one standing for that end. A terminal call made after
 * the run already ended (a timeout recorded its end first, or a disconnect
 * ending the run raced the {@code @Prompt} completing it) writes the end the
 * run recorded, so the client and a reattached client see the same end;
 * every later terminal call is dropped.</p>
 *
 * <p>While the delegate writes the frame of a captured event, the event's
 * place in the run is {@link #positionOfFrameBeingWritten(StreamingSession)}
 * for the delegate, on the writing thread: a long-polling reply records the
 * event as handed to its client once a poll wrote the frame
 * ({@link RunEventReplayBuffer#handed}), so a later poll of that client carrying
 * the run id is not handed the event again, unless an earlier event of the run
 * never reached the client.</p>
 *
 * <p>Extends {@link DelegatingStreamingSession} so every interface
 * method that this decorator does not explicitly override is forwarded
 * automatically. The class originally hand-wrote each delegation and
 * missed {@code handoff()} — the trap the base class exists to
 * prevent.</p>
 */
public final class RunEventCapturingSession extends DelegatingStreamingSession {

    /** The captured event whose frame a delegate writes on this thread, while it does. */
    private static final ThreadLocal<Writing> WRITING = new ThreadLocal<>();

    /** {@code session} is writing the frame of the run event at {@code position}. */
    private record Writing(StreamingSession session, RunEventReplayBuffer.Position position) {
    }

    private final RunEventReplayBuffer buffer;
    /** Set by the terminal call that writes the delegate its one terminal frame. */
    private final AtomicBoolean terminalWritten = new AtomicBoolean();

    public RunEventCapturingSession(StreamingSession delegate, RunEventReplayBuffer buffer) {
        super(delegate);
        this.buffer = Objects.requireNonNull(buffer, "buffer");
    }

    /**
     * The place in its run of the captured event whose frame {@code session},
     * the session a {@code RunEventCapturingSession} decorates, is writing on
     * the calling thread, or {@code null} when it writes none: what a client
     * that receives the frame was handed of the run.
     *
     * @param session the session writing a frame
     */
    public static RunEventReplayBuffer.Position positionOfFrameBeingWritten(StreamingSession session) {
        var writing = WRITING.get();
        return writing != null && writing.session() == session ? writing.position() : null;
    }

    @Override
    public void send(String text) {
        inOrder(() -> {
            var position = captureText(text);
            if (delegate.isClosed()) {
                return;
            }
            writing(position, s -> s.send(text));
        });
    }

    /**
     * Echo the prompt that started the run to the room the run's reply is
     * broadcast to ({@link DefaultStreamingSession#sendPrompt}), recording it as
     * the run's {@code prompt} event (payload: the prompt text) so a client that
     * reattaches to the run is replayed it, once, with the reply. Nothing is sent
     * or recorded when the delegate is not a room session, the text is empty or
     * the run already ended.
     *
     * @param text the prompt
     * @param from the room member id ({@link org.atmosphere.ai.RoomMemberIds}) of the member who sent it
     */
    public void sendPrompt(String text, String from) {
        if (!(delegate instanceof DefaultStreamingSession leaf) || text == null || text.isEmpty()) {
            return;
        }
        inOrder(() -> {
            var event = buffer.captureIfOpen(AiStreamMessage.PROMPT_TYPE, text, numbering());
            if (event == null || delegate.isClosed()) {
                return;
            }
            writing(new RunEventReplayBuffer.Position(buffer, event.sequence()), s -> leaf.sendPrompt(text, from));
        });
    }

    /**
     * Record a metadata frame (the model's name, token counts, routing) as the
     * run's {@code metadata} event, its payload {@code {"key": …, "value": …}},
     * then write it: a client that reattaches gets it with the rest of the
     * turn instead of losing it to a connection that went away. The run id's
     * own announcement is not recorded — a reattached client already holds it.
     */
    @Override
    public void sendMetadata(String key, Object value) {
        inOrder(() -> {
            RunEventReplayBuffer.Position position = null;
            if (key != null && !RunReattachSupport.RUN_ID_HEADER.equals(key)) {
                position = captureMetadata(key, value);
                if (position != null && delegate.isClosed()) {
                    return;
                }
            }
            writing(position, s -> s.sendMetadata(key, value));
        });
    }

    /** The event type a metadata frame is recorded under. */
    public static final String METADATA_TYPE = "metadata";

    private RunEventReplayBuffer.Position captureMetadata(String key, Object value) {
        String json;
        try {
            var node = EVENT_JSON.createObjectNode();
            node.put("key", key);
            node.set("value", EVENT_JSON.valueToTree(value));
            json = EVENT_JSON.writeValueAsString(node);
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(RunEventCapturingSession.class)
                    .debug("Metadata {} not recorded for replay", key, e);
            return null;
        }
        var captured = buffer.captureIfOpen(METADATA_TYPE, json, numbering());
        return captured != null ? new RunEventReplayBuffer.Position(buffer, captured.sequence()) : null;
    }

    @Override
    public void sendContent(Content content) {
        if (content instanceof Content.Text text) {
            inOrder(() -> {
                var position = captureText(text.text());
                if (delegate.isClosed()) {
                    return;
                }
                writing(position, s -> s.sendContent(content));
            });
            return;
        }
        delegate.sendContent(content);
    }

    @Override
    public void emit(AiEvent event) {
        inOrder(() -> emitInOrder(event));
    }

    private void emitInOrder(AiEvent event) {
        RunEventReplayBuffer.Position position = null;
        switch (event) {
            case AiEvent.TextDelta delta -> {
                position = captureText(delta.text());
                if (delegate.isClosed()) {
                    return;
                }
            }
            case AiEvent.Complete complete -> {
                end("complete", complete.summary() != null ? complete.summary() : "", s -> s.emit(event));
                return;
            }
            case AiEvent.Error error -> {
                end("error", error.message() != null ? error.message() : "error", s -> s.emit(event));
                return;
            }
            case AiEvent.ToolStart start -> {
                position = captureEvent(event);
                if (delegate.isClosed()) {
                    return;
                }
            }
            case AiEvent.ToolResult result -> {
                position = captureEvent(event);
                if (delegate.isClosed()) {
                    return;
                }
            }
            case AiEvent.ToolError toolError -> {
                position = captureEvent(event);
                if (delegate.isClosed()) {
                    return;
                }
            }
            case AiEvent.ApprovalRequired approval -> {
                // A client that reattaches while the tool waits gets its card
                // back, and can answer it (replayed while still pending only).
                position = captureEvent(event);
                if (delegate.isClosed()) {
                    return;
                }
            }
            case AiEvent.HumanInputRequired question -> {
                // A client that reattaches while the body waits for a human gets
                // the question back, and can answer it (replayed while pending only).
                position = captureEvent(event);
                if (delegate.isClosed()) {
                    return;
                }
            }
            case AiEvent.Handoff handoff -> {
                // A reattached client is shown the handoff before the answer
                // of the agent the turn was handed to.
                position = captureEvent(event);
                if (delegate.isClosed()) {
                    return;
                }
            }
            default -> {
                // Not a text, tool or terminal frame: forwarded, not captured.
            }
        }
        writing(position, s -> s.emit(event));
    }

    /**
     * Capture a tool event ({@code tool-start}, {@code tool-result},
     * {@code tool-error}) under its event type, its payload the event's JSON —
     * the {@code data} of the {@code event} frame the client receives — so a
     * client that reattaches gets the tool's card back with the answer.
     *
     * @return the captured event's place in the run, or {@code null} when the
     * run already ended or the event cannot be written as JSON
     */
    private RunEventReplayBuffer.Position captureEvent(AiEvent event) {
        String json;
        try {
            json = EVENT_JSON.writeValueAsString(event);
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(RunEventCapturingSession.class)
                    .debug("Tool event {} not recorded for replay", event.eventType(), e);
            return null;
        }
        var captured = buffer.captureIfOpen(event.eventType(), json, numbering());
        return captured != null ? new RunEventReplayBuffer.Position(buffer, captured.sequence()) : null;
    }

    private static final ObjectMapper EVENT_JSON = new ObjectMapper();

    /**
     * Has the delegate write a frame, with {@code position}, the place in the
     * run of the event it stands for, as its
     * {@link #positionOfFrameBeingWritten(StreamingSession)} meanwhile; a frame
     * of no captured event ({@code null}) is written with none.
     */
    private void writing(RunEventReplayBuffer.Position position, Consumer<StreamingSession> write) {
        var previous = WRITING.get();
        if (position != null) {
            WRITING.set(new Writing(delegate, position));
        } else {
            WRITING.remove();
        }
        try {
            write.accept(delegate);
        } finally {
            if (previous != null) {
                WRITING.set(previous);
            } else {
                WRITING.remove();
            }
        }
    }

    /**
     * Run {@code step}, which captures an event and writes its frame, holding
     * the delegate's frame order ({@link DefaultStreamingSession#inFrameOrder}):
     * the event is numbered as it is captured, and a frame another thread
     * numbered between the capture and the write would reach the client first,
     * the captured one then dropped as a duplicate for its lower {@code seq}.
     * The run's listeners are handed the event once the lock is
     * released ({@link RunEventReplayBuffer#deferringDeliveries}): a listener
     * writes to another connection, through broadcast filters that may write a
     * frame of this session, and must not do it holding this session's lock.
     * A delegate that is not a {@link DefaultStreamingSession} numbers its
     * frames as it writes them, under its own lock.
     */
    private void inOrder(Runnable step) {
        if (!(delegate instanceof DefaultStreamingSession leaf)) {
            step.run();
            return;
        }
        if (RunEventReplayBuffer.isDeferringDeliveries()) {
            // A capture this thread is already making delivers once its lock is released.
            leaf.inFrameOrder(step);
            return;
        }
        var deliveries = new java.util.ArrayList<Runnable>();
        try {
            leaf.inFrameOrder(() -> RunEventReplayBuffer.deferringDeliveries(deliveries, step));
        } finally {
            RunEventReplayBuffer.deliver(deliveries);
        }
    }

    /**
     * How the delegate numbers the frame of an event captured now, so the event
     * carries its frame's {@code seq} before anything listening to the run sees
     * it, also when the delegate, its client gone, never writes it; {@code null}
     * when the delegate is not a {@link DefaultStreamingSession}, whose frames
     * are then numbered as they are written.
     */
    private RunEventReplayBuffer.Numbering numbering() {
        return delegate instanceof DefaultStreamingSession leaf
                ? new RunEventReplayBuffer.Numbering(leaf.sessionId(), leaf::nextFrameSequence)
                : null;
    }

    /**
     * End the run with the terminal event {@code type} unless it already ended,
     * and write the delegate the run's one terminal frame unless it was written
     * already: {@code frame} when this call ended the run, or when the run
     * recorded an end of the same type; otherwise the frame of the end the run
     * recorded, so the client is written the end its replay ends with.
     */
    private void end(String type, String payload, Consumer<StreamingSession> frame) {
        inOrder(() -> endInOrder(type, payload, frame));
    }

    private void endInOrder(String type, String payload, Consumer<StreamingSession> frame) {
        var event = buffer.terminateEvent(type, payload, numbering());
        if (!terminalWritten.compareAndSet(false, true)) {
            // A terminal frame was written already: the session ended once.
            return;
        }
        if (event != null) {
            writing(new RunEventReplayBuffer.Position(buffer, event.sequence()), frame);
            return;
        }
        // Already ended (a timeout recorded its end first, or a racing terminal call did).
        var recorded = buffer.terminal().orElse(null);
        if (recorded == null) {
            var sequence = buffer.lastSequence();
            writing(sequence >= 0 ? new RunEventReplayBuffer.Position(buffer, sequence) : null, frame);
            return;
        }
        writing(new RunEventReplayBuffer.Position(buffer, recorded.sequence()),
                type.equals(recorded.type()) ? frame : frameOf(recorded));
    }

    /** The terminal frame standing for the run's recorded end {@code end}. */
    private static Consumer<StreamingSession> frameOf(RunEvent end) {
        var payload = end.payload();
        if ("complete".equals(end.type())) {
            return payload == null || payload.isEmpty() ? StreamingSession::complete : s -> s.complete(payload);
        }
        if (RunCancelledException.FRAME_TYPE.equals(end.type())) {
            var reason = RunCancelledException.Reason.fromWire(payload).orElse(RunCancelledException.Reason.CALLER);
            return s -> s.error(new RunCancelledException(reason));
        }
        var message = payload != null && !payload.isEmpty() ? payload : "error";
        return s -> s.error(new AiException(message));
    }

    /**
     * Capture a text frame under the wire-protocol type name, so the replay
     * path can emit a valid AiStreamMessage JSON frame without a type-name
     * translation step — "text" would not parse as a streaming-text event on
     * the client.
     *
     * <p>The caller does not write the text when the client this session wrote
     * to is gone ({@code delegate.isClosed()}): the event is in the buffer,
     * which is how a reattached client receives it, and writing to the closed
     * session would only log a WARN per remaining chunk.</p>
     *
     * <p>A text sent after the run ended (a {@code @Prompt} that writes on
     * after its run was cancelled) is not recorded: the replay ends with the
     * terminal frame its clients were sent.</p>
     *
     * @return the captured event's place in the run, or {@code null} for an
     * empty text or a run that already ended
     */
    private RunEventReplayBuffer.Position captureText(String text) {
        if (text != null && !text.isEmpty()) {
            var event = buffer.captureIfOpen("streaming-text", text, numbering());
            return event != null ? new RunEventReplayBuffer.Position(buffer, event.sequence()) : null;
        }
        return null;
    }

    /**
     * Whether the run is over: its replay recorded its end. Not whether the
     * client this session wrote to is gone: a connection's loss closes the leaf
     * session, but the run it detached goes on for the reattach grace, into its
     * replay, and a producer that stops once its session reports closed (the
     * built-in client stops reading the model's stream, with no terminal frame)
     * would leave a reattached client a run that neither grows nor ends. The
     * run's end comes from its own terminal call or, for a client that never
     * comes back, from the cancel the grace runs (Correctness Invariant #2).
     */
    @Override
    public boolean isClosed() {
        return buffer.isTerminated();
    }

    // Terminal events go through end: the first one ends the run, so a run
    // that already timed out or completed does not record a second, and the
    // delegate is written one terminal frame, the one of the run's end.

    @Override
    public void complete() {
        end("complete", "", StreamingSession::complete);
    }

    @Override
    public void complete(String summary) {
        end("complete", summary != null ? summary : "", s -> s.complete(summary));
    }

    @Override
    public void error(Throwable t) {
        if (t instanceof RunCancelledException cancelled) {
            // The run was cut short: a reattached client gets the same
            // cancelled frame the live client got.
            end(RunCancelledException.FRAME_TYPE, cancelled.reason().wire(), s -> s.error(t));
        } else {
            end("error", t == null ? "error"
                    : t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(), s -> s.error(t));
        }
    }
}
