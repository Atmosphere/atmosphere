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

import org.atmosphere.ai.human.HumanInputParked;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.ParkSite;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The session of a turn whose run parked sends nothing more, starts no model
 * call, and leaves every place a live turn is reached through: its connection,
 * its run id and its deadline, its session-scoped resources closed.
 */
class AiStreamingSessionParkTest {

    @Test
    void aParkedTurnSendsNothingAndLeavesEveryLiveMap() throws Exception {
        var resource = mock(AtmosphereResource.class);
        when(resource.uuid()).thenReturn("conn-park");
        when(resource.getRequest()).thenReturn(mock(AtmosphereRequest.class));
        var delegate = mock(StreamingSession.class);
        when(delegate.sessionId()).thenReturn("session-park-" + java.util.UUID.randomUUID());
        var session = new AiStreamingSession(delegate, mock(AgentRuntime.class), "sys", null, List.of(), resource);
        AiStreamingSession.registerActive(session);
        session.setRunId("run-park");
        session.setTurnDeadline(Instant.now().plusSeconds(60));
        var closed = new AtomicBoolean();
        session.onTerminate(() -> closed.set(true));
        var detached = new AtomicBoolean();
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        session.allowParking(new ParkSite(runs, "/ai", "conn-park", () -> detached.set(true)));

        assertTrue(AiStreamingSession.resourceHasActiveSessions("conn-park"));
        assertTrue(AiStreamingSession.reachableThroughRun("run-park"));
        assertTrue(session.turnDeadline().isPresent());

        clearInvocations(delegate);
        session.enterParked();
        session.detachParked();

        assertTrue(session.isParked());
        assertFalse(AiStreamingSession.resourceHasActiveSessions("conn-park"), "not reached through its connection");
        assertFalse(AiStreamingSession.reachableThroughRun("run-park"), "nor through its run id");
        assertTrue(session.turnDeadline().isEmpty(), "its deadline is dropped");
        assertTrue(closed.get(), "its session-scoped resources are closed");
        assertTrue(detached.get(), "its endpoint let go of it");

        session.send("late");
        session.sendMetadata("k", "v");
        session.progress("p");
        session.emit(new AiEvent.TextDelta("late"));
        session.complete();
        session.complete("summary");
        session.error(new IllegalStateException("late"));
        verify(delegate, never()).send(anyString());
        verify(delegate, never()).sendMetadata(anyString(), any());
        verify(delegate, never()).progress(anyString());
        verify(delegate, never()).emit(any());
        verify(delegate, never()).complete();
        verify(delegate, never()).complete(anyString());
        verify(delegate, never()).error(any());
        assertSame(HumanInputParked.signal(), assertThrows(HumanInputParked.class, () -> session.stream("more")));
        assertSame(HumanInputParked.signal(),
                assertThrows(HumanInputParked.class, () -> session.handoff("other", "more")));
    }
}
