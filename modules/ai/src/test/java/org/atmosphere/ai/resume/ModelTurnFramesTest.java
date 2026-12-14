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
import org.atmosphere.ai.StreamingSession;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The journal encoding of a model turn: every {@link AiEvent} type is either
 * recorded (and comes back equal) or named as never recorded, so a new event
 * type fails this test until it is mapped; a value that would not come back
 * equal leaves its turn unrecorded.
 */
class ModelTurnFramesTest {

    /** One instance of each recorded event type, its values plain JSON. */
    private static final List<AiEvent> SAMPLES = List.of(
            new AiEvent.TextDelta("hel"),
            new AiEvent.TextComplete("hello"),
            new AiEvent.ToolStart("get_time", Map.of("city", "Montreal", "days", 2)),
            new AiEvent.ToolResult("get_time", "3pm"),
            new AiEvent.ToolError("get_time", "boom"),
            new AiEvent.AgentStep("plan", "planning", Map.of("step", 1, "ok", true)),
            new AiEvent.StructuredField("city", "Montreal", "string"),
            new AiEvent.EntityStart("Answer", "{\"type\":\"object\"}"),
            new AiEvent.EntityComplete("Answer", Map.of("city", "Montreal")),
            new AiEvent.RoutingDecision("a", "b", "cheaper"),
            new AiEvent.Progress("halfway", 0.5),
            new AiEvent.Handoff("triage", "billing", "invoice"),
            new AiEvent.Complete("done", Map.of("tokens", 3)),
            new AiEvent.PlanUpdate(List.of(Map.of("title", "look up")), "answer", "conv", "agent"),
            new AiEvent.ReasoningDelta("thinking", false),
            new AiEvent.ReasoningComplete("sig"),
            new AiEvent.Citation("quote", 0, 5, List.of("https://example.org")));

    @Test
    void everyEventTypeIsRecordedOrNamedAsNeverRecorded() {
        var permitted = new HashSet<Class<?>>(List.of(AiEvent.class.getPermittedSubclasses()));
        var mapped = new HashSet<Class<?>>(ModelTurnFrames.recordedEventTypes());
        mapped.addAll(ModelTurnFrames.unrecordedEventTypes());
        assertEquals(permitted, mapped,
                "an AiEvent type the model-turn encoding does not map must be mapped before it ships");
        var both = new HashSet<Class<?>>(ModelTurnFrames.recordedEventTypes());
        both.retainAll(ModelTurnFrames.unrecordedEventTypes());
        assertTrue(both.isEmpty(), "a type is recorded or not, never both");
        assertEquals(Set.of(AiEvent.ApprovalRequired.class, AiEvent.HumanInputRequired.class, AiEvent.Error.class),
                ModelTurnFrames.unrecordedEventTypes());
    }

    @Test
    void eachRecordedEventTypeComesBackEqual() {
        var sampled = new HashSet<Class<?>>();
        for (var event : SAMPLES) {
            sampled.add(event.getClass());
            var frame = new ModelTurnFrames.Event(event);
            var turn = ModelTurnFrames.read(ModelTurnFrames.payload(
                    List.of(ModelTurnFrames.encode(frame)), Map.of()));
            assertEquals(List.of(frame), turn.frames(), event.eventType());
        }
        assertEquals(ModelTurnFrames.recordedEventTypes(), sampled, "every recorded type is sampled here");
    }

