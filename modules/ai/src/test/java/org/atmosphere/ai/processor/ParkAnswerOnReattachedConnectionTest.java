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
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.ai.resume.RunEventReplayBuffer;
import org.atmosphere.ai.resume.RunReattachSupport;
import org.atmosphere.ai.resume.RunRegistries;
import org.atmosphere.cpr.AtmosphereResourceEventImpl;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * A connection that reattached by run id to a run parked on a question, and
 * then answers that question, follows the woken run once: the answer path's
 * reattach finds the connection already following the run and registers no
 * second forwarder, so each frame of the woken run reaches it once. A
 * connection that went away stops following the run, and the next one to
 * reattach follows it in its place.
 */
class ParkAnswerOnReattachedConnectionTest {

    private DurableEndpointHarness node;
    private AiEndpointHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        ParkTestSupport.ParkingEndpoint.reset();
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

    /** A response whose writer, where a reattach writes the run's frames, keeps them. */
    private static AtmosphereResponse recordingResponse(StringWriter into) throws IOException {
        var response = spy(AtmosphereResponseImpl.newInstance());
        doReturn(new PrintWriter(into)).when(response).getWriter();
        return response;
    }

    private static int occurrences(String text, String of) {
        return text.split(java.util.regex.Pattern.quote(of), -1).length - 1;
    }

    /** A page of alice's, reloaded: its new WebSocket reattaches by the run id, as the connect path does. */
    private AtmosphereResourceImpl reattached(String runId, String questionId, StringWriter into) throws Exception {
        var page = node.connection("alice", recordingResponse(into));
        page.getRequest().setAttribute(RunReattachSupport.RUN_ID_ATTRIBUTE, runId);
        RunReattachSupport.replayPendingRun(page, RunRegistries.of(node.config()));
        DurableEndpointHarness.awaitThat(() -> into.toString().contains("human-input-required")
                && into.toString().contains(questionId), "the reattached page is shown the question: " + into);
        return page;
    }

    private String parkedRun(AtmosphereResourceImpl alice) throws InterruptedException {
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        return runId;
    }

    @Test
    void aReattachedConnectionThatAnswersIsWrittenTheWokenRunOnce() throws Exception {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);
        var buffer = RunRegistries.of(node.config()).lookupReplayable(runId).orElseThrow().replayBuffer();

        var followed = new StringWriter();
        var reloaded = reattached(runId, id, followed);
        assertEquals(1, buffer.subscriberCount(), "the reattached page follows the parked run");

        // The followers of the run as each frame of the woken run is captured, this
        // sampler aside: what the answer registered, once its work is done.
        var followersWhileWoken = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        var sampler = buffer.subscribe(event -> {
            if (!RunEventReplayBuffer.isTerminal(event.type())) {
                followersWhileWoken.add(buffer.subscriberCount() - 1);
            }
        });
        assertTrue(sampler.live(), "the sampler listens to the parked run");

        // It answers on the same connection.
        assertTrue(handler.dispatchPrompt(reloaded, "/__approval/" + id + "/respond \"ship\""));

        node.awaitRunEnd(runId);
        assertFalse(followersWhileWoken.isEmpty(), "the woken run streamed while sampled");
        assertTrue(followersWhileWoken.stream().allMatch(n -> n == 1),
                "answering adds no second follower of the run on that connection: " + followersWhileWoken);
        DurableEndpointHarness.awaitThat(() -> followed.toString().contains("\"type\":\"complete\""),
                "the reattached page is written the run's end: " + followed);
        var written = followed.toString();
        assertEquals(1, occurrences(written, "\"data\":\"before \""), "the backlog once: " + written);
        assertEquals(1, occurrences(written, "ended Given"), "the woken run's text once: " + written);
        assertEquals(1, occurrences(written, "\"type\":\"complete\""), "the run's end once: " + written);
        assertEquals(0, buffer.subscriberCount(), "no follower outlives the run");
        assertFalse(buffer.follows(reloaded), "the connection's place goes with the run's end");
    }

    @Test
    void aConnectionThatWentAwayStopsFollowingAndTheNextOneFollowsTheWokenRunOnce() throws Exception {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 2"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);
        var buffer = RunRegistries.of(node.config()).lookupReplayable(runId).orElseThrow().replayBuffer();

        var gone = new StringWriter();
        var first = reattached(runId, id, gone);
        assertEquals(1, buffer.subscriberCount(), "the reattached page follows the parked run");
        var closed = mock(AtmosphereResourceEventImpl.class);
        when(closed.getResource()).thenReturn(first);
        when(closed.isClosedByClient()).thenReturn(true);
        first.notifyListeners(closed);
        assertEquals(0, buffer.subscriberCount(), "a connection that went away no longer follows the run");
        assertFalse(buffer.follows(first), "nor keeps its place");
        var writtenBeforeItLeft = gone.toString();

        var followed = new StringWriter();
        var second = reattached(runId, id, followed);
        assertTrue(handler.dispatchPrompt(second, "/__approval/" + id + "/respond \"ship\""));

        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> followed.toString().contains("\"type\":\"complete\""),
                "the page that answered is written the run's end: " + followed);
        var written = followed.toString();
        assertEquals(1, occurrences(written, "ended Given"), "the woken run's text once: " + written);
        assertEquals(1, occurrences(written, "\"type\":\"complete\""), "the run's end once: " + written);
        assertEquals(writtenBeforeItLeft, gone.toString(), "nothing is written to the page that went away");
        assertFalse(buffer.follows(second), "the connection's place goes with the run's end");
    }

    @Test
    void aReattachedConnectionWhoseWokenRunEndsBeforeItsAnswerReturnsIsWrittenTheRunOnce() throws Exception {
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 3"));
        var id = ParkTestSupport.questionShownTo(node, alice);
        var runId = parkedRun(alice);

        var followed = new StringWriter();
        var page = reattached(runId, id, followed);
        // The woken run streams its text and ends before the answer path goes on.
        handler.beforeFollowingWokenRun(woken -> {
            try {
                DurableEndpointHarness.awaitThat(() -> followed.toString().contains("\"type\":\"complete\""),
                        "the woken run ends first: " + followed);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });
        assertTrue(handler.dispatchPrompt(page, "/__approval/" + id + "/respond \"ship\""));

        node.awaitRunEnd(runId);
        var written = followed.toString();
        assertEquals(1, occurrences(written, "\"data\":\"before \""), "the backlog once: " + written);
        assertEquals(1, occurrences(written, "ended Given"), "the woken run's text once: " + written);
        assertEquals(1, occurrences(written, "\"type\":\"complete\""), "the run's end once: " + written);
    }
}
