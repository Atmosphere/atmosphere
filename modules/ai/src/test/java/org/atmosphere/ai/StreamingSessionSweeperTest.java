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

import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.Broadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression tests for the process-global streaming-session TTL sweep
 * (Correctness Invariant #3 — every cache needs an eviction policy).
 *
 * <p>The load-bearing assertions are the pair: an orphaned session IS reaped
 * and a live session is NOT. A sweeper that reaps everything would "pass" a
 * leak test while breaking every in-flight stream.</p>
 */
class StreamingSessionSweeperTest {

    private static final long TTL_MS = 60_000L;

    /**
     * Each test runs as a JVM with one endpoint holding the sweeper: the holds
     * an earlier test took or let go of are reset first.
     */
    @BeforeEach
    void holdTheSweeper() throws Exception {
        var holders = StreamingSessionSweeper.class.getDeclaredField("holders");
        holders.setAccessible(true);
        holders.setInt(null, 0);
        StreamingSessionSweeper.acquire();
    }

    @AfterEach
    void clearProperty() {
        System.clearProperty(StreamingSessionSweeper.TTL_PROPERTY);
        StreamingSessionSweeper.release();
    }

    private static AtmosphereResource resource(String uuid) {
        var resource = mock(AtmosphereResource.class);
        var broadcaster = mock(Broadcaster.class);
        when(resource.getBroadcaster()).thenReturn(broadcaster);
        when(resource.uuid()).thenReturn(uuid);
        return resource;
    }

    // ── DefaultStreamingSession registry ────────────────────────────────

    @Test
    void sweepReapsOrphanedDefaultSessionButNotLiveOne() {
        var orphan = new DefaultStreamingSession("sweep-orphan", resource("uuid-orphan"));
        var live = new DefaultStreamingSession("sweep-live", resource("uuid-live"));

        // Age only the orphan past the TTL; `live` keeps its construction stamp.
        orphan.lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);

        var reaped = DefaultStreamingSession.sweepExpired(TTL_MS);

        assertEquals(1, reaped, "exactly the orphaned session must be reaped");
        assertTrue(DefaultStreamingSession.resourceForSession("sweep-orphan").isEmpty(),
                "orphaned session must be removed from the process-global map");
        assertTrue(orphan.isClosed(),
                "a reaped session must be marked closed so late writes are dropped");
        assertTrue(DefaultStreamingSession.resourceForSession("sweep-live").isPresent(),
                "a session with recent activity must survive the sweep");
        assertFalse(live.isClosed(), "a live session must not be closed by the sweeper");

        live.complete();
    }

    @Test
    void outboundActivityRefreshesTheTtlClock() {
        var session = new DefaultStreamingSession("sweep-refresh", resource("uuid-refresh"));
        session.lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);

        // A frame on the wire must reset the clock and save the session.
        session.send("still streaming");

        assertEquals(0, DefaultStreamingSession.sweepExpired(TTL_MS),
                "a session that just sent a frame must not be reaped");
        assertTrue(DefaultStreamingSession.resourceForSession("sweep-refresh").isPresent());

        session.complete();
    }

    @Test
    void completedSessionLeavesNothingForTheSweeper() {
        var session = new DefaultStreamingSession("sweep-completed", resource("uuid-completed"));
        session.complete();

        assertEquals(0, DefaultStreamingSession.sweepExpired(TTL_MS),
                "terminal events already reclaim the entry — sweep is the backstop, not the primary path");
    }

    @Test
    void sweepDuringTheTerminalBroadcastLeavesTheSessionToDeregisterItself() {
        // complete() won the close and its terminal frame is running through the
        // broadcaster's filters when the sweeper finds the session aged out. A
        // filter deferring a frame past the terminal one must still read where
        // the session's frames go, or that frame falls back to no recipient.
        var resource = resource("uuid-sweep-in-flight");
        var broadcaster = resource.getBroadcaster();
        var sessionId = "sweep-in-flight-" + System.nanoTime();
        var swept = new ArrayList<Integer>();
        var seen = new ArrayList<Optional<DefaultStreamingSession.Delivery>>();
        var holder = new DefaultStreamingSession[1];
        doAnswer(inv -> {
            // complete() refreshed the clock as it broadcast: age the session
            // again, as a session whose last frame went out a TTL ago would be.
            holder[0].lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);
            swept.add(DefaultStreamingSession.sweepExpired(TTL_MS));
            seen.add(DefaultStreamingSession.deliveryForSession(sessionId));
            return null;
        }).when(broadcaster).broadcast(any(), anySet());
        var session = new DefaultStreamingSession(sessionId, resource);
        holder[0] = session;

        session.complete("the reply");

        assertEquals(List.of(0), swept, "the sweeper must not reap a session that is closing on its own");
        assertEquals(1, seen.size());
        assertTrue(seen.get(0).isPresent(), "the delivery must survive the sweep while the terminal frame is filtered");
        assertSame(resource, seen.get(0).get().resource());
        assertTrue(DefaultStreamingSession.deliveryForSession(sessionId).isEmpty(),
                "the session must deregister itself once its terminal frame went out");
    }

    @Test
    void sessionTheSweeperReapedFirstSendsNoTerminalFrame() {
        var resource = resource("uuid-swept-first");
        var session = new DefaultStreamingSession("swept-first-" + System.nanoTime(), resource);
        session.lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);

        assertEquals(1, DefaultStreamingSession.sweepExpired(TTL_MS));
        session.complete("too late");

        verify(resource.getBroadcaster(), never()).broadcast(any(), anySet());
        verify(resource.getBroadcaster(), never()).broadcast(any());
    }

    @Test
    void disconnectDuringTheTerminalBroadcastLeavesTheSessionToDeregisterItself() {
        // The client disconnects while complete()'s terminal frame is filtered:
        // cleanupResource must not deregister a session that already closed.
        var resource = resource("uuid-cleanup-in-flight");
        var broadcaster = resource.getBroadcaster();
        var sessionId = "cleanup-in-flight-" + System.nanoTime();
        var seen = new ArrayList<Optional<DefaultStreamingSession.Delivery>>();
        doAnswer(inv -> {
            DefaultStreamingSession.cleanupResource("uuid-cleanup-in-flight");
            seen.add(DefaultStreamingSession.deliveryForSession(sessionId));
            return null;
        }).when(broadcaster).broadcast(any(), anySet());
        var session = new DefaultStreamingSession(sessionId, resource);

        session.complete("the reply");

        assertEquals(1, seen.size());
        assertTrue(seen.get(0).isPresent(), "the delivery must survive the disconnect while the terminal frame is filtered");
        assertSame(resource, seen.get(0).get().resource());
        assertTrue(DefaultStreamingSession.deliveryForSession(sessionId).isEmpty(),
                "the session must deregister itself once its terminal frame went out");
    }

    @Test
    void disconnectBeforeTheTerminalFrameClosesAndDeregistersTheSession() {
        var resource = resource("uuid-cleanup-first");
        var sessionId = "cleanup-first-" + System.nanoTime();
        var session = new DefaultStreamingSession(sessionId, resource);

        DefaultStreamingSession.cleanupResource("uuid-cleanup-first");

        assertTrue(session.isClosed());
        assertTrue(DefaultStreamingSession.deliveryForSession(sessionId).isEmpty());
        session.complete("too late");
        verify(resource.getBroadcaster(), never()).broadcast(any(), anySet());
    }

    // ── AiStreamingSession registry ─────────────────────────────────────

    @Test
    void sweepReapsOrphanedAiSessionButNotLiveOne() {
        var orphanResource = resource("ai-uuid-orphan");
        var liveResource = resource("ai-uuid-live");
        var orphan = new AiStreamingSession(
                new CollectingSession(), mock(AgentRuntime.class), "", null,
                List.of(), orphanResource);
        var live = new AiStreamingSession(
                new CollectingSession(), mock(AgentRuntime.class), "", null,
                List.of(), liveResource);
        AiStreamingSession.registerActive(orphan);
        AiStreamingSession.registerActive(live);

        orphan.lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);

        var reaped = AiStreamingSession.sweepExpired(TTL_MS);

        assertEquals(1, reaped, "exactly the orphaned AI session must be reaped");
        assertFalse(AiStreamingSession.resourceHasActiveSessions("ai-uuid-orphan"),
                "orphaned AI session must be removed from ACTIVE_SESSIONS");
        assertTrue(AiStreamingSession.resourceHasActiveSessions("ai-uuid-live"),
                "a live AI session must survive the sweep");

        AiStreamingSession.removeAllForResource("ai-uuid-live");
    }

    @Test
    void sweepKeepsOtherSessionsOnTheSameResource() {
        var shared = resource("ai-uuid-shared");
        var stale = new AiStreamingSession(
                new CollectingSession(), mock(AgentRuntime.class), "", null, List.of(), shared);
        var fresh = new AiStreamingSession(
                new CollectingSession(), mock(AgentRuntime.class), "", null, List.of(), shared);
        AiStreamingSession.registerActive(stale);
        AiStreamingSession.registerActive(fresh);

        // Overlapping prompts on one socket: only the abandoned one ages out.
        stale.lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);

        assertEquals(1, AiStreamingSession.sweepExpired(TTL_MS));
        assertTrue(AiStreamingSession.resourceHasActiveSessions("ai-uuid-shared"),
                "the still-live overlapping prompt must keep its registration");

        AiStreamingSession.removeAllForResource("ai-uuid-shared");
    }

    /**
     * A turn waiting for a human's answer writes nothing, yet is in use: the
     * idle sweep leaves it, and the streaming session under it, alone while
     * the question waits, so the reply the answer lets it write still reaches
     * its client; the idle clock restarts when the question ends.
     */
    @Test
    void theIdleSweepLeavesATurnWaitingForAHumansAnswerAndItsStreamingSession() {
        System.setProperty(StreamingSessionSweeper.TTL_PROPERTY, String.valueOf(TTL_MS));
        var resource = resource("ai-uuid-asking");
        var frames = new java.util.concurrent.CopyOnWriteArrayList<String>();
        when(resource.getBroadcaster().broadcast(any(), anySet())).thenAnswer(inv -> {
            frames.add(String.valueOf(((org.atmosphere.cpr.RawMessage) inv.getArgument(0)).message()));
            return null;
        });
        var leaf = new DefaultStreamingSession("sweep-asking-" + System.nanoTime(), resource);
        var session = new AiStreamingSession(leaf, mock(AgentRuntime.class), "", null, List.of(), resource);
        AiStreamingSession.registerActive(session);
        var note = session.awaitingHumanInput("hin_" + "a".repeat(24));
        session.lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);
        leaf.lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);

        StreamingSessionSweeper.sweep();

        assertTrue(AiStreamingSession.resourceHasActiveSessions("ai-uuid-asking"), "a turn waiting for a human is not idle");
        assertFalse(session.isTurnCancelled());
        assertFalse(leaf.isClosed(), "nor is the streaming session it writes its reply on");

        note.run();
        session.send("answered");
        session.complete();
        assertTrue(frames.stream().anyMatch(f -> f.contains("answered")), "the reply reaches the client: " + frames);
        assertTrue(frames.stream().anyMatch(f -> f.contains("\"complete\"")), "and its end: " + frames);
    }

    /** Once the question ended, the turn ages like any other. */
    @Test
    void aTurnWhoseQuestionEndedIsIdleAgain() {
        var resource = resource("ai-uuid-asked");
        var session = new AiStreamingSession(
                new CollectingSession(), mock(AgentRuntime.class), "", null, List.of(), resource);
        AiStreamingSession.registerActive(session);
        var note = session.awaitingHumanInput("hin_" + "e".repeat(24));
        session.lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);
        assertEquals(0, AiStreamingSession.sweepExpired(TTL_MS));

        note.run();
        assertEquals(0, AiStreamingSession.sweepExpired(TTL_MS), "the idle clock restarts when the question ends");
        session.lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);
        assertEquals(1, AiStreamingSession.sweepExpired(TTL_MS), "idle again once nothing waits");
        assertFalse(AiStreamingSession.resourceHasActiveSessions("ai-uuid-asked"));
    }

    /**
     * A turn whose {@code @Prompt} method returned leaving its reply to other
     * threads, which never end it, is ended by the idle sweep with the
     * cancelled frame: its client receives it and the run's replay ends with
     * it, rather than the streaming session being closed silently under it.
     */
    @Test
    void theIdleSweepEndsATurnItsPromptLeftOpenWithTheCancelledFrame() {
        System.setProperty(StreamingSessionSweeper.TTL_PROPERTY, String.valueOf(TTL_MS));
        var resource = resource("ai-uuid-left-open");
        var frames = new java.util.concurrent.CopyOnWriteArrayList<String>();
        when(resource.getBroadcaster().broadcast(any(), anySet())).thenAnswer(inv -> {
            frames.add(String.valueOf(((org.atmosphere.cpr.RawMessage) inv.getArgument(0)).message()));
            return null;
        });
        var leaf = new DefaultStreamingSession("sweep-left-open-" + System.nanoTime(), resource);
        var replay = new org.atmosphere.ai.resume.RunEventReplayBuffer();
        var session = new AiStreamingSession(
                new org.atmosphere.ai.resume.RunEventCapturingSession(leaf, replay),
                mock(AgentRuntime.class), "", null, List.of(), resource);
        AiStreamingSession.registerActive(session);
        session.send("partial");
        session.promptReturnedOpen();

        session.lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);
        leaf.lastActivityMillis = System.currentTimeMillis() - (TTL_MS + 5_000L);
        StreamingSessionSweeper.sweep();

        var last = org.atmosphere.ai.filter.AiStreamMessage.parse(frames.get(frames.size() - 1));
        assertTrue(last.isCancelled() && "sweep".equals(last.data()),
                "the client is sent the cancelled frame of the sweep: " + frames);
        assertEquals("cancelled", replay.terminal().orElseThrow().type(), "the run's replay ends with it");
        assertEquals("sweep", replay.terminal().orElseThrow().payload());
    }

    // ── Sweeper lifecycle + configuration ───────────────────────────────

    @Test
    void ttlDefaultsAndHonoursSystemProperty() {
        assertEquals(StreamingSessionSweeper.DEFAULT_TTL_MS, StreamingSessionSweeper.ttlMs());

        System.setProperty(StreamingSessionSweeper.TTL_PROPERTY, "12345");
        assertEquals(12345L, StreamingSessionSweeper.ttlMs());
    }

    @Test
    void malformedOrNonPositiveTtlFallsBackToDefault() {
        System.setProperty(StreamingSessionSweeper.TTL_PROPERTY, "not-a-number");
        assertEquals(StreamingSessionSweeper.DEFAULT_TTL_MS, StreamingSessionSweeper.ttlMs());

        System.setProperty(StreamingSessionSweeper.TTL_PROPERTY, "0");
        assertEquals(StreamingSessionSweeper.DEFAULT_TTL_MS, StreamingSessionSweeper.ttlMs(),
                "a zero TTL would reap live sessions — must fall back to the default");
    }

    @Test
    void sweeperStartsOnRegistrationAndShutdownIsIdempotent() {
        StreamingSessionSweeper.shutdown();
        assertFalse(StreamingSessionSweeper.isRunning());

        // Registering a session lazily starts the daemon sweeper.
        var session = new DefaultStreamingSession("sweep-lifecycle", resource("uuid-lifecycle"));
        assertTrue(StreamingSessionSweeper.isRunning(),
                "constructing a session must start the sweeper");

        StreamingSessionSweeper.shutdown();
        assertFalse(StreamingSessionSweeper.isRunning(), "shutdown must stop the sweeper");
        StreamingSessionSweeper.shutdown();
        assertFalse(StreamingSessionSweeper.isRunning(), "shutdown must be idempotent");

        session.complete();
    }

    /**
     * The sweeper is process-wide: one holder letting go of it while another
     * still holds it leaves it running; the last holder letting go stops it.
     * A release with no hold of its own changes nothing.
     */
    @Test
    void theSweeperStopsWhenItsLastHolderLetsGo() {
        StreamingSessionSweeper.acquire();
        StreamingSessionSweeper.ensureStarted();

        StreamingSessionSweeper.release();
        assertTrue(StreamingSessionSweeper.isRunning(), "a holder is left: the sweeper keeps running");

        StreamingSessionSweeper.release();
        assertEquals(0, StreamingSessionSweeper.holders(), "each release answers one acquire");
        assertFalse(StreamingSessionSweeper.isRunning(), "the sweeper stops once nobody holds it");
        StreamingSessionSweeper.release();
        assertEquals(0, StreamingSessionSweeper.holders(), "a release with no hold left changes nothing");
        // The fixture's hold, let go of after the test.
        StreamingSessionSweeper.acquire();
    }

    /**
     * Once the last holder let go of the sweeper, nothing starts it again — a
     * session registering, as one an endpoint's slash command starts — until
     * a holder acquires it again: an undeployed application leaves no sweeper
     * thread behind.
     */
    @Test
    void nothingRestartsTheSweeperAfterItsLastHolderLetGoUntilAHolderAcquiresIt() {
        StreamingSessionSweeper.ensureStarted();
        assertTrue(StreamingSessionSweeper.isRunning());

        StreamingSessionSweeper.release();
        assertFalse(StreamingSessionSweeper.isRunning());
        var session = new DefaultStreamingSession("after-release", resource("uuid-after-release"));
        StreamingSessionSweeper.ensureStarted();
        assertFalse(StreamingSessionSweeper.isRunning(), "a session registering does not restart it");

        StreamingSessionSweeper.acquire();
        StreamingSessionSweeper.ensureStarted();
        assertTrue(StreamingSessionSweeper.isRunning(), "a new holder's session starts it again");
        session.complete();
    }

    @Test
    void sweepPassIsSafeWhenRegistriesAreEmpty() {
        // The scheduled task must never throw — a failing pass would kill the
        // scheduled future and silently disable the leak guard.
        StreamingSessionSweeper.sweep();
    }
}
