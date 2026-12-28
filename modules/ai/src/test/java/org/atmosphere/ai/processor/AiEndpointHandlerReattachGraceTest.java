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

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiCapability;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiInterceptor;
import org.atmosphere.ai.ExecutionHandle;
import org.atmosphere.ai.InMemoryConversationMemory;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.resume.MessageFramingWriter;
import org.atmosphere.ai.resume.RunDisconnectGrace;
import org.atmosphere.ai.resume.RunReattachSupport;
import org.atmosphere.ai.resume.RunRegistry;
import org.atmosphere.ai.resume.RunRegistries;
import org.atmosphere.ai.resume.RunRegistryHolder;
import org.atmosphere.config.managed.AnnotatedLifecycle;
import org.atmosphere.container.BlockingIOCometSupport;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.AsynchronousProcessor;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEventImpl;
import org.atmosphere.cpr.AtmosphereResourceEventListener;
import org.atmosphere.cpr.AtmosphereResourceFactory;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.BroadcastFilter;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.DefaultBroadcaster;
import org.atmosphere.cpr.DefaultBroadcasterFactory;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.cpr.RawMessage;
import org.atmosphere.interceptor.OnDisconnectInterceptor;
import org.atmosphere.util.ExecutorsFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

import java.io.StringWriter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A client whose connection is lost — a dropped network, a reload — comes back
 * with the run id to pick its answer up. The disconnect used to cancel the model
 * call at once, so the client reattached to a run that had already been cut
 * short. A lost connection now leaves the run going for the reattach grace: a
 * reattach within it gets the rest of the answer through {@code complete}, and
 * a grace that expires cancels the call and ends the run with the
 * {@code cancelled} frame.
 */
// Constructs a real AtmosphereResourceImpl via the deprecated 6-arg
// constructor — the same harness AiEndpointHandlerReattachCancelledRunTest uses.
@SuppressWarnings("deprecation")
class AiEndpointHandlerReattachGraceTest {

    private static final String GRACE_PROPERTY = "atmosphere.ai.reattach.grace";

    static final AtomicReference<String> RUN_ID = new AtomicReference<>();

    private AtmosphereConfig config;
    private DefaultBroadcasterFactory factory;
    private Broadcaster room;
    private AiEndpointHandler handler;

    @BeforeEach
    void setUp() {
        RunRegistryHolder.reset();
        RUN_ID.set(null);
        config = new AtmosphereFramework().getAtmosphereConfig();
        factory = new DefaultBroadcasterFactory();
        factory.configure(DefaultBroadcaster.class, "NEVER", config);
        config.framework().setBroadcasterFactory(factory);
        room = factory.get(DefaultBroadcaster.class, "/ai/grace");
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(GRACE_PROPERTY);
        if (handler != null) {
            handler.destroy();
        }
        RunRegistryHolder.reset();
        room.destroy();
        factory.destroy();
        ExecutorsFactory.reset(config);
    }

    @Test
    void aReattachWithinTheGraceGetsTheRestOfTheRunThroughComplete() throws Exception {
        System.setProperty(GRACE_PROPERTY, "2s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        // The connection is lost mid-answer.
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        assertTrue(RunDisconnectGrace.isDetached(RUN_ID.get()),
                "a lost connection detaches the run for the grace");
        assertEquals(1, runtime.cancelled.getCount(),
                "a lost connection must not cancel the model call before the grace expires");

        var out = new StringWriter();
        RunReattachSupport.replayPendingRun(reattachingResource(RUN_ID.get(), out), RunRegistries.of(config));
        runtime.finish();
        awaitRunEnd();
        // Past the grace: a rescinded cancel must not fire late.
        assertFalse(runtime.cancelled.await(2_500, TimeUnit.MILLISECONDS),
                "the reattach rescinds the pending cancel; it must not fire after the grace");

        var frames = out.toString().strip().split("\n");
        assertEquals(3, frames.length, "the backlog, the rest of the run, then complete: " + out);
        assertTrue(frames[0].contains("\"data\":\"partial \""), frames[0]);
        assertTrue(frames[1].contains("\"type\":\"streaming-text\"") && frames[1].contains("\"data\":\"rest\""),
                "the run kept going and the reattached client gets what it streamed after: " + frames[1]);
        assertTrue(frames[2].contains("\"type\":\"complete\""),
                "the run reattached within the grace completes: " + frames[2]);
    }

    @Test
    void anExpiredGraceCancelsTheRunWithACancelledFrameAndReleasesIt() throws Exception {
        System.setProperty(GRACE_PROPERTY, "1s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        assertTrue(RunDisconnectGrace.isDetached(RUN_ID.get()));
        assertEquals(1, runtime.cancelled.getCount(), "the model call keeps going during the grace");
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "the model call is cancelled when the grace expires");
        awaitRunEnd();
        assertTrue(RunRegistries.of(config).lookup(RUN_ID.get()).isEmpty(),
                "the run is released from the live registry once its cancel ended it");

        var out = new StringWriter();
        RunReattachSupport.replayPendingRun(reattachingResource(RUN_ID.get(), out), RunRegistries.of(config));
        var frames = out.toString().strip().split("\n");
        assertEquals(2, frames.length, "the streamed token, then one terminal frame: " + out);
        assertTrue(frames[1].contains("\"type\":\"cancelled\"") && frames[1].contains("\"data\":\"disconnect\""),
                "a run the expired grace cut short ends with the cancelled frame: " + frames[1]);
    }

    @Test
    void aDisconnectBeforeTheModelCallPublishesItsHandleCancelsItAtTheGraceExpiry() throws Exception {
        System.setProperty(GRACE_PROPERTY, "200ms");
        var runtime = new HeldRuntime();
        runtime.holdBeforeReturning = new CountDownLatch(1);
        var original = startRun(runtime);

        // The runtime is still inside executeWithHandle: no cancel handle yet.
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        Thread.sleep(500);
        runtime.holdBeforeReturning.countDown();

        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "a grace that expired before the handle was published cancels the call once it is");
        awaitRunEnd();
        var events = RunRegistries.of(config).lookupReplayable(RUN_ID.get()).orElseThrow().replayableEvents();
        assertEquals("cancelled", events.get(events.size() - 1).type(), events.toString());
    }

    /**
     * A long-polling client that leaves for good frees its replay position in
     * every run kept, so the runs' bounds count the clients present; one that
     * only lost its connection may poll again under its tracking id and keeps
     * it, so it is not handed again what it already received.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLongPollingClientLeavingForGoodFreesItsRunPositionsAndALostOneKeepsThem(boolean lost) throws Exception {
        System.setProperty(GRACE_PROPERTY, "30s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime, "long-polling");
        var other = RunRegistries.of(config).register("agent", "anonymous", "someone",
                new ExecutionHandle.Settable(() -> { }));
        other.replayBuffer().capture("streaming-text", "a");
        assertEquals(1, other.replayBuffer().claimNew(original.uuid()).size());

        handler.onStateChange(lost ? new AtmosphereResourceEventImpl(original, true, false)
                : new AtmosphereResourceEventImpl(original, false, false, true, null));

        assertEquals(lost ? 0 : 1, other.replayBuffer().claimNew(original.uuid()).size(),
                lost ? "a client that lost its connection keeps its replay position"
                        : "a client gone for good is forgotten by every run");
        runtime.finish();
    }

    /**
     * Only a long-polling client's polls and replies record replay positions in
     * runs: the departure for good of a WebSocket client walked every run kept
     * for positions it never held.
     */
    @ParameterizedTest
    @ValueSource(strings = {"websocket", "long-polling"})
    void onlyALongPollingClientLeavingForGoodWalksTheRuns(String transport) throws Exception {
        System.setProperty(GRACE_PROPERTY, "30s");
        var registry = spy(new RunRegistry());
        RunRegistryHolder.install(registry);
        var runtime = new HeldRuntime();
        var original = startRun(runtime, transport);

        handler.onStateChange(new AtmosphereResourceEventImpl(original, false, false, true, null)
                .webSocketCloseCode(1000));

        verify(registry, times("long-polling".equals(transport) ? 1 : 0)).forgetConsumer(original.uuid());
        runtime.finish();
    }

