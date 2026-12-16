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

import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.MessageFramingWriter;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.ai.resume.ResumePoint;
import org.atmosphere.ai.resume.RunReattachSupport;
import org.atmosphere.ai.resume.RunRegistries;
import org.atmosphere.cpr.AtmosphereResourceEventImpl;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.StringWriter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The owner answers a parked run's question on one connection, which follows
 * the woken run; that connection is lost in the middle of the wake, and the
 * owner's next connection reattaches with the resume point the first one
 * recorded. Every frame of the woken run, written under the run id, carries one
 * number whichever connection it is written to: the second connection is
 * written the rest of the run once, under numbers above its resume point, and
 * a client that drops a frame it holds by {@code (sessionId, seq)} shows the
 * whole reply once.
 */
class ParkWakeReconnectTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private DurableEndpointHarness node;
    private AiEndpointHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        ParkTestSupport.ParkingEndpoint.reset();
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.WAKE_IN_PARTS;
        node = new DurableEndpointHarness(new ParkTestSupport.LoggingJournal(), "node-a", Duration.ofMinutes(5),
                true, Map.of());
        ParkTestSupport.installTimers(node);
        handler = ParkTestSupport.deployParking(node, 30_000L);
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    /** One frame a connection was written: its session, its number, and the frame itself. */
    private record Frame(String sessionId, long seq, String type, String data) {
    }

    /** A response whose writer keeps each frame written to it on a line of its own. */
    private static AtmosphereResponse framingResponse(StringWriter into) throws IOException {
        var response = spy(AtmosphereResponseImpl.newInstance());
        doReturn(new MessageFramingWriter(into)).when(response).getWriter();
        return response;
    }

    /** The frames written into {@code out}, in order. */
    private static List<Frame> frames(StringWriter out) {
        var frames = new ArrayList<Frame>();
        for (var line : out.toString().split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            var node = JSON.readTree(line);
            var type = node.has("type") ? node.get("type").asString() : node.path("event").asString();
            var data = node.get("data") != null && node.get("data").isString() ? node.get("data").asString() : null;
            frames.add(new Frame(node.path("sessionId").asString(), node.path("seq").asLong(), type, data));
        }
        return frames;
    }

    /** The resume point a client that received {@code frames} records: the last {@code seq} of each session. */
    private static Map<String, Long> resumePoint(List<Frame> frames) {
        var point = new LinkedHashMap<String, Long>();
        for (var frame : frames) {
            point.merge(frame.sessionId(), frame.seq(), Math::max);
        }
        return point;
    }

    private String parkedRun(AtmosphereResourceImpl alice) throws InterruptedException {
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        return runId;
    }

    @Test
    void aReconnectInTheMiddleOfAWokenRunIsWrittenTheRestOnceAboveItsResumePoint() throws Exception {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);
        var buffer = RunRegistries.of(node.config()).lookupReplayable(runId).orElseThrow().replayBuffer();

        // The owner answers on a connection with no resume point: it follows the woken run.
        var firstOut = new StringWriter();
        var first = node.connection("alice", framingResponse(firstOut));
        assertTrue(handler.dispatchPrompt(first, "/__approval/" + id + "/respond \"ship\""));
        assertTrue(ParkTestSupport.ParkingEndpoint.firstPartSent.await(10, TimeUnit.SECONDS),
                "the woken run sends its first part");
        DurableEndpointHarness.awaitThat(() -> firstOut.toString().contains("part A "),
                "the answering connection is written the woken run's first part: " + firstOut);

        // Its connection is lost in the middle of the wake.
        var lost = mock(AtmosphereResourceEventImpl.class);
        when(lost.getResource()).thenReturn(first);
        when(lost.isCancelled()).thenReturn(true);
        first.notifyListeners(lost);
        assertFalse(buffer.follows(first), "a lost connection no longer follows the run");

        var seenFirst = frames(firstOut);
        var point = resumePoint(seenFirst);
        assertTrue(point.getOrDefault(runId, -1L) > 1,
                "the first connection was written the woken run's frames under the run id: " + seenFirst);

        // The owner's next connection reattaches with the resume point the first one recorded.
        var secondOut = new StringWriter();
        var second = node.connection("alice", framingResponse(secondOut));
        second.getRequest().header(ResumePoint.HEADER, point.entrySet().stream()
                .map(e -> e.getKey() + ":" + e.getValue()).collect(Collectors.joining(",")));
        second.getRequest().setAttribute(RunReattachSupport.RUN_ID_ATTRIBUTE, runId);
        RunReattachSupport.replayPendingRun(second, RunRegistries.of(node.config()));

        ParkTestSupport.ParkingEndpoint.wakeHold.countDown();
        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> secondOut.toString().contains("\"type\":\"complete\""),
                "the reconnected connection is written the run's end: " + secondOut);

        var seenSecond = frames(secondOut);
        for (var frame : seenSecond) {
            var held = point.get(frame.sessionId());
            assertTrue(held == null || frame.seq() > held,
                    "nothing at or below the resume point is written again: " + frame + " of " + seenSecond);
        }
        var texts = seenSecond.stream().filter(f -> "streaming-text".equals(f.type())).map(Frame::data).toList();
        assertEquals(List.of("part B ", "part C"), texts, "the rest of the woken run, once: " + seenSecond);
        assertEquals(1, seenSecond.stream().filter(f -> "complete".equals(f.type())).count(),
                "the run's end once: " + seenSecond);

        // A client dropping the frames it holds by (sessionId, seq) shows the whole reply once.
        var held = new HashMap<String, Long>();
        var shown = new StringBuilder();
        var ends = 0;
        var all = new ArrayList<>(seenFirst);
        all.addAll(seenSecond);
        for (var frame : all) {
            if (frame.seq() <= held.getOrDefault(frame.sessionId(), -1L)) {
                continue;
            }
            held.put(frame.sessionId(), frame.seq());
            if ("streaming-text".equals(frame.type())) {
                shown.append(frame.data());
            } else if ("complete".equals(frame.type())) {
                ends++;
            }
        }
        assertEquals("before part A part B part C", shown.toString(), "first: " + seenFirst
                + ", second: " + seenSecond);
        assertEquals(1, ends, "the run ends once");
    }
}
