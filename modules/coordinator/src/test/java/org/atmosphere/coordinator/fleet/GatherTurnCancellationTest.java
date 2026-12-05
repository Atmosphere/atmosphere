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
package org.atmosphere.coordinator.fleet;

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.coordinator.fleet.GatherFixtures.ScriptedTransport;
import org.atmosphere.coordinator.journal.InMemoryCoordinationJournal;
import org.atmosphere.coordinator.journal.JournalingAgentFleet;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.BLOCK;
import static org.atmosphere.coordinator.fleet.GatherFixtures.async;
import static org.atmosphere.coordinator.fleet.GatherFixtures.await;
import static org.atmosphere.coordinator.fleet.GatherFixtures.fleet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A gather on the fleet a {@code @Prompt} turn receives ({@link AgentFleet#forTurn})
 * ends unsatisfied when the turn is cancelled while it waits, stops every branch,
 * and starts nothing more for that turn.
 */
class GatherTurnCancellationTest {

    private static StreamingSession sessionCancelledBy(AtomicBoolean cancelled) {
        var session = mock(StreamingSession.class);
        when(session.isTurnCancelled()).thenAnswer(inv -> cancelled.get());
        when(session.sessionId()).thenReturn("s-1");
        return session;
    }

    private static AgentCall call(String agent) {
        return new AgentCall(agent, "assess", Map.of());
    }

    @Test
    void aTurnCancelledMidGatherEndsItUnsatisfiedAndStopsEveryBranch() throws Exception {
        var transport = new ScriptedTransport(Map.of("a", BLOCK, "b", BLOCK));
        var cancelled = new AtomicBoolean();
        var turnFleet = new JournalingAgentFleet(fleet(transport, 0, "a", "b"),
                new InMemoryCoordinationJournal(), "ceo")
                .forTurn(sessionCancelledBy(cancelled));

        var pending = async(() -> turnFleet.parallel(Gather.all(), call("a"), call("b")));
        transport.awaitEntered("a", "b");
        cancelled.set(true);
        var gathered = await(pending);

        assertFalse(gathered.satisfied());
        assertTrue(gathered.accepted().isEmpty());
        assertEquals(List.of("a", "b"), List.copyOf(gathered.settled().keySet()));
        gathered.settled().values().forEach(r -> assertFalse(r.success()));
        transport.awaitInterrupts(2);

        // Nothing more is delegated for the cancelled turn.
        var after = turnFleet.parallel(Gather.first(), call("a"), call("b"));
        assertFalse(after.satisfied());
        assertTrue(after.settled().get("a").text().startsWith("Not dispatched"),
                after.settled().get("a").text());
        assertEquals(1, transport.sends("a"));
        assertEquals(1, transport.sends("b"));
    }

    /**
     * An agent proxy that does not watch the run's cancellation itself: only
     * the gather can notice the cancelled turn, so every branch must be one the
     * gather superseded.
     */
    private static final class InterruptOnlyProxy implements AgentProxy {
        private final String name;
        final CountDownLatch entered;
        final Semaphore interrupts;

        InterruptOnlyProxy(String name, CountDownLatch entered, Semaphore interrupts) {
            this.name = name;
            this.entered = entered;
            this.interrupts = interrupts;
        }

        @Override public String name() { return name; }
        @Override public String version() { return "1.0.0"; }
        @Override public boolean isAvailable() { return true; }
        @Override public int weight() { return 1; }
        @Override public boolean isLocal() { return true; }

        @Override
        public AgentResult call(String skill, Map<String, Object> args) {
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                interrupts.release();
                Thread.currentThread().interrupt();
            }
            return AgentResult.failure(name, skill, "interrupted", Duration.ZERO);
        }

        @Override
        public CompletableFuture<AgentResult> callAsync(String skill, Map<String, Object> args) {
            throw new UnsupportedOperationException("the fleet dispatches through call()");
        }

        @Override
        public void stream(String skill, Map<String, Object> args,
                           Consumer<String> onToken, Runnable onComplete) {
            throw new UnsupportedOperationException("a gather never streams");
        }
    }

    @Test
    void theGatherItselfSupersedesTheBranchesOfACancelledTurn() throws Exception {
        var entered = new CountDownLatch(2);
        var interrupts = new Semaphore(0);
        var proxies = new LinkedHashMap<String, AgentProxy>();
        proxies.put("a", new InterruptOnlyProxy("a", entered, interrupts));
        proxies.put("b", new InterruptOnlyProxy("b", entered, interrupts));
        var cancelled = new AtomicBoolean();
        var turnFleet = new DefaultAgentFleet(proxies).forTurn(sessionCancelledBy(cancelled));

        var pending = async(() -> turnFleet.parallel(Gather.atLeast(1), call("a"), call("b")));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        cancelled.set(true);
        var gathered = await(pending);

        assertFalse(gathered.satisfied());
        assertEquals(Set.of("a", "b"), gathered.superseded());
        assertTrue(gathered.settled().get("a").text().contains("the run was cancelled"),
                gathered.settled().get("a").text());
        assertTrue(interrupts.tryAcquire(2, 5, TimeUnit.SECONDS),
                "both branches must observe the cancel as an interrupt");
    }
}