    @Test
    void aZeroGraceCancelsALostConnectionAtOnce() throws Exception {
        System.setProperty(GRACE_PROPERTY, "0");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "a disabled grace cancels the model call on the disconnect");
    }

    @Test
    void aClientThatSendsTheCloseMessageLeftAndIsCancelledAtOnce() throws Exception {
        System.setProperty(GRACE_PROPERTY, "30s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        // Atmosphere's close message (an HTTP transport's explicit close).
        handler.onStateChange(new AtmosphereResourceEventImpl(original, false, false, true, null));
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "a client that closed on purpose is not waited for");
    }

    /**
     * SSE, long-polling and streaming tell the server a reload with the close
     * message atmosphere.js sends as a beacon on {@code pagehide}, marked
     * {@code X-Atmosphere-Close-Reason: going-away}. Driven through the real
     * {@link OnDisconnectInterceptor}: the reload is given the grace a WebSocket
     * closed with 1001 gets, where the unmarked close message cancelled at once.
     */
    @ParameterizedTest
    @ValueSource(strings = {"sse", "long-polling", "streaming"})
    void aCloseMessageSentAsThePageGoesAwayIsGivenTheGrace(String transport) throws Exception {
        System.setProperty(GRACE_PROPERTY, "30s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime, transport);

        sendCloseMessage(original, transport, HeaderConfig.CLOSE_REASON_GOING_AWAY);

        assertTrue(original.getAtmosphereResourceEvent().isClosedByClient());
        assertTrue(RunDisconnectGrace.isDetached(RUN_ID.get()),
                "a " + transport + " page going away detaches the run for the grace");
        assertEquals(1, runtime.cancelled.getCount(), "a reload must find the run still going");
        handler.destroy();
        handler = null;
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "destroy cancels detached runs instead of leaving them to a stopped timer");
    }

    /** {@code subscription.close()} sends the close message without a reason: a leave. */
    @ParameterizedTest
    @ValueSource(strings = {"sse", "long-polling", "streaming"})
    void anExplicitCloseMessageThroughTheInterceptorIsCancelledAtOnce(String transport) throws Exception {
        System.setProperty(GRACE_PROPERTY, "30s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime, transport);

        sendCloseMessage(original, transport, null);

        assertFalse(RunDisconnectGrace.isDetached(RUN_ID.get()), "a client that left is not waited for");
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "a " + transport + " client that closed on purpose is cancelled at once");
    }

    @Test
    void aWebSocketClosedNormallyLeftAndIsCancelledAtOnce() throws Exception {
        System.setProperty(GRACE_PROPERTY, "30s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        // atmosphere.js closes with 1000 'Client disconnect' on an explicit disconnect.
        handler.onStateChange(new AtmosphereResourceEventImpl(original, false, false, true, null)
                .webSocketCloseCode(1000));
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "a WebSocket the client closed with 1000 is a leave, cancelled at once");
    }

    @Test
    void aWebSocketClosedGoingAwayIsGivenTheGrace() throws Exception {
        System.setProperty(GRACE_PROPERTY, "30s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        // A browser reloading or leaving the page closes with 1001 and no reason.
        handler.onStateChange(new AtmosphereResourceEventImpl(original, false, false, true, null)
                .webSocketCloseCode(1001));
        assertTrue(RunDisconnectGrace.isDetached(RUN_ID.get()));
        assertEquals(1, runtime.cancelled.getCount(), "a reload must find the run still going");
        // The endpoint going away cancels a run still waiting out its grace.
        handler.destroy();
        handler = null;
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "destroy cancels detached runs instead of leaving them to a stopped timer");
    }

    @Test
    void aReattachedClientThatLeavesCancelsTheRunOnceNobodyElseListens() throws Exception {
        System.setProperty(GRACE_PROPERTY, "30s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));

        var first = new AtomicReference<AtmosphereResourceEventListener>();
        var second = new AtomicReference<AtmosphereResourceEventListener>();
        RunReattachSupport.replayPendingRun(
                reattachingResource(RUN_ID.get(), new StringWriter(), first), RunRegistries.of(config));
        RunReattachSupport.replayPendingRun(
                reattachingResource(RUN_ID.get(), new StringWriter(), second), RunRegistries.of(config));
        assertFalse(RunDisconnectGrace.isDetached(RUN_ID.get()), "the reattach rescinds the pending cancel");

        // One of two reattached clients leaves: the other still listens.
        first.get().onDisconnect(closeEvent(false, 1000));
        assertEquals(1, runtime.cancelled.getCount(), "a run another client listens to keeps going");

        // The last one leaves on purpose: nobody is coming back for the run.
        second.get().onDisconnect(closeEvent(false, 1000));
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "a reattached client that leaves on purpose cancels the run");
    }

    @Test
    void aReattachedClientThatLosesItsConnectionDetachesTheRunAgain() throws Exception {
        System.setProperty(GRACE_PROPERTY, "30s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));

        var listener = new AtomicReference<AtmosphereResourceEventListener>();
        RunReattachSupport.replayPendingRun(
                reattachingResource(RUN_ID.get(), new StringWriter(), listener), RunRegistries.of(config));
        assertFalse(RunDisconnectGrace.isDetached(RUN_ID.get()));

        listener.get().onDisconnect(closeEvent(true, -1));
        assertTrue(RunDisconnectGrace.isDetached(RUN_ID.get()),
                "the reattached client's lost connection starts a new grace");
        assertEquals(1, runtime.cancelled.getCount());
    }

    /**
     * A blip: the client reconnects and reattaches before the server notices the
     * original connection is gone (an idle timeout, a failed write). The late
     * disconnect must not start a grace whose expiry cancels the run under the
     * client watching it.
     */
    @Test
    void aLateDisconnectOfTheOriginalConnectionLeavesARunAReattachedClientWatches() throws Exception {
        System.setProperty(GRACE_PROPERTY, "300ms");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        var out = new StringWriter();
        RunReattachSupport.replayPendingRun(reattachingResource(RUN_ID.get(), out), RunRegistries.of(config));
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        assertFalse(RunDisconnectGrace.isDetached(RUN_ID.get()),
                "a run a reattached client listens to is not waiting for anyone to come back");
        assertFalse(runtime.cancelled.await(1_500, TimeUnit.MILLISECONDS),
                "a run a reattached client is listening to must not be cancelled by the grace");

        runtime.finish();
        awaitRunEnd();
        var frames = out.toString().strip().split("\n");
        assertTrue(frames[frames.length - 1].contains("\"type\":\"complete\""),
                "the reattached client gets the run through complete: " + out);
    }

    /** The client watching it leaves after the late disconnect: nobody is left, so it is cancelled. */
    @Test
    void theWatchingClientLeavingAfterALateDisconnectCancelsTheRun() throws Exception {
        System.setProperty(GRACE_PROPERTY, "30s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        var listener = new AtomicReference<AtmosphereResourceEventListener>();
        RunReattachSupport.replayPendingRun(
                reattachingResource(RUN_ID.get(), new StringWriter(), listener), RunRegistries.of(config));
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        assertEquals(1, runtime.cancelled.getCount());

        listener.get().onDisconnect(closeEvent(false, 1000));
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "the run's last client left on purpose: the run is cancelled");
    }

    /** The same, when the watching client loses its connection in turn: the run is detached for the grace. */
    @Test
    void theWatchingClientLosingItsConnectionAfterALateDisconnectDetachesTheRun() throws Exception {
        System.setProperty(GRACE_PROPERTY, "500ms");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        var listener = new AtomicReference<AtmosphereResourceEventListener>();
        RunReattachSupport.replayPendingRun(
                reattachingResource(RUN_ID.get(), new StringWriter(), listener), RunRegistries.of(config));
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));

        listener.get().onDisconnect(closeEvent(true, -1));
        assertTrue(RunDisconnectGrace.isDetached(RUN_ID.get()),
                "the run's last client lost its connection: the run waits out the grace");
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "nobody came back within the grace: the run is cancelled");
    }

    /**
     * atmosphere.js reconnects under the tracking id it already holds. The
     * connection state the lost connection's run deferred releasing belongs to
     * the reconnected connection by the time the run ends, and is kept.
     */
    @Test
    void aReconnectUnderTheSameTrackingIdKeepsTheConversationTheRunRecorded() throws Exception {
        System.setProperty(GRACE_PROPERTY, "5s");
        var memory = new InMemoryConversationMemory();
        var runtime = new HeldRuntime();
        var original = startRun(runtime, memory);
        var uuid = original.uuid();
        var runId = RUN_ID.get();

        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        var out = new StringWriter();
        var back = reconnect(uuid, runId, out);
        assertFalse(RunDisconnectGrace.isDetached(runId), "the reconnect reattached to the run");

        runtime.finish();
        awaitRunEndCallbacks();
        assertTrue(out.toString().contains("\"type\":\"complete\""), out.toString());
        var history = memory.getHistory(uuid);
        assertTrue(history.stream().anyMatch(m -> "user".equals(m.role()) && "explain".equals(m.content())),
                "the conversation of a client back under its tracking id survives the run's end: " + history);
        assertTrue(history.stream().anyMatch(m -> "assistant".equals(m.role())),
                "the turn the run recorded is kept: " + history);

        // The connection that came back owns the state now: its own departure releases it.
        handler.onStateChange(leaving(back));
        assertEquals(List.of(), memory.getHistory(uuid),
                "the reconnected connection leaving releases the conversation");
    }

    /** With nobody back under the tracking id, the state is released once the run ends. */
    @Test
    void theConversationOfAConnectionThatDoesNotComeBackIsReleasedWhenItsRunEnds() throws Exception {
        System.setProperty(GRACE_PROPERTY, "5s");
        var memory = new InMemoryConversationMemory();
        var runtime = new HeldRuntime();
        var original = startRun(runtime, memory);
        var uuid = original.uuid();
        var runId = RUN_ID.get();

        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        RunReattachSupport.replayPendingRun(reattachingResource(runId, new StringWriter()), RunRegistries.of(config));
        runtime.finish();
        awaitRunEndCallbacks();
        assertEquals(List.of(), memory.getHistory(uuid),
                "a connection nobody came back on is released after its run recorded its turn");
    }

    /**
     * The client reconnects under its tracking id before the server notices the
     * original connection is gone, the usual order over WebSocket. The late loss
     * of the original connection is the departure of a connection the reconnected
     * one replaced: it must not release the conversation the live connection
     * carries on.
     */
    @Test
    void aLateNoticedLossAfterASameIdReconnectKeepsTheLiveConnectionsConversation() throws Exception {
        System.setProperty(GRACE_PROPERTY, "5s");
        var memory = new InMemoryConversationMemory();
        var runtime = new HeldRuntime();
        var original = startRun(runtime, memory);
        var uuid = original.uuid();

        var out = new StringWriter();
        var back = reconnect(uuid, RUN_ID.get(), out);
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        runtime.finish();
        awaitRunEndCallbacks();

        assertTrue(out.toString().contains("\"type\":\"complete\""), out.toString());
        var history = memory.getHistory(uuid);
        assertTrue(history.stream().anyMatch(m -> "user".equals(m.role()) && "explain".equals(m.content())),
                "the live same-id connection must keep its conversation: " + history);
        assertTrue(history.stream().anyMatch(m -> "assistant".equals(m.role())),
                "the turn the run recorded is kept: " + history);

        // The live connection leaving is what releases it.
        handler.onStateChange(leaving(back));
        assertEquals(List.of(), memory.getHistory(uuid),
                "the reconnected connection leaving releases the conversation");
    }

    /**
     * The same order, with a client that came back without the run id: nothing
     * reattached, and the run keeps answering the connection live under its id.
     * The late loss of the replaced connection must not start a grace that
     * cancels it; the live connection leaving does.
     */
    @Test
    void aLateNoticedLossAfterASameIdReconnectLeavesTheRunsOfTheLiveConnectionGoing() throws Exception {
        System.setProperty(GRACE_PROPERTY, "300ms");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        var back = reconnect(original.uuid(), null, new StringWriter());
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        assertFalse(RunDisconnectGrace.isDetached(RUN_ID.get()),
                "the loss of a replaced connection must not detach the live connection's run");
        assertFalse(runtime.cancelled.await(1_500, TimeUnit.MILLISECONDS),
                "the loss of a replaced connection must not cancel the live connection's run");

        handler.onStateChange(leaving(back));
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "the live connection leaving on purpose cancels its run");
    }

    /**
     * The loss of the original connection is noticed while the reconnect under
     * its tracking id is still being set up: suspended already, looking for a run
     * to reattach. The reconnect is the live connection by then, and the late
     * loss of the one it replaced must neither detach nor cancel its run.
     */
    @ParameterizedTest
    @ValueSource(strings = {"WEBSOCKET", "SSE", "LONG_POLLING", "STREAMING"})
    void aLossNoticedWhileTheSameIdReconnectIsSetUpLeavesTheRunsOfTheLiveConnectionGoing(String transport)
            throws Exception {
        System.setProperty(GRACE_PROPERTY, "300ms");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        var noticed = new AtomicBoolean();
        var back = reconnect(original.uuid(), AtmosphereResource.TRANSPORT.valueOf(transport), inv -> {
            if (!noticed.getAndSet(true)) {
                handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
            }
            return null;
        }, new StringWriter());
        assertTrue(noticed.get(), "the loss must be noticed while the reconnect is set up");
        assertFalse(RunDisconnectGrace.isDetached(RUN_ID.get()),
                "the loss of a replaced connection must not detach the live connection's run");
        assertFalse(runtime.cancelled.await(1_500, TimeUnit.MILLISECONDS),
                "the loss of a replaced connection must not cancel the live connection's run");

        handler.onStateChange(leaving(back));
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "the live connection leaving on purpose cancels its run");
    }

    /**
     * The run a lost connection's state waited for ends while the reconnect under
     * its tracking id is still being set up: the reconnect owns that state by
     * then, and the run's end must not release the conversation it carries on.
     */
    @Test
    void aDetachedRunEndingWhileTheSameIdReconnectIsSetUpKeepsTheConversation() throws Exception {
        System.setProperty(GRACE_PROPERTY, "5s");
        var memory = new InMemoryConversationMemory();
        var runtime = new HeldRuntime();
        var original = startRun(runtime, memory);
        var uuid = original.uuid();
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));

        var ended = new AtomicBoolean();
        var back = reconnect(uuid, AtmosphereResource.TRANSPORT.WEBSOCKET, inv -> {
            if (!ended.getAndSet(true)) {
                runtime.finish();
                awaitRunEndCallbacks();
            }
            return null;
        }, new StringWriter());
        assertTrue(ended.get(), "the run must end while the reconnect is set up");
        var history = memory.getHistory(uuid);
        assertTrue(history.stream().anyMatch(m -> "user".equals(m.role()) && "explain".equals(m.content())),
                "the conversation of a client back under its tracking id survives the run's end: " + history);

        handler.onStateChange(leaving(back));
        assertEquals(List.of(), memory.getHistory(uuid),
                "the reconnected connection leaving releases the conversation");
    }

    /**
     * The reconnect asks its own question, then the server notices the original
     * connection is gone: the answer streaming to the live connection goes on
     * through {@code complete}, over every transport.
     */
    @ParameterizedTest
    @ValueSource(strings = {"WEBSOCKET", "SSE", "LONG_POLLING", "STREAMING"})
    void aLateNoticedLossLeavesTheAnswerTheSameIdReconnectAskedForStreaming(String transport) throws Exception {
        System.setProperty(GRACE_PROPERTY, "300ms");
        var frames = captureFrames();
        var runtime = new HeldRuntime();
        newHandler(runtime, null);
        var original = connect(transport.toLowerCase());

        var back = reconnect(original.uuid(), AtmosphereResource.TRANSPORT.valueOf(transport),
                inv -> null, new StringWriter());
        assertTrue(handler.dispatchPrompt(back, "explain"), "the reconnect's prompt is dispatched");
        assertTrue(runtime.streaming.await(10, TimeUnit.SECONDS), "the model call must be in flight");
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        assertFalse(runtime.cancelled.await(1_500, TimeUnit.MILLISECONDS),
                "the loss of a replaced connection must not cancel the reconnect's own run");

        runtime.finish();
        awaitRunEnd();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (frames.stream().noneMatch(f -> f.contains("\"type\":\"complete\"")) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        var partial = indexOf(frames, "\"data\":\"partial \"");
        var rest = indexOf(frames, "\"data\":\"rest\"");
        var complete = indexOf(frames, "\"type\":\"complete\"");
        assertTrue(partial >= 0 && partial < rest && rest < complete,
                "the reconnect gets its whole answer through complete over " + transport + ": " + frames);
        assertEquals(-1, indexOf(frames, "\"type\":\"cancelled\""), frames.toString());
    }

    /**
     * A WebSocket, SSE, long-polling or streaming connection whose suspend
     * times out ends without a departure reaching the handler: it stops being
     * tracked as the live
     * connection of its tracking id all the same, or every client that times
     * out and never comes back would stay pinned for good.
     */
    @ParameterizedTest
    @ValueSource(strings = {"websocket", "sse", "long-polling", "streaming"})
    void aConnectionWhoseSuspendTimesOutStopsBeingTracked(String transport) throws Exception {
        newHandler(new HeldRuntime(), null);
        var connection = connect(transport);
        assertSame(connection, handler.liveConnection(connection.uuid()).orElse(null),
                "the suspended connection is tracked under its tracking id");

        assertTrue(new BlockingIOCometSupport(config).completeLifecycle(connection, false));
        assertTrue(connection.isCancelled(), "the timed-out connection is gone");
        assertTrue(handler.liveConnection(connection.uuid()).isEmpty(),
                "a " + transport + " connection that timed out must not stay tracked");
    }

    /** The timeout of a connection replaced under its tracking id leaves the live one tracked. */
    @ParameterizedTest
    @ValueSource(strings = {"websocket", "sse", "long-polling", "streaming"})
    void theTimeoutOfAReplacedConnectionLeavesTheLiveOneTracked(String transport) throws Exception {
        newHandler(new HeldRuntime(), null);
        var original = connect(transport);
        var back = reconnect(original.uuid(),
                AtmosphereResource.TRANSPORT.valueOf(transport.toUpperCase(Locale.ROOT).replace('-', '_')),
                inv -> null, new StringWriter());

        assertTrue(new BlockingIOCometSupport(config).completeLifecycle(original, false));
        assertSame(back, handler.liveConnection(original.uuid()).orElse(null),
                "the connection live under the tracking id stays tracked");
    }

    /**
     * Suspending a connection closes one of its tracking id still subscribed to
     * the broadcaster, a poll the client gave up on among them, so that
     * departure may land inside the suspend: the connection being suspended is
     * already the live one, and the departure leaves its runs going.
     */
    @ParameterizedTest
    @ValueSource(strings = {"WEBSOCKET", "SSE", "LONG_POLLING", "STREAMING"})
    void aLossNoticedInsideTheSuspendOfTheSameIdReconnectLeavesTheRunsGoing(String transport) throws Exception {
        System.setProperty(GRACE_PROPERTY, "300ms");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        var noticed = new AtomicBoolean();
        var back = reconnect(original.uuid(), AtmosphereResource.TRANSPORT.valueOf(transport), inv -> null, inv -> {
            noticed.set(true);
            handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
            return inv.getMock();
        }, new StringWriter());
        assertTrue(noticed.get(), "the loss must be noticed inside the reconnect's suspend");
        assertFalse(RunDisconnectGrace.isDetached(RUN_ID.get()),
                "the loss of a replaced connection must not detach the live connection's run");
        assertFalse(runtime.cancelled.await(1_500, TimeUnit.MILLISECONDS),
                "the loss of a replaced connection must not cancel the live connection's run");

        handler.onStateChange(leaving(back));
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "the live connection leaving on purpose cancels its run");
    }

    /**
     * A poll ends once a broadcast is written to it, with no departure reaching
     * the handler: it stops being tracked as the live connection of its
     * tracking id all the same, or every long-polling client would stay pinned.
     */
    @Test
    void aPollResumedByABroadcastStopsBeingTracked() throws Exception {
        newHandler(new HeldRuntime(), null);
        var poll = connect("long-polling");
        assertSame(poll, handler.liveConnection(poll.uuid()).orElse(null),
                "the suspended poll is tracked under its tracking id");

        poll.getBroadcaster().broadcast("reply").get(10, TimeUnit.SECONDS);
        assertFalse(poll.isSuspended(), "the broadcast resumed the poll");
        assertTrue(handler.liveConnection(poll.uuid()).isEmpty(),
                "a poll resumed by its reply must not stay tracked");
    }

    /**
     * A long-polling client reattaches with a reply of the backlog and no live
     * subscription: nothing would detach the run again if it never polled
     * again. Each such poll restarts the grace instead of rescinding it.
     */
    @Test
    void aLongPollingReattachRestartsTheGraceInsteadOfRescindingIt() throws Exception {
        System.setProperty(GRACE_PROPERTY, "1s");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);

        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));
        Thread.sleep(400);
        var out = new StringWriter();
        var reattachedAt = System.nanoTime();
        RunReattachSupport.replayPendingRun(longPollingReattach(RUN_ID.get(), out), RunRegistries.of(config));
        assertTrue(out.toString().contains("\"data\":\"partial \""), "the poll gets the backlog: " + out);
        assertTrue(RunDisconnectGrace.isDetached(RUN_ID.get()),
                "a long-polling reattach leaves nothing to detach the run again, so it stays detached");
        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "a long-polling client that never polls again does not keep the run going");
        assertTrue(runtime.cancelledAt - reattachedAt >= TimeUnit.MILLISECONDS.toNanos(900),
                "the poll restarted the grace: the run was cancelled "
                        + TimeUnit.NANOSECONDS.toMillis(runtime.cancelledAt - reattachedAt)
                        + " ms after it");
    }

    /**
     * A long-polling poll with nothing new waits for the run's next event,
     * listening to it, which stands a grace expiring meanwhile down. When the
     * poll ends with nobody else listening, the run is detached again: a client
     * that stops polling must not keep its run going.
     */
    @Test
    void aLongPollingPollThatWaitedOutTheGraceDetachesTheRunAgainWhenItEnds() throws Exception {
        System.setProperty(GRACE_PROPERTY, "300ms");
        var runtime = new HeldRuntime();
        var original = startRun(runtime);
        handler.onStateChange(new AtmosphereResourceEventImpl(original, true, false));

        RunReattachSupport.replayPendingRun(longPollingReattach(RUN_ID.get(), new StringWriter()),
                RunRegistries.of(config));
        var listener = new AtomicReference<AtmosphereResourceEventListener>();
        var waiting = reattachingResource(RUN_ID.get(), new StringWriter(), listener);
        when(waiting.transport()).thenReturn(AtmosphereResource.TRANSPORT.LONG_POLLING);
        when(waiting.isSuspended()).thenReturn(true);
        assertEquals(0, RunReattachSupport.replayPendingRun(waiting, RunRegistries.of(config)),
                "nothing new: the poll waits");
        assertFalse(runtime.cancelled.await(900, TimeUnit.MILLISECONDS),
                "a poll waiting for the run's next event listens to it: its grace stands down");

        // The poll ends (its suspend timeout) and the client never polls again.
        when(waiting.isSuspended()).thenReturn(false);
        listener.get().onResume(null);

        assertTrue(runtime.cancelled.await(10, TimeUnit.SECONDS),
                "with nobody listening, the run waits out the grace again and is cancelled");
    }

    /**
     * A tracking id belongs to the identity that connected under it for as
     * long as its conversation is kept, not only while its connection is open:
     * the run of a lost connection keeps the conversation going, and a
     * connection of another identity under the id would carry it on. The id is
     * free again once that state is released.
     */
    @Test
    void theIdOfALostConnectionStaysItsOwnersWhileItsRunKeepsTheConversation() throws Exception {
        System.setProperty(GRACE_PROPERTY, "5s");
        var memory = new InMemoryConversationMemory();
        var runtime = new HeldRuntime();
        newHandler(runtime, memory);
        var alice = connectionOf("alice", java.util.UUID.randomUUID().toString());
        handler.onRequest(alice);
        assertTrue(alice.isSuspended(), "Alice's connection is suspended");
        var uuid = alice.uuid();
        handler.dispatchPrompt(alice, "explain");
        assertTrue(runtime.streaming.await(10, TimeUnit.SECONDS), "the model call must be in flight");

        handler.onStateChange(new AtmosphereResourceEventImpl(alice, true, false));
        // The run goes on for the reattach grace, and records its turn in the
        // conversation kept under the id: the id is still Alice's.
        assertEquals("alice", handler.trackingIdOwner(uuid), "the id of the lost connection is still Alice's");
        assertEquals(AiEndpointHandler.Admission.REFUSED, handler.admitConnection(connectionOf("bob", uuid)),
                "Bob must not get a connection under the id while Alice's conversation is kept");
        assertEquals(AiEndpointHandler.Admission.REFUSED, handler.admitConnection(connectionOf(null, uuid)),
                "nor must a connection nobody authenticated");
        assertEquals(AiEndpointHandler.Admission.HOLDING, handler.admitConnection(connectionOf("alice", uuid)),
                "Alice may come back under her id");
        handler.admissionSettled(uuid);

        runtime.finish();
        awaitRunEndCallbacks();
        assertEquals(List.of(), memory.getHistory(uuid), "the run ended: the conversation is released");
        assertEquals(null, handler.trackingIdOwner(uuid), "and the id with it");
        assertEquals(AiEndpointHandler.Admission.HOLDING, handler.admitConnection(connectionOf("bob", uuid)),
                "an id that holds nothing any more is free for another identity");
    }

    /**
     * A client reconnects under its id while the departure of the connection it
     * replaces is still to be handled. The reconnection is tracked as live only
     * once it is set up: the departure handled in between must not free the id,
     * or another identity takes it from under the connection being opened.
     */
    @Test
    void theDepartureOfTheConnectionAReconnectReplacesDoesNotFreeTheId() throws Exception {
        newHandler(new HeldRuntime(), new InMemoryConversationMemory());
        var alice = connectionOf("alice", java.util.UUID.randomUUID().toString());
        handler.onRequest(alice);
        assertTrue(alice.isSuspended(), "Alice's connection is suspended");
        var uuid = alice.uuid();

        assertEquals(AiEndpointHandler.Admission.HOLDING, handler.admitConnection(connectionOf("alice", uuid)),
                "Alice's reconnection is admitted");
        handler.onStateChange(leaving(alice));

        assertEquals("alice", handler.trackingIdOwner(uuid),
                "the id stays Alice's while her reconnection is being opened");
        assertEquals(AiEndpointHandler.Admission.REFUSED, handler.admitConnection(connectionOf("bob", uuid)),
                "Bob must not take the id from under it");
    }

    /** A connection nobody authenticated holds no id: any client that names it carries it on, as without authentication. */
    @Test
    void aConnectionNobodyAuthenticatedHoldsNoId() throws Exception {
        newHandler(new HeldRuntime(), null);
        var uuid = java.util.UUID.randomUUID().toString();

        assertEquals(AiEndpointHandler.Admission.UNCLAIMED, handler.admitConnection(connectionOf(null, uuid)));
        assertEquals(null, handler.trackingIdOwner(uuid), "nobody holds the id");
        assertEquals(AiEndpointHandler.Admission.UNCLAIMED, handler.admitConnection(connectionOf(null, uuid)),
                "another anonymous connection under it is admitted");
        assertEquals(AiEndpointHandler.Admission.HOLDING, handler.admitConnection(connectionOf("alice", uuid)),
                "and a client that signed in keeps the id it had, which is its own from then on");
        assertEquals(AiEndpointHandler.Admission.REFUSED, handler.admitConnection(connectionOf(null, uuid)));
    }

    /**
     * A client that stops without a departure (its suspend timed out and it
     * never came back) releases nothing. Its id stays its own while it may
     * still return, then expires: what it left is released and the id is free
     * for another identity, instead of being held, with its conversation,
     * until the application stops.
     */
    @Test
    void theIdOfAClientThatStoppedWithoutADepartureExpiresWithItsConversation() throws Exception {
        var memory = new InMemoryConversationMemory();
        newHandler(new HeldRuntime(), memory);
        var alice = connectionOf("alice", java.util.UUID.randomUUID().toString());
        handler.onRequest(alice);
        assertTrue(alice.isSuspended(), "Alice's connection is suspended");
        var uuid = alice.uuid();
        memory.addMessage(uuid, org.atmosphere.ai.llm.ChatMessage.user("Alice's question"));

        assertTrue(new BlockingIOCometSupport(config).completeLifecycle(alice, false));
        assertTrue(handler.liveConnection(uuid).isEmpty(), "the timed-out connection is gone");
        assertEquals("alice", handler.trackingIdOwner(uuid), "no departure: the id is still Alice's");
        assertEquals(AiEndpointHandler.Admission.REFUSED, handler.admitConnection(connectionOf("bob", uuid)),
                "Bob must not get the id while Alice may still come back");
        assertEquals(1, memory.getHistory(uuid).size(), "and her conversation is kept for her");

        handler.trackingIdIdle(java.time.Duration.ZERO);
        assertEquals(AiEndpointHandler.Admission.HOLDING, handler.admitConnection(connectionOf("bob", uuid)),
                "an id idle for long enough is free for another identity");
        assertEquals("bob", handler.trackingIdOwner(uuid));
        assertEquals(List.of(), memory.getHistory(uuid), "Alice's conversation was released first, not handed to Bob");
    }

    /**
     * What an expiring id held is released before the id changes hands. When
     * that release fails the id stays its owner's, with the conversation that
     * could not be cleared, instead of going to the other identity over it.
     */
    @Test
    void anIdWhoseConversationCannotBeReleasedStaysItsOwners() throws Exception {
        var failing = new java.util.concurrent.atomic.AtomicBoolean();
        var memory = new InMemoryConversationMemory() {
            @Override
            public void clear(String conversationId) {
                if (failing.get()) {
                    throw new IllegalStateException("the store is down");
                }
                super.clear(conversationId);
            }
        };
        newHandler(new HeldRuntime(), memory);
        var alice = connectionOf("alice", java.util.UUID.randomUUID().toString());
        handler.onRequest(alice);
        var uuid = alice.uuid();
        memory.addMessage(uuid, org.atmosphere.ai.llm.ChatMessage.user("Alice's question"));
        assertTrue(new BlockingIOCometSupport(config).completeLifecycle(alice, false));
        handler.trackingIdIdle(java.time.Duration.ZERO);

        failing.set(true);
        assertEquals(AiEndpointHandler.Admission.REFUSED, handler.admitConnection(connectionOf("bob", uuid)),
                "Bob must not get the id over a conversation that was not released");
        assertEquals("alice", handler.trackingIdOwner(uuid));
        assertEquals(1, memory.getHistory(uuid).size());

        failing.set(false);
        assertEquals(AiEndpointHandler.Admission.HOLDING, handler.admitConnection(connectionOf("bob", uuid)),
                "once it can be released the id is free");
        assertEquals(List.of(), memory.getHistory(uuid));
    }

    /**
     * An id its client left without a departure expires at a pass of the
     * sweeper, with nobody asking for the id: its conversation is not kept
     * until another connection happens to need room.
     */
    @Test
    void anIdleIdExpiresAtAPassOfTheSweeper() throws Exception {
        var memory = new InMemoryConversationMemory();
        newHandler(new HeldRuntime(), memory);
        var alice = connectionOf("alice", java.util.UUID.randomUUID().toString());
        handler.onRequest(alice);
        var uuid = alice.uuid();
        memory.addMessage(uuid, org.atmosphere.ai.llm.ChatMessage.user("Alice's question"));
        assertTrue(new BlockingIOCometSupport(config).completeLifecycle(alice, false));

        sweeperPass();
        Thread.sleep(200);
        assertEquals("alice", handler.trackingIdOwner(uuid), "not idle for long enough: the id is still Alice's");
        assertEquals(1, memory.getHistory(uuid).size());

        handler.trackingIdIdle(java.time.Duration.ZERO);
        sweeperPass();
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (handler.trackingIdOwner(uuid) != null && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(null, handler.trackingIdOwner(uuid), "the idle id expired with nobody asking for it");
        assertEquals(List.of(), memory.getHistory(uuid), "and its conversation was released");
    }

    /**
     * An id does not expire while a run started under it goes on: its client
     * may be watching the run from a connection under another id.
     */
    @Test
    void anIdleIdWithARunGoingOnDoesNotExpire() throws Exception {
        RUN_ID.set(null);
        var runtime = new HeldRuntime();
        newHandler(runtime, new InMemoryConversationMemory());
        var alice = connectionOf("alice", java.util.UUID.randomUUID().toString());
        handler.onRequest(alice);
        var uuid = alice.uuid();
        assertTrue(handler.dispatchPrompt(alice, "explain"));
        assertTrue(runtime.streaming.await(10, TimeUnit.SECONDS), "the model call must be in flight");
        assertTrue(new BlockingIOCometSupport(config).completeLifecycle(alice, false));
        RunReattachSupport.replayPendingRun(reattachingResource(RUN_ID.get(), new StringWriter()),
                RunRegistries.of(config));
        handler.trackingIdIdle(java.time.Duration.ZERO);

        sweeperPass();
        assertFalse(runtime.cancelled.await(500, TimeUnit.MILLISECONDS), "the run being watched goes on");
        assertEquals("alice", handler.trackingIdOwner(uuid));

        runtime.finish();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (handler.trackingIdOwner(uuid) != null && System.nanoTime() < deadline) {
            sweeperPass();
            Thread.sleep(20);
        }
        assertEquals(null, handler.trackingIdOwner(uuid), "the id expires once the run ended");
    }

    /**
     * An id nobody owns stays its endpoint's while a run started under it goes
     * on, though its client has no connection: another endpoint's connection
     * under it would end the run by leaving.
     */
    @Test
    void anIdNobodyOwnsIsNotReleasedWhileARunStartedUnderItGoesOn() throws Exception {
        var runtime = new HeldRuntime();
        newHandler(runtime, new InMemoryConversationMemory());
        var other = otherEndpoint();
        try {
            var anonymous = connectionOf(null, java.util.UUID.randomUUID().toString());
            handler.onRequest(anonymous);
            assertTrue(handler.dispatchPrompt(anonymous, "explain"));
            assertTrue(runtime.streaming.await(10, TimeUnit.SECONDS), "the model call must be in flight");
            assertTrue(new BlockingIOCometSupport(config).completeLifecycle(anonymous, false));
            var application = ApplicationEndpoints.of(config).orElseThrow();

            application.releaseUnused(handler, 0);
            assertTrue(application.heldByAnother(anonymous.uuid(), other), "the run goes on under the id");

            runtime.finish();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (application.heldByAnother(anonymous.uuid(), other) && System.nanoTime() < deadline) {
                application.releaseUnused(handler, 0);
                Thread.sleep(20);
            }
            assertFalse(application.heldByAnother(anonymous.uuid(), other), "it is free once the run ended");
        } finally {
            other.destroy();
        }
    }

    /**
     * At the bound, a connection makes room by expiring a few idle ids itself
     * and leaves the others to the sweeper: one connection does not release,
     * on its own thread, what a full map of idle ids held.
     */
    @Test
    void aConnectionAtTheBoundExpiresAFewIdleIdsAndLeavesTheRestToTheSweeper() throws Exception {
        var releasedOn = new java.util.concurrent.ConcurrentLinkedQueue<Thread>();
        var releasing = new CountDownLatch(1);
        var interceptor = new AiInterceptor() {
            @Override
            public void onDisconnect(String userId, String conversationId,
                                     List<org.atmosphere.ai.llm.ChatMessage> history) {
                releasedOn.add(Thread.currentThread());
                if (Thread.currentThread() != connectingThread) {
                    // The sweep waits here: what the connecting thread did is counted first.
                    try {
                        releasing.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        handler = new AiEndpointHandler(new HeldEndpoint(),
                HeldEndpoint.class.getDeclaredMethod("onPrompt", String.class, StreamingSession.class),
                30_000L, "", "/ai/grace", new HeldRuntime(), List.<AiInterceptor>of(interceptor),
                new InMemoryConversationMemory(), AnnotatedLifecycle.scan(HeldEndpoint.class));
        var bound = 3 * AiEndpointHandler.PRUNE_BATCH;
        handler.maxTrackingIdOwners(bound);
        for (var i = 0; i < bound; i++) {
            var gone = connectionOf("user-" + i, java.util.UUID.randomUUID().toString());
            handler.onRequest(gone);
            assertTrue(new BlockingIOCometSupport(config).completeLifecycle(gone, false));
        }
        handler.trackingIdIdle(java.time.Duration.ZERO);

        connectingThread = Thread.currentThread();
        var arriving = connectionOf("alice", java.util.UUID.randomUUID().toString());
        try {
            assertEquals(AiEndpointHandler.Admission.HOLDING, handler.admitConnection(arriving));
            assertEquals(AiEndpointHandler.PRUNE_BATCH,
                    releasedOn.stream().filter(thread -> thread == connectingThread).count(),
                    "the connecting thread expires a few ids, not the whole map");
        } finally {
            releasing.countDown();
        }
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (releasedOn.size() < bound && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(bound, releasedOn.size(), "the sweeper expires the others");
        assertEquals(AiEndpointHandler.PRUNE_BATCH,
                releasedOn.stream().filter(thread -> thread == connectingThread).count());
    }

    private volatile Thread connectingThread;

    /** At the bound with no idle id, an identified connection under a new id is refused, not left without an owner. */
    @Test
    void aConnectionAtTheBoundWithNoIdleIdIsRefused() throws Exception {
        newHandler(new HeldRuntime(), new InMemoryConversationMemory());
        handler.maxTrackingIdOwners(2);
        for (var i = 0; i < 2; i++) {
            handler.onRequest(connectionOf("user-" + i, java.util.UUID.randomUUID().toString()));
        }

        var arriving = connectionOf("alice", java.util.UUID.randomUUID().toString());
        assertEquals(AiEndpointHandler.Admission.FULL, handler.admitConnection(arriving));
        assertEquals(null, handler.trackingIdOwner(arriving.uuid()));
        // The ids in use are untouched, and their own connections still come back.
        var anonymous = connectionOf(null, java.util.UUID.randomUUID().toString());
        assertEquals(AiEndpointHandler.Admission.UNCLAIMED, handler.admitConnection(anonymous));
    }

    /** An endpoint's task on the sweeper is its own to remove: none is left once it is destroyed. */
    @Test
    void aDestroyedEndpointLeavesNoTaskOnTheSweeper() throws Exception {
        var tasks = org.atmosphere.ai.StreamingSessionSweeper.class.getDeclaredField("TASKS");
        tasks.setAccessible(true);
        var before = ((java.util.Collection<?>) tasks.get(null)).size();
        newHandler(new HeldRuntime(), new InMemoryConversationMemory());
        assertEquals(before + 1, ((java.util.Collection<?>) tasks.get(null)).size());

        handler.destroy();
        assertEquals(before, ((java.util.Collection<?>) tasks.get(null)).size());
    }

    /** One pass of the AI module's sweeper, as its timer runs it. */
    private static void sweeperPass() throws Exception {
        var sweep = org.atmosphere.ai.StreamingSessionSweeper.class.getDeclaredMethod("sweep");
        sweep.setAccessible(true);
        sweep.invoke(null);
    }

    /**
     * A release that failed is not tried again by every connection that names
     * the id: the id is its owner's for another idle period first.
     */
    @Test
    void aFailedReleaseIsTriedAgainAfterAnotherIdlePeriod() throws Exception {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var memory = new InMemoryConversationMemory() {
            @Override
            public void clear(String conversationId) {
                attempts.incrementAndGet();
                throw new IllegalStateException("the store is down");
            }
        };
        var departed = new CopyOnWriteArrayList<String>();
        var interceptor = new AiInterceptor() {
            @Override
            public void onDisconnect(String userId, String conversationId,
                                     List<org.atmosphere.ai.llm.ChatMessage> history) {
                departed.add(String.valueOf(userId));
            }
        };
        handler = new AiEndpointHandler(new HeldEndpoint(),
                HeldEndpoint.class.getDeclaredMethod("onPrompt", String.class, StreamingSession.class),
                30_000L, "", "/ai/grace", new HeldRuntime(), List.<AiInterceptor>of(interceptor),
                memory, AnnotatedLifecycle.scan(HeldEndpoint.class));
        var alice = connectionOf("alice", java.util.UUID.randomUUID().toString());
        handler.onRequest(alice);
        var uuid = alice.uuid();
        memory.addMessage(uuid, org.atmosphere.ai.llm.ChatMessage.user("Alice's question"));
        AiEndpointHandler.rememberRunOwner(uuid, "alice");
        assertTrue(new BlockingIOCometSupport(config).completeLifecycle(alice, false));
        var idle = java.time.Duration.ofSeconds(2);
        handler.trackingIdIdle(idle);
        Thread.sleep(idle.toMillis() + 200);

        assertEquals(AiEndpointHandler.Admission.REFUSED, handler.admitConnection(connectionOf("bob", uuid)));
        assertEquals(1, attempts.get(), "the idle id's release was tried");
        assertEquals(AiEndpointHandler.Admission.REFUSED, handler.admitConnection(connectionOf("bob", uuid)));
        assertEquals(AiEndpointHandler.Admission.REFUSED, handler.admitConnection(connectionOf("carol", uuid)));
        assertEquals(1, attempts.get(), "and not again by the connections that follow");

        Thread.sleep(idle.toMillis() + 200);
        assertEquals(AiEndpointHandler.Admission.REFUSED, handler.admitConnection(connectionOf("bob", uuid)));
        assertEquals(2, attempts.get(), "it is tried again once the id was idle for another period");
        assertEquals(List.of("alice"), departed, "the interceptors are told once of a departure");
        assertEquals("alice", handler.trackingIdOwner(uuid));
    }

    /**
     * While what an expiring id held is being released, no connection is
     * admitted under it, its owner's included: the release would take the
     * conversation and the runs of the connection being opened.
     */
    @Test
    void noConnectionIsAdmittedUnderAnIdWhileWhatItHeldIsReleased() throws Exception {
        var duringRelease = new java.util.concurrent.atomic.AtomicReference<AiEndpointHandler.Admission>();
        var uuid = java.util.UUID.randomUUID().toString();
        var memory = new InMemoryConversationMemory() {
            @Override
            public void clear(String conversationId) {
                if (duringRelease.get() == null) {
                    duringRelease.set(handler.admitConnection(connectionOf("alice", uuid)));
                }
                super.clear(conversationId);
            }
        };
        newHandler(new HeldRuntime(), memory);
        var alice = connectionOf("alice", uuid);
        handler.onRequest(alice);
        memory.addMessage(uuid, org.atmosphere.ai.llm.ChatMessage.user("Alice's question"));
        assertTrue(new BlockingIOCometSupport(config).completeLifecycle(alice, false));
        handler.trackingIdIdle(java.time.Duration.ZERO);

        assertEquals(AiEndpointHandler.Admission.HOLDING, handler.admitConnection(connectionOf("bob", uuid)));

        assertEquals(AiEndpointHandler.Admission.EXPIRING, duringRelease.get(),
                "Alice's reconnection must wait for the release under way to end");
        assertEquals("bob", handler.trackingIdOwner(uuid));
    }

    /** An id does not expire under a connection of its owner, however long that connection has been open. */
    @Test
    void anIdDoesNotExpireUnderALiveConnectionOfItsOwner() throws Exception {
        var memory = new InMemoryConversationMemory();
        newHandler(new HeldRuntime(), memory);
        var alice = connectionOf("alice", java.util.UUID.randomUUID().toString());
        handler.onRequest(alice);
        var uuid = alice.uuid();
        memory.addMessage(uuid, org.atmosphere.ai.llm.ChatMessage.user("Alice's question"));

        handler.trackingIdIdle(java.time.Duration.ZERO);
        assertEquals(AiEndpointHandler.Admission.REFUSED, handler.admitConnection(connectionOf("bob", uuid)),
                "Alice is connected: her id is not idle");
        assertEquals("alice", handler.trackingIdOwner(uuid));
        assertEquals(1, memory.getHistory(uuid).size(), "her conversation is untouched");
    }

    /**
     * With no connection suspended under an id (a long-polling client between
     * two polls) a close message naming it is itself the departing resource.
     * One of another identity must release nothing of the id's owner; the
     * owner's own ends the conversation as before.
     */
    @Test
    void aCloseMessageOfAnotherIdentityReleasesNothingOfAnIdWithNoConnection() throws Exception {
        var memory = new InMemoryConversationMemory();
        newHandler(new HeldRuntime(), memory);
        var alice = connectionOf("alice", java.util.UUID.randomUUID().toString());
        handler.onRequest(alice);
        var uuid = alice.uuid();
        memory.addMessage(uuid, org.atmosphere.ai.llm.ChatMessage.user("Alice's question"));
        // Her poll ended without a departure: nothing is suspended under the id.
        assertTrue(new BlockingIOCometSupport(config).completeLifecycle(alice, false));

        handler.onStateChange(leaving(closeMessageOf("bob", uuid)));
        assertEquals("alice", handler.trackingIdOwner(uuid), "Bob's close message must not free Alice's id");
        assertEquals(1, memory.getHistory(uuid).size(), "nor clear her conversation");
        handler.onStateChange(leaving(closeMessageOf(null, uuid)));
        assertEquals("alice", handler.trackingIdOwner(uuid), "nor must one nobody authenticated");
        assertEquals(1, memory.getHistory(uuid).size());

        handler.onStateChange(leaving(closeMessageOf("alice", uuid)));
        assertEquals(null, handler.trackingIdOwner(uuid), "Alice's own close message ends her conversation");
        assertEquals(List.of(), memory.getHistory(uuid));
    }

    /**
     * What a departure releases is keyed by the tracking id alone. A close
     * message sent to another AI endpoint of the application, which holds
     * nothing under the id, must release nothing of the endpoint that is
     * using it, whoever sent it and whether or not the id has an owner.
     */
    @Test
    void aCloseMessageSentToAnotherEndpointReleasesNothingOfAnIdInUseHere() throws Exception {
        var memory = new InMemoryConversationMemory();
        newHandler(new HeldRuntime(), memory);
        var other = new AiEndpointHandler(new HeldEndpoint(),
                HeldEndpoint.class.getDeclaredMethod("onPrompt", String.class, StreamingSession.class),
                30_000L, "", "/ai/other", new HeldRuntime(), List.<AiInterceptor>of(),
                memory, AnnotatedLifecycle.scan(HeldEndpoint.class));
        try {
            // Alice long-polls here and is between two polls: nothing is suspended under her id.
            var alice = connectionOf("alice", java.util.UUID.randomUUID().toString());
            handler.onRequest(alice);
            memory.addMessage(alice.uuid(), org.atmosphere.ai.llm.ChatMessage.user("Alice's question"));
            assertTrue(new BlockingIOCometSupport(config).completeLifecycle(alice, false));
            // Somebody nobody authenticated is connected here.
            var anonymous = connectionOf(null, java.util.UUID.randomUUID().toString());
            handler.onRequest(anonymous);
            memory.addMessage(anonymous.uuid(), org.atmosphere.ai.llm.ChatMessage.user("a question"));

            for (var sender : java.util.Arrays.asList("bob", null, "alice")) {
                other.onStateChange(leaving(closeMessageOf(sender, alice.uuid())));
                other.onStateChange(leaving(closeMessageOf(sender, anonymous.uuid())));
                assertEquals("alice", handler.trackingIdOwner(alice.uuid()), "sent by " + sender);
                assertEquals(1, memory.getHistory(alice.uuid()).size(), "sent by " + sender);
                assertEquals(1, memory.getHistory(anonymous.uuid()).size(), "sent by " + sender);
            }

            // Nor may anybody connect to the other endpoint under those ids, and
            // so end, by leaving, what this endpoint keeps under them.
            for (var sender : java.util.Arrays.asList("bob", null, "alice")) {
                for (var id : List.of(alice.uuid(), anonymous.uuid())) {
                    var request = new AtmosphereRequestImpl.Builder().method("GET").pathInfo("/ai/other")
                            .headers(new HashMap<>(Map.of(HeaderConfig.X_ATMOSPHERE_TRANSPORT, "websocket",
                                    HeaderConfig.X_ATMOSPHERE_TRACKING_ID, id)))
                            .build();
                    if (sender != null) {
                        java.security.Principal principal = () -> sender;
                        request.setAttribute(org.atmosphere.cpr.FrameworkConfig.AUTH_PRINCIPAL, principal);
                    }
                    var connecting = new AtmosphereResourceImpl(config, room, request,
                            AtmosphereResponseImpl.newInstance(), mock(BlockingIOCometSupport.class), other);
                    assertEquals(AiEndpointHandler.Admission.REFUSED, other.admitConnection(connecting),
                            "a connection of " + sender + " to another endpoint");
                    other.onRequest(connecting);
                    assertFalse(connecting.isSuspended(), "is not opened");
                }
            }
            assertEquals("alice", handler.trackingIdOwner(alice.uuid()));
            assertEquals(1, memory.getHistory(alice.uuid()).size());
            assertEquals(1, memory.getHistory(anonymous.uuid()).size());

            // Once this endpoint keeps nothing under an id, it is free for the other one.
            handler.onStateChange(leaving(anonymous));
            assertEquals(List.of(), memory.getHistory(anonymous.uuid()));
            var after = new AtmosphereRequestImpl.Builder().method("GET").pathInfo("/ai/other")
                    .headers(new HashMap<>(Map.of(HeaderConfig.X_ATMOSPHERE_TRANSPORT, "websocket",
                            HeaderConfig.X_ATMOSPHERE_TRACKING_ID, anonymous.uuid())))
                    .build();
            assertEquals(AiEndpointHandler.Admission.UNCLAIMED, other.admitConnection(
                    new AtmosphereResourceImpl(config, room, after, AtmosphereResponseImpl.newInstance(),
                            mock(BlockingIOCometSupport.class), other)));

            // An id no endpoint is using is released as before.
            var unused = java.util.UUID.randomUUID().toString();
            memory.addMessage(unused, org.atmosphere.ai.llm.ChatMessage.user("left over"));
            other.onStateChange(leaving(closeMessageOf(null, unused)));
            assertEquals(List.of(), memory.getHistory(unused));
        } finally {
            other.destroy();
        }
    }

    /**
     * The connection a reconnect replaces leaves while the new one is being
     * admitted: the id stays this endpoint's for the new connection.
     */
    @Test
    void aReconnectBeingAdmittedKeepsTheIdWhenTheConnectionItReplacesLeaves() throws Exception {
        newHandler(new HeldRuntime(), new InMemoryConversationMemory());
        var other = otherEndpoint();
        try {
            var uuid = java.util.UUID.randomUUID().toString();
            var first = connectionOf(null, uuid);
            handler.onRequest(first);

            assertEquals(AiEndpointHandler.Admission.UNCLAIMED, handler.admitConnection(connectionOf(null, uuid)));
            handler.onStateChange(leaving(first));

            assertEquals(AiEndpointHandler.Admission.REFUSED, other.admitConnection(connectionOf(null, uuid)));
        } finally {
            other.destroy();
        }
    }

    /** A long-polling client that sends its close message between two polls leaves its id free. */
    @Test
    void aLongPollingClientThatLeftBetweenTwoPollsFreesItsId() throws Exception {
        newHandler(new HeldRuntime(), new InMemoryConversationMemory());
        var other = otherEndpoint();
        try {
            var poll = connect("long-polling");
            assertTrue(new BlockingIOCometSupport(config).completeLifecycle(poll, false));
            assertEquals(AiEndpointHandler.Admission.REFUSED,
                    other.admitConnection(connectionOf(null, poll.uuid())), "between two polls it is in use");

            handler.onStateChange(leaving(closeMessageOf(null, poll.uuid())));

            assertEquals(AiEndpointHandler.Admission.UNCLAIMED,
                    other.admitConnection(connectionOf(null, poll.uuid())));
        } finally {
            other.destroy();
        }
    }

    /**
     * What the room's cache keeps under a tracking id is that of the last
     * connection opened there under it: written to the next one of the same
     * identity, nobody's included, and dropped for one of another.
     */
    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(value = {
            "alice, alice, true", "alice, bob, false", "alice, NOBODY, false",
            "NOBODY, NOBODY, true", "NOBODY, alice, false"}, nullValues = "NOBODY")
    void theRoomsCacheIsReplayedToTheSameIdentityOnly(String before, String after, boolean replayed)
            throws Exception {
        var cache = new org.atmosphere.cache.UUIDBroadcasterCache();
        cache.configure(config);
        room.getBroadcasterConfig().setBroadcasterCache(cache);
        newHandler(new HeldRuntime(), null);
        var id = java.util.UUID.randomUUID().toString();
        var first = connectionOf(before, id);
        handler.onRequest(first);
        assertTrue(first.isSuspended(), "the first connection is suspended");
        room.removeAtmosphereResource(first);
        handler.onStateChange(leaving(first));
        // As for a member whose connection was lost.
        cache.cacheCandidate(room.getID(), id);
        cache.addToCache(room.getID(), org.atmosphere.cpr.BroadcasterCache.NULL,
                new org.atmosphere.cache.BroadcastMessage("missed"));
        assertEquals(1, cache.messages().get(id).size(), "the cache keeps the frame under the id");

        var written = new CopyOnWriteArrayList<Object>();
        var second = connectionOf(after, id);
        room.addBroadcasterListener(new org.atmosphere.cpr.BroadcasterListenerAdapter() {
            @Override
            public void onDelivered(Broadcaster b, AtmosphereResource r, Object message) {
                written.add(message);
            }
        });
        handler.onRequest(second);
        assertTrue(second.isSuspended(), "the id is free: the second connection is suspended");

        assertEquals(replayed ? List.of("missed") : List.of(), written);
    }

    private AiEndpointHandler otherEndpoint() throws Exception {
        return new AiEndpointHandler(new HeldEndpoint(),
                HeldEndpoint.class.getDeclaredMethod("onPrompt", String.class, StreamingSession.class),
                30_000L, "", "/ai/other", new HeldRuntime(), List.<AiInterceptor>of(),
                new InMemoryConversationMemory(), AnnotatedLifecycle.scan(HeldEndpoint.class));
    }

    /**
     * The connection carries a guard for the close messages naming its id:
     * it lets through the identity the connection was opened with, as the
     * handler knows it (here an {@code ai.userId} with no principal), and no
     * other.
     */
    @Test
    void theConnectionsCloseGuardAllowsOnlyTheIdentityItWasOpenedWith() throws Exception {
        newHandler(new HeldRuntime(), null);
        var alice = connectionOf(null, java.util.UUID.randomUUID().toString());
        alice.getRequest().setAttribute("ai.userId", "alice");
        handler.onRequest(alice);
        assertTrue(alice.isSuspended(), "Alice's connection is suspended");

        var guard = (OnDisconnectInterceptor.CloseGuard) alice.getRequest()
                .getAttribute(OnDisconnectInterceptor.CLOSE_GUARD_ATTRIBUTE);
        assertNotNull(guard, "an identified connection carries a close guard");

        var bobs = closeMessageOf(null, alice.uuid()).getRequest();
        bobs.setAttribute("ai.userId", "bob");
        assertFalse(guard.allows(bobs), "Bob's close message must not end Alice's connection");
        assertFalse(guard.allows(closeMessageOf(null, alice.uuid()).getRequest()), "nor one of nobody");
        assertFalse(guard.allows(closeMessageOf("alice-the-principal", alice.uuid()).getRequest()));
        var alices = closeMessageOf(null, alice.uuid()).getRequest();
        alices.setAttribute("ai.userId", "alice");
        assertTrue(guard.allows(alices), "her own does");
    }

    /** The close message of {@code user} ({@code null} for nobody) naming the tracking id {@code uuid}. */
    private AtmosphereResourceImpl closeMessageOf(String user, String uuid) {
        var request = new AtmosphereRequestImpl.Builder().method("POST").pathInfo("/ai/grace")
                .headers(new HashMap<>(Map.of(
                        HeaderConfig.X_ATMOSPHERE_TRANSPORT, HeaderConfig.DISCONNECT_TRANSPORT_MESSAGE,
                        HeaderConfig.X_ATMOSPHERE_TRACKING_ID, uuid)))
                .build();
        if (user != null) {
            java.security.Principal principal = () -> user;
            request.setAttribute(org.atmosphere.cpr.FrameworkConfig.AUTH_PRINCIPAL, principal);
        }
        return new AtmosphereResourceImpl(config, room, request, AtmosphereResponseImpl.newInstance(),
                mock(BlockingIOCometSupport.class), handler);
    }

    /** A WebSocket connection of {@code user} ({@code null} for nobody) naming the tracking id {@code uuid}. */
    private AtmosphereResourceImpl connectionOf(String user, String uuid) {
        var request = new AtmosphereRequestImpl.Builder().method("GET").pathInfo("/ai/grace")
                .headers(new HashMap<>(Map.of(HeaderConfig.X_ATMOSPHERE_TRANSPORT, "websocket",
                        HeaderConfig.X_ATMOSPHERE_TRACKING_ID, uuid)))
                .build();
        if (user != null) {
            java.security.Principal principal = () -> user;
            request.setAttribute(org.atmosphere.cpr.FrameworkConfig.AUTH_PRINCIPAL, principal);
        }
        return new AtmosphereResourceImpl(config, room, request, AtmosphereResponseImpl.newInstance(),
                mock(BlockingIOCometSupport.class), handler);
    }

    /** {@code resource}'s client closing it on purpose. */
    private static org.atmosphere.cpr.AtmosphereResourceEvent leaving(AtmosphereResource resource) {
        var leave = mock(org.atmosphere.cpr.AtmosphereResourceEvent.class);
        when(leave.getResource()).thenReturn(resource);
        when(leave.isClosedByClient()).thenReturn(true);
        return leave;
    }

    /**
     * Atmosphere's close message for {@code suspended}, sent over {@code transport}
     * with {@code reason} as {@code X-Atmosphere-Close-Reason} (none when null),
     * through the default {@link OnDisconnectInterceptor}; the lifecycle it
     * completes dispatches the suspended resource's event to the handler. The
     * request has the shape atmosphere.js sends: every parameter, the reason
     * included, in the query string ({@code navigator.sendBeacon} cannot set
     * headers), turned into headers by the framework as for any HTTP request.
     */
    private void sendCloseMessage(AtmosphereResourceImpl suspended, String transport, String reason)
            throws Exception {
        var query = HeaderConfig.X_ATMOSPHERE_TRACKING_ID + "=" + suspended.uuid()
                + "&X-Atmosphere-Framework=5.0.32"
                + "&" + HeaderConfig.X_ATMOSPHERE_TRANSPORT + "=" + HeaderConfig.DISCONNECT_TRANSPORT_MESSAGE
                + (reason == null ? "" : "&" + HeaderConfig.X_ATMOSPHERE_CLOSE_REASON + "=" + reason);
        var closeRequest = new AtmosphereRequestImpl.Builder()
                .method("POST").pathInfo("/ai/grace").queryString(query).build();
        config.framework().configureRequestResponse(closeRequest, AtmosphereResponseImpl.newInstance());
        assertEquals(reason, closeRequest.getHeader(HeaderConfig.X_ATMOSPHERE_CLOSE_REASON),
                "the close reason of the query string is a header of the " + transport + " close message");
        var closing = mock(AtmosphereResourceImpl.class);
        when(closing.getRequest(false)).thenReturn(closeRequest);
        when(closing.uuid()).thenReturn(suspended.uuid());

        var interceptorConfig = mock(AtmosphereConfig.class);
        var factory = mock(AtmosphereResourceFactory.class);
        var framework = mock(AtmosphereFramework.class);
        var async = mock(AsynchronousProcessor.class);
        when(interceptorConfig.resourcesFactory()).thenReturn(factory);
        when(factory.findResource(suspended.uuid())).thenReturn(Optional.of(suspended));
        when(interceptorConfig.framework()).thenReturn(framework);
        doReturn(async).when(framework).getAsyncSupport();
        when(async.completeLifecycle(suspended, false)).thenAnswer(inv -> {
            handler.onStateChange(suspended.getAtmosphereResourceEvent());
            return true;
        });

        var interceptor = new OnDisconnectInterceptor();
        interceptor.configure(interceptorConfig);
        assertEquals(Action.CANCELLED, interceptor.inspect(closing),
                "the " + transport + " close message is answered by the interceptor");
    }

    private static AtmosphereResourceEventImpl closeEvent(boolean cancelled, int closeCode) {
        var event = mock(AtmosphereResourceEventImpl.class);
        when(event.isCancelled()).thenReturn(cancelled);
        when(event.isClosedByClient()).thenReturn(!cancelled);
        when(event.webSocketCloseCode()).thenReturn(closeCode);
        return event;
    }

    private AtmosphereResourceImpl startRun(HeldRuntime runtime) throws Exception {
        return startRun(runtime, (InMemoryConversationMemory) null);
    }

    /** A run started over {@code transport}, the wire value of {@code X-Atmosphere-Transport}. */
    private AtmosphereResourceImpl startRun(HeldRuntime runtime, String transport) throws Exception {
        var request = new AtmosphereRequestImpl.Builder()
                .headers(new HashMap<>(Map.of(HeaderConfig.X_ATMOSPHERE_TRANSPORT, transport)))
                .build();
        var original = startRun(runtime, null, request);
        assertEquals(transport, original.transport().name().toLowerCase().replace('_', '-'),
                "the run's connection uses the transport under test");
        return original;
    }

    private AtmosphereResourceImpl startRun(HeldRuntime runtime, InMemoryConversationMemory memory)
            throws Exception {
        return startRun(runtime, memory, AtmosphereRequestImpl.newInstance());
    }

    private void newHandler(HeldRuntime runtime, InMemoryConversationMemory memory) throws Exception {
        handler = new AiEndpointHandler(new HeldEndpoint(),
                HeldEndpoint.class.getDeclaredMethod("onPrompt", String.class, StreamingSession.class),
                30_000L, "", "/ai/grace", runtime, List.<AiInterceptor>of(),
                memory, AnnotatedLifecycle.scan(HeldEndpoint.class));
        // The replay is read right after the connection opened: run it on the
        // opening thread (AiEndpointHandlerReattachOffOpenThreadTest covers the default).
        handler.webSocketReattachExecutor(Runnable::run);
    }

    /**
     * A {@code transport} connection (the wire value of {@code X-Atmosphere-Transport})
     * driven through the handler's connect path, which suspends it.
     */
    private AtmosphereResourceImpl connect(String transport) throws Exception {
        var request = new AtmosphereRequestImpl.Builder().method("GET").pathInfo("/ai/grace")
                .headers(new HashMap<>(Map.of(HeaderConfig.X_ATMOSPHERE_TRANSPORT, transport)))
                .build();
        var connection = new AtmosphereResourceImpl(config, room, request, AtmosphereResponseImpl.newInstance(),
                mock(BlockingIOCometSupport.class), handler);
        handler.onRequest(connection);
        assertTrue(connection.isSuspended(), "the " + transport + " connection is suspended");
        return connection;
    }

    /** The JSON frames the streaming sessions broadcast on {@link #room}, in order. */
    private List<String> captureFrames() {
        var frames = new CopyOnWriteArrayList<String>();
        room.getBroadcasterConfig().addFilter((BroadcastFilter) (broadcasterId, originalMessage, message) -> {
            if (message instanceof RawMessage raw) {
                frames.add(String.valueOf(raw.message()));
            }
            return new BroadcastFilter.BroadcastAction(message);
        });
        return frames;
    }

    private static int indexOf(List<String> frames, String fragment) {
        for (var i = 0; i < frames.size(); i++) {
            if (frames.get(i).contains(fragment)) {
                return i;
            }
        }
        return -1;
    }

    private AtmosphereResourceImpl startRun(HeldRuntime runtime, InMemoryConversationMemory memory,
            AtmosphereRequest request) throws Exception {
        newHandler(runtime, memory);
        var original = new AtmosphereResourceImpl(config, room,
                request, AtmosphereResponseImpl.newInstance(),
                mock(BlockingIOCometSupport.class),
                new org.atmosphere.handler.AbstractReflectorAtmosphereHandler.Default());
        room.addAtmosphereResource(original);
        handler.dispatchPrompt(original, "explain");
        assertTrue(runtime.streaming.await(10, TimeUnit.SECONDS), "the model call must be in flight");
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (RUN_ID.get() == null && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        return original;
    }

    private void awaitRunEnd() throws InterruptedException {
        var registry = RunRegistries.of(config);
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (registry.lookup(RUN_ID.get()).isPresent() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }

    private static AtmosphereResource reattachingResource(String runId, StringWriter out)
            throws Exception {
        return reattachingResource(runId, out, new AtomicReference<>());
    }

    /** A long-polling poll carrying the run id: its reply is the backlog, written once. */
    private static AtmosphereResource longPollingReattach(String runId, StringWriter out) throws Exception {
        var resource = reattachingResource(runId, out);
        when(resource.transport()).thenReturn(AtmosphereResource.TRANSPORT.LONG_POLLING);
        return resource;
    }

    /**
     * The client's WebSocket coming back under its own tracking id {@code uuid}
     * with the run id, as atmosphere.js reconnects: driven through the handler's
     * connect path, which suspends it and reattaches it to the run.
     */
    private AtmosphereResource reconnect(String uuid, String runId, StringWriter out) throws Exception {
        return reconnect(uuid, AtmosphereResource.TRANSPORT.WEBSOCKET, inv -> runId, out);
    }

    /**
     * The client coming back over {@code transport} under its tracking id
     * {@code uuid}; {@code runId} answers the connect path's read of the run id
     * it reattaches with, after the connection is suspended.
     */
    private AtmosphereResource reconnect(String uuid, AtmosphereResource.TRANSPORT transport, Answer<Object> runId,
            StringWriter out) throws Exception {
        return reconnect(uuid, transport, runId, inv -> inv.getMock(), out);
    }

    /** As above, {@code suspend} answering the connect path's suspend of the connection. */
    private AtmosphereResource reconnect(String uuid, AtmosphereResource.TRANSPORT transport, Answer<Object> runId,
            Answer<Object> suspend, StringWriter out) throws Exception {
        var resource = mock(AtmosphereResource.class);
        var request = mock(AtmosphereRequest.class);
        var response = mock(AtmosphereResponse.class);
        when(resource.uuid()).thenReturn(uuid);
        when(resource.getRequest()).thenReturn(request);
        when(resource.getResponse()).thenReturn(response);
        when(response.getWriter()).thenReturn(new MessageFramingWriter(out));
        when(resource.getAtmosphereConfig()).thenReturn(config);
        when(resource.getBroadcaster()).thenReturn(room);
        when(resource.transport()).thenReturn(transport);
        when(resource.isSuspended()).thenReturn(true);
        when(resource.addEventListener(any())).thenReturn(resource);
        when(resource.suspend(30_000L)).thenAnswer(suspend);
        when(request.getMethod()).thenReturn("GET");
        when(request.getAttribute(RunReattachSupport.RUN_ID_ATTRIBUTE)).thenAnswer(runId);
        handler.onRequest(resource);
        return resource;
    }

    /** Wait for the run's end to reach every callback registered on it. */
    private void awaitRunEndCallbacks() throws Exception {
        awaitRunEnd();
        Thread.sleep(300);
    }

    /** A reattaching WebSocket whose disconnect listener lands in {@code listener}. */
    private static AtmosphereResource reattachingResource(String runId, StringWriter out,
            AtomicReference<AtmosphereResourceEventListener> listener) throws Exception {
        var resource = mock(AtmosphereResource.class);
        when(resource.addEventListener(any())).thenAnswer(inv -> {
            listener.set(inv.getArgument(0));
            return resource;
        });
        var request = mock(AtmosphereRequest.class);
        var response = mock(AtmosphereResponse.class);
        when(resource.getRequest()).thenReturn(request);
        when(request.getAttribute(RunReattachSupport.RUN_ID_ATTRIBUTE)).thenReturn(runId);
        when(resource.uuid()).thenReturn("reattached");
        when(resource.transport()).thenReturn(AtmosphereResource.TRANSPORT.WEBSOCKET);
        when(resource.getResponse()).thenReturn(response);
        when(response.getWriter()).thenReturn(new MessageFramingWriter(out));
        return resource;
    }

    /**
     * Streams a token and holds the call open until {@link #finish()} streams
     * the rest and completes it, or a cancel completes it as runtime bridges do.
     */
    static final class HeldRuntime implements AgentRuntime {
        final CountDownLatch streaming = new CountDownLatch(1);
        final CountDownLatch cancelled = new CountDownLatch(1);
        volatile CountDownLatch holdBeforeReturning;
        /** {@link System#nanoTime()} at which the model call was cancelled. */
        volatile long cancelledAt;
        private volatile StreamingSession session;
        private volatile ExecutionHandle.Settable handle;

        @Override
        public String name() { return "held"; }

        @Override
        public boolean isAvailable() { return true; }

        @Override
        public int priority() { return 0; }

        @Override
        public void configure(AiConfig.LlmSettings settings) { }

        @Override
        public Set<AiCapability> capabilities() {
            return Set.of(AiCapability.TEXT_STREAMING);
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            throw new UnsupportedOperationException("dispatched through executeWithHandle");
        }

        @Override
        public ExecutionHandle executeWithHandle(AgentExecutionContext context, StreamingSession session) {
            this.session = session;
            var settable = new ExecutionHandle.Settable(() -> {
                cancelledAt = System.nanoTime();
                session.complete();
                cancelled.countDown();
            });
            this.handle = settable;
            session.send("partial ");
            streaming.countDown();
            var hold = holdBeforeReturning;
            if (hold != null) {
                try {
                    hold.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return settable;
        }

        /** The model finishes its answer. */
        void finish() {
            session.send("rest");
            session.complete();
            handle.complete();
        }
    }

    @AiEndpoint(path = "/ai/grace")
    static final class HeldEndpoint {

        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            RUN_ID.set(session.runId().orElseThrow());
            session.stream(message);
        }
    }
}