    @Test
    void neverRecordedEventTypesAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> ModelTurnFrames.encode(new ModelTurnFrames.Event(
                new AiEvent.ApprovalRequired("a1", "delete", Map.of(), "ok?", 60))));
        assertThrows(IllegalArgumentException.class, () -> ModelTurnFrames.encode(new ModelTurnFrames.Event(
                new AiEvent.HumanInputRequired("hin_0", "confirm", "Ship?", null, Map.of(), 60))));
        assertThrows(IllegalArgumentException.class, () -> ModelTurnFrames.encode(new ModelTurnFrames.Event(
                new AiEvent.Error("boom", "E1", false))));
    }

    @Test
    void aValueThatWouldNotComeBackEqualIsRefused() {
        record Weather(String city) {
        }
        assertThrows(IllegalArgumentException.class, () -> ModelTurnFrames.encode(
                new ModelTurnFrames.Metadata("weather", new Weather("Montreal"))));
        assertThrows(IllegalArgumentException.class, () -> ModelTurnFrames.encode(
                new ModelTurnFrames.Event(new AiEvent.ToolResult("weather", new Weather("Montreal")))));
        assertThrows(IllegalArgumentException.class, () -> ModelTurnFrames.encode(
                new ModelTurnFrames.Metadata("count", 5L)), "a long comes back an int");
    }

    @Test
    void aTurnReplaysTheCallsItsRuntimeMadeAndItsCursorAdvances() {
        var frames = List.<ModelTurnFrames.Frame>of(
                new ModelTurnFrames.Text("It is "),
                new ModelTurnFrames.Metadata("ai.model", "gpt"),
                new ModelTurnFrames.Confidence(AiConfidence.reported(0.75)),
                new ModelTurnFrames.ToolCallDelta("call-1", "{\"city\""),
                new ModelTurnFrames.Progress("looking"),
                new ModelTurnFrames.Event(new AiEvent.ToolStart("get_time", Map.of("city", "Montreal"))),
                new ModelTurnFrames.Text("3pm"),
                new ModelTurnFrames.Complete(true, "3pm in Montreal"));
        var encoded = frames.stream().map(ModelTurnFrames::encode).toList();
        var turn = ModelTurnFrames.read(ModelTurnFrames.payload(encoded, Map.of("TOOL_CALL\0get_time\0{}", 2)));
        assertEquals(frames, turn.frames());
        assertEquals(Map.of("TOOL_CALL\0get_time\0{}", 2), turn.advances());

        var calls = new ArrayList<String>();
        ModelTurnFrames.replay(turn, new CallLog(calls));
        assertEquals(List.of("send:It is ", "metadata:ai.model=gpt", "confidence:0.75",
                "delta:call-1={\"city\"", "progress:looking", "emit:tool-start", "send:3pm",
                "complete:3pm in Montreal"), calls);
    }

    @Test
    void theRecorderJoinsTextAndRefusesWhatCannotBeReplayed() {
        var recorder = new ModelTurnRecorder(new CallLog(new ArrayList<>()), 1024);
        recorder.send("It is ");
        recorder.send("3pm");
        recorder.complete();
        assertNull(recorder.unrecordableReason());
        assertEquals(List.of(new ModelTurnFrames.Text("It is 3pm"), new ModelTurnFrames.Complete(false, null)),
                ModelTurnFrames.read(ModelTurnFrames.payload(recorder.frames(), Map.of())).frames());

        var binary = new ModelTurnRecorder(new CallLog(new ArrayList<>()), 1024);
        binary.sendContent(new Content.Image(new byte[]{1, 2}, "image/png"));
        binary.complete();
        assertNotNull(binary.unrecordableReason(), "binary content is not recorded");
        assertTrue(binary.frames().isEmpty());

        var approval = new ModelTurnRecorder(new CallLog(new ArrayList<>()), 1024);
        approval.emit(new AiEvent.ApprovalRequired("a1", "delete", Map.of(), "ok?", 60));
        approval.complete();
        assertNotNull(approval.unrecordableReason(), "a turn that asked for an approval is not recorded");

        var question = new ModelTurnRecorder(new CallLog(new ArrayList<>()), 1024);
        question.emit(new AiEvent.HumanInputRequired("hin_0", "confirm", "Ship?", null, Map.of(), 60));
        question.complete();
        assertNotNull(question.unrecordableReason(), "a turn that asked a human is not recorded");

        var large = new ModelTurnRecorder(new CallLog(new ArrayList<>()), 1024);
        large.send("x".repeat(1025));
        large.complete();
        assertNotNull(large.unrecordableReason(), "a turn past its bound is not recorded");
        assertTrue(large.frames().isEmpty(), "and what it held is dropped");

        var unfinished = new ModelTurnRecorder(new CallLog(new ArrayList<>()), 1024);
        unfinished.send("It is");
        assertNotNull(unfinished.unrecordableReason(), "a turn that did not complete is not recorded");
    }

    @Test
    void theRecorderKeepsNoUsageFromACompleteEvent() {
        var calls = new ArrayList<String>();
        var recorder = new ModelTurnRecorder(new CallLog(calls), 1024);
        recorder.send("It is 3pm");
        recorder.emit(new AiEvent.Complete("It is 3pm", Map.of("input", 120, "output", 7)));

        assertNull(recorder.unrecordableReason());
        assertEquals(List.of(new ModelTurnFrames.Text("It is 3pm"),
                        new ModelTurnFrames.Event(new AiEvent.Complete("It is 3pm", Map.of()))),
                ModelTurnFrames.read(ModelTurnFrames.payload(recorder.frames(), Map.of())).frames(),
                "a replayed turn reports no usage");
        assertEquals(List.of("send:It is 3pm", "emit:complete{input=120, output=7}"), calls,
                "the live turn's client still receives its usage");
    }

    /** A session logging the calls made on it. */
    private record CallLog(List<String> calls) implements StreamingSession {
        @Override
        public String sessionId() {
            return "log";
        }

        @Override
        public void send(String text) {
            calls.add("send:" + text);
        }

        @Override
        public void sendMetadata(String key, Object value) {
            calls.add("metadata:" + key + "=" + value);
        }

        @Override
        public void confidence(AiConfidence confidence) {
            calls.add("confidence:" + confidence.aggregate().getAsDouble());
        }

        @Override
        public void toolCallDelta(String toolCallId, String argsChunk) {
            calls.add("delta:" + toolCallId + "=" + argsChunk);
        }

        @Override
        public void emit(AiEvent event) {
            calls.add("emit:" + event.eventType() + (event instanceof AiEvent.Complete c && !c.usage().isEmpty()
                    ? new java.util.TreeMap<>(c.usage()).toString() : ""));
        }

        @Override
        public void progress(String message) {
            calls.add("progress:" + message);
        }

        @Override
        public void complete() {
            calls.add("complete");
        }

        @Override
        public void complete(String summary) {
            calls.add("complete:" + summary);
        }

        @Override
        public void error(Throwable t) {
            calls.add("error");
        }

        @Override
        public boolean isClosed() {
            return false;
        }

        @Override
        public void sendContent(Content content) {
            calls.add("content");
        }
    }
}
