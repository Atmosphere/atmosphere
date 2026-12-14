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
import org.atmosphere.ai.StreamingSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The journal encoding of a {@link EffectKind#MODEL_TURN} record: the frames a
 * runtime wrote on its session during one model turn, in order, and how far the
 * turn moved the run's step cursors. Each frame is one {@link StreamingSession}
 * call, so a replay ({@link #replay}) makes the same calls on the session the
 * turn's decorators sit on.
 *
 * <p>A frame is recorded only when it decodes back to an equal frame: a value
 * that is not plain JSON (an object of another type in a metadata value, a tool
 * result or an event's data) would come back as a map and is refused
 * ({@link IllegalArgumentException}), which leaves its turn unrecorded. The
 * {@link AiEvent} types are mapped one by one ({@link #recordedEventTypes()});
 * {@link AiEvent.ApprovalRequired} and {@link AiEvent.Error} are never recorded,
 * and an event type this table does not know is refused.</p>
 *
 * @since 4.0
 */
public final class ModelTurnFrames {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    /** The recorded event types, by the name a frame carries. */
    private static final Map<String, Class<? extends AiEvent>> RECORDED = Map.ofEntries(
            Map.entry("text-delta", AiEvent.TextDelta.class),
            Map.entry("text-complete", AiEvent.TextComplete.class),
            Map.entry("tool-start", AiEvent.ToolStart.class),
            Map.entry("tool-result", AiEvent.ToolResult.class),
            Map.entry("tool-error", AiEvent.ToolError.class),
            Map.entry("agent-step", AiEvent.AgentStep.class),
            Map.entry("structured-field", AiEvent.StructuredField.class),
            Map.entry("entity-start", AiEvent.EntityStart.class),
            Map.entry("entity-complete", AiEvent.EntityComplete.class),
            Map.entry("routing-decision", AiEvent.RoutingDecision.class),
            Map.entry("progress", AiEvent.Progress.class),
            Map.entry("handoff", AiEvent.Handoff.class),
            Map.entry("complete", AiEvent.Complete.class),
            Map.entry("plan-update", AiEvent.PlanUpdate.class),
            Map.entry("reasoning-delta", AiEvent.ReasoningDelta.class),
            Map.entry("reasoning-complete", AiEvent.ReasoningComplete.class),
            Map.entry("citation", AiEvent.Citation.class));

    /**
     * The event types a turn is never recorded with: an approval request or a
     * question to a human parks the run on a human, and an error event fails
     * the turn.
     */
    private static final Set<Class<? extends AiEvent>> UNRECORDED = Set.of(
            AiEvent.ApprovalRequired.class, AiEvent.HumanInputRequired.class, AiEvent.Error.class);

    private static final Map<Class<? extends AiEvent>, String> NAMES;

    static {
        var names = new HashMap<Class<? extends AiEvent>, String>();
        RECORDED.forEach((name, type) -> names.put(type, name));
        NAMES = Map.copyOf(names);
    }

    private ModelTurnFrames() {
    }

    /** One call a runtime made on its session during a model turn. */
    public sealed interface Frame permits Text, Event, Metadata, Confidence, ToolCallDelta, Progress, Complete {
    }

    /** {@link StreamingSession#send(String)}, consecutive calls joined. */
    public record Text(String text) implements Frame {
    }

    /** {@link StreamingSession#emit(AiEvent)}. */
    public record Event(AiEvent event) implements Frame {
    }

    /** {@link StreamingSession#sendMetadata(String, Object)}. */
    public record Metadata(String key, Object value) implements Frame {
    }

    /** {@link StreamingSession#confidence(AiConfidence)}. */
    public record Confidence(AiConfidence confidence) implements Frame {
    }

    /** {@link StreamingSession#toolCallDelta(String, String)}. */
    public record ToolCallDelta(String toolCallId, String argsChunk) implements Frame {
    }

    /** {@link StreamingSession#progress(String)}. */
    public record Progress(String message) implements Frame {
    }

    /**
     * {@link StreamingSession#complete()}, or {@link StreamingSession#complete(String)}
     * when {@code withSummary}.
     */
    public record Complete(boolean withSummary, String summary) implements Frame {
    }

    /**
     * A recorded model turn.
     *
     * @param frames   the calls its runtime made, in order
     * @param advances how far the turn moved each of the run's step cursors
     *                 ({@link DurableRunContext#occurrencePositions()})
     */
    public record Turn(List<Frame> frames, Map<String, Integer> advances) {
        public Turn {
            frames = List.copyOf(frames);
            advances = Map.copyOf(advances);
        }
    }

    /** The event types a turn is recorded with. */
    public static Set<Class<? extends AiEvent>> recordedEventTypes() {
        return NAMES.keySet();
    }

    /** The event types that leave their turn unrecorded. */
    public static Set<Class<? extends AiEvent>> unrecordedEventTypes() {
        return UNRECORDED;
    }

    /**
     * Encode one frame.
     *
     * @return the frame's JSON
     * @throws IllegalArgumentException when the frame is not recorded: an
     *                                  event type that is not, or a value that
     *                                  does not decode back to an equal frame
     */
    public static String encode(Frame frame) {
        Objects.requireNonNull(frame, "frame");
        var node = MAPPER.createObjectNode();
        try {
            switch (frame) {
                case Text t -> node.put("f", "text").put("text", t.text());
                case Event e -> {
                    var name = NAMES.get(e.event().getClass());
                    if (name == null) {
                        throw new IllegalArgumentException("event type " + e.event().getClass().getSimpleName()
                                + " is not recorded");
                    }
                    node.put("f", "event").put("type", name);
                    node.set("event", MAPPER.valueToTree(e.event()));
                }
                case Metadata m -> {
                    node.put("f", "metadata").put("key", m.key());
                    node.set("value", MAPPER.valueToTree(m.value()));
                }
                case Confidence c -> {
                    node.put("f", "confidence");
                    node.set("confidence", MAPPER.valueToTree(c.confidence()));
                }
                case ToolCallDelta d -> node.put("f", "tool-call-delta").put("id", d.toolCallId())
                        .put("chunk", d.argsChunk());
                case Progress p -> node.put("f", "progress").put("message", p.message());
                case Complete c -> node.put("f", "complete").put("withSummary", c.withSummary())
                        .put("summary", c.summary());
            }
            var json = MAPPER.writeValueAsString(node);
            if (!(frame instanceof Text || frame instanceof ToolCallDelta || frame instanceof Progress
                    || frame instanceof Complete) && !frame.equals(decode(MAPPER.readTree(json)))) {
                throw new IllegalArgumentException("a " + frame.getClass().getSimpleName()
                        + " frame does not decode to the same value");
            }
            return json;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("a " + frame.getClass().getSimpleName()
                    + " frame cannot be recorded: " + e.getMessage(), e);
        }
    }

    /**
     * The payload of a turn: its encoded frames ({@link #encode}) and how far it
     * moved the run's step cursors.
     */
    public static String payload(List<String> encodedFrames, Map<String, Integer> advances) {
        var node = MAPPER.createObjectNode();
        node.put("v", 1);
        var frames = node.putArray("frames");
        for (var frame : encodedFrames) {
            frames.add(MAPPER.readTree(frame));
        }
        node.set("advances", MAPPER.valueToTree(advances));
        return MAPPER.writeValueAsString(node);
    }

    /**
     * Read a turn's payload.
     *
     * @throws IllegalArgumentException when it is not one this version reads
     */
    public static Turn read(String payload) {
        try {
            var root = MAPPER.readTree(payload);
            if (root.get("v") == null || root.get("v").asInt() != 1) {
                throw new IllegalArgumentException("unknown model-turn payload version");
            }
            var frames = new ArrayList<Frame>();
            for (var frame : root.get("frames")) {
                frames.add(decode(frame));
            }
            var advances = new HashMap<String, Integer>();
            var recorded = root.get("advances");
            if (recorded != null) {
                for (var entry : recorded.properties()) {
                    advances.put(entry.getKey(), entry.getValue().asInt());
                }
            }
            return new Turn(frames, advances);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("unreadable model-turn payload: " + e.getMessage(), e);
        }
    }

    /**
     * Make the recorded turn's calls on {@code target}, in order. Token usage is
     * not recorded, so a replay reports none and charges nothing.
     */
    public static void replay(Turn turn, StreamingSession target) {
        for (var frame : turn.frames()) {
            switch (frame) {
                case Text t -> target.send(t.text());
                case Event e -> target.emit(e.event());
                case Metadata m -> target.sendMetadata(m.key(), m.value());
                case Confidence c -> target.confidence(c.confidence());
                case ToolCallDelta d -> target.toolCallDelta(d.toolCallId(), d.argsChunk());
                case Progress p -> target.progress(p.message());
                case Complete c -> {
                    if (c.withSummary()) {
                        target.complete(c.summary());
                    } else {
                        target.complete();
                    }
                }
            }
        }
    }

    private static Frame decode(JsonNode node) {
        var kind = node.get("f").asString();
        return switch (kind) {
            case "text" -> new Text(string(node, "text"));
            case "event" -> {
                var type = RECORDED.get(node.get("type").asString());
                if (type == null) {
                    throw new IllegalArgumentException("unknown event type " + node.get("type"));
                }
                yield new Event(MAPPER.treeToValue(node.get("event"), type));
            }
            case "metadata" -> new Metadata(string(node, "key"), MAPPER.treeToValue(node.get("value"), Object.class));
            case "confidence" -> new Confidence(MAPPER.treeToValue(node.get("confidence"), AiConfidence.class));
            case "tool-call-delta" -> new ToolCallDelta(string(node, "id"), string(node, "chunk"));
            case "progress" -> new Progress(string(node, "message"));
            case "complete" -> new Complete(node.get("withSummary").asBoolean(), string(node, "summary"));
            default -> throw new IllegalArgumentException("unknown frame " + kind);
        };
    }

    private static String string(JsonNode node, String field) {
        var value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }
}
