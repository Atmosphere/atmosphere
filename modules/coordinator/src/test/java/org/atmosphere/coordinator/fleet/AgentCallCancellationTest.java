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

import org.atmosphere.coordinator.transport.AgentTransport;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A cancelled agent call must stop the dispatch it started, not only stop the
 * caller waiting for it. {@code CompletableFuture.cancel(true)} does not
 * interrupt the thread computing the future, so before the fix a cancelled
 * {@link AgentProxy#callAsync}, {@link AgentProxy#callWithHandle} or timed-out
 * {@link AgentExecution.Running#join(Duration)} left the agent running and
 * spending tokens, and a wrapping proxy that returns a derived stage never
 * passed the cancel to the call it wraps.
 */
class AgentCallCancellationTest {

    /** A transport whose dispatch blocks until interrupted, recording both events. */
    private static final class BlockingTransport {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        final AtomicInteger sends = new AtomicInteger();
        final AgentTransport transport = mock(AgentTransport.class);

        BlockingTransport() {
            when(transport.isAvailable()).thenReturn(true);
            when(transport.send(any(), any(), any())).thenAnswer(inv -> {
                sends.incrementAndGet();
                entered.countDown();
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
                return new AgentResult("slow", "work", "late", Map.of(), Duration.ZERO, true);
            });
        }

        DefaultAgentProxy proxy() {
            return new DefaultAgentProxy("slow", "1.0.0", 1, true, 0, transport,
                    List.of(), AgentLimits.withTimeout(Duration.ofSeconds(60)));
        }

        void assertDispatchStopped() throws InterruptedException {
            assertTrue(interrupted.await(5, TimeUnit.SECONDS),
                    "the cancel must interrupt the in-flight dispatch");
            Thread.sleep(200);
            assertEquals(1, sends.get(), "a cancelled call must not be retried or dispatched again");
        }
    }

    @Test
    void cancellingCallAsyncStopsTheDispatch() throws Exception {
        var blocking = new BlockingTransport();
        var future = blocking.proxy().callAsync("work", Map.of());
        assertTrue(blocking.entered.await(5, TimeUnit.SECONDS), "the dispatch must start");

        assertTrue(future.cancel(true));

        blocking.assertDispatchStopped();
    }

    @Test
    void cancellingAHandleStopsTheDispatch() throws Exception {
        var blocking = new BlockingTransport();
        var handle = assertInstanceOf(AgentExecution.Running.class,
                blocking.proxy().callWithHandle("work", Map.of()));
        assertTrue(blocking.entered.await(5, TimeUnit.SECONDS), "the dispatch must start");

        assertTrue(handle.cancel());

        blocking.assertDispatchStopped();
    }

    @Test
    void aJoinTimeoutStopsTheDispatch() throws Exception {
        var blocking = new BlockingTransport();
        var handle = assertInstanceOf(AgentExecution.Running.class,
                blocking.proxy().callWithHandle("work", Map.of()));
        assertTrue(blocking.entered.await(5, TimeUnit.SECONDS), "the dispatch must start");

        var result = handle.join(Duration.ofMillis(100));

        assertFalse(result.success());
        assertTrue(result.text().contains("Timed out"), result.text());
        blocking.assertDispatchStopped();
    }

    @Test
    void theResilientProxyPassesTheCancelOnAndDoesNotCountItAsAFailure() throws Exception {
        var blocking = new BlockingTransport();
        var failures = new AtomicInteger();
        var breaker = new CircuitBreaker() {
            @Override public boolean allowRequest() { return true; }
            @Override public void recordSuccess() { }
            @Override public void recordFailure() { failures.incrementAndGet(); }
            @Override public State state() { return State.CLOSED; }
        };
        var proxy = new ResilientAgentProxy(blocking.proxy(), breaker);
        var future = proxy.callAsync("work", Map.of());
        assertTrue(blocking.entered.await(5, TimeUnit.SECONDS), "the dispatch must start");

        assertTrue(future.cancel(true));

        blocking.assertDispatchStopped();
        assertEquals(0, failures.get(), "a cancel says nothing about the agent's health");
    }

    @Test
    void parallelCancellableOnAnInterceptingFleetStopsTheDispatch() throws Exception {
        // InterceptingAgentFleet has no parallelCancellable of its own: it uses
        // AgentFleet's default, which goes through each proxy's callWithHandle.
        var blocking = new BlockingTransport();
        var proxies = new LinkedHashMap<String, AgentProxy>();
        proxies.put("slow", blocking.proxy());
        var fleet = new DefaultAgentFleet(proxies)
                .withInterceptor(call -> new FleetInterceptor.Decision.Proceed());
        var handle = assertInstanceOf(AgentExecution.Running.class,
                fleet.parallelCancellable(new AgentCall("slow", "work", Map.of())).get("slow"));
        assertTrue(blocking.entered.await(5, TimeUnit.SECONDS), "the dispatch must start");

        assertTrue(handle.cancel());

        blocking.assertDispatchStopped();
    }
}
