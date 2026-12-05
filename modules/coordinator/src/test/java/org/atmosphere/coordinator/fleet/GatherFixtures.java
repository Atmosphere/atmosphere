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

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Shared fixtures for the gather tests: a transport whose agents each follow a script. */
final class GatherFixtures {

    private GatherFixtures() {
    }

    /** What an agent does when it is called. */
    enum Behaviour {
        /** Answers successfully at once. */
        SUCCEED,
        /** Answers a failed result at once. */
        FAIL,
        /** Waits for {@link ScriptedTransport#release(String)}, then answers successfully. */
        GATED_SUCCEED,
        /** Waits for {@link ScriptedTransport#release(String)}, then answers a failed result. */
        GATED_FAIL,
        /** Blocks until its thread is interrupted, then records the interrupt. */
        BLOCK,
        /** Holds its dispatch slot briefly, then answers successfully. */
        HOLD_THEN_SUCCEED
    }

    /** A transport whose agents follow {@link Behaviour}s and record what happened to them. */
    static final class ScriptedTransport implements AgentTransport {
        private final Map<String, Behaviour> script;
        private final Map<String, CountDownLatch> gates = new ConcurrentHashMap<>();
        private final Map<String, CountDownLatch> entered = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> sends = new ConcurrentHashMap<>();
        final Map<String, Boolean> interruptedAgents = new ConcurrentHashMap<>();
        /** One permit per dispatch that observed an interrupt. */
        final Semaphore interrupts = new Semaphore(0);
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();

        ScriptedTransport(Map<String, Behaviour> script) {
            this.script = Map.copyOf(script);
            for (var name : script.keySet()) {
                gates.put(name, new CountDownLatch(1));
                entered.put(name, new CountDownLatch(1));
                sends.put(name, new AtomicInteger());
            }
        }

        void release(String agent) {
            gates.get(agent).countDown();
        }

        void awaitEntered(String... agents) throws InterruptedException {
            for (var agent : agents) {
                assertTrue(entered.get(agent).await(5, TimeUnit.SECONDS),
                        "agent '" + agent + "' must have been dispatched");
            }
        }

        /** Whether {@code agent} is dispatched within {@code millis}; for asserting it never is. */
        boolean enteredWithin(String agent, long millis) throws InterruptedException {
            return entered.get(agent).await(millis, TimeUnit.MILLISECONDS);
        }

        void awaitInterrupts(int count) throws InterruptedException {
            assertTrue(interrupts.tryAcquire(count, 5, TimeUnit.SECONDS),
                    count + " dispatch(es) must observe the cancel as an interrupt; saw "
                            + interruptedAgents.keySet());
        }

        int sends(String agent) {
            return sends.get(agent).get();
        }

        int totalSends() {
            return sends.values().stream().mapToInt(AtomicInteger::get).sum();
        }

        @Override
        public AgentResult send(String agentName, String skill, Map<String, Object> args) {
            sends.get(agentName).incrementAndGet();
            var now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            entered.get(agentName).countDown();
            try {
                return switch (script.get(agentName)) {
                    case SUCCEED -> ok(agentName, skill);
                    case FAIL -> failed(agentName, skill);
                    case GATED_SUCCEED -> awaitGate(agentName) ? ok(agentName, skill)
                            : failed(agentName, skill);
                    case GATED_FAIL -> {
                        awaitGate(agentName);
                        yield failed(agentName, skill);
                    }
                    case BLOCK -> {
                        try {
                            new CountDownLatch(1).await();
                        } catch (InterruptedException e) {
                            interruptedAgents.put(agentName, true);
                            interrupts.release();
                            Thread.currentThread().interrupt();
                        }
                        yield failed(agentName, skill);
                    }
                    case HOLD_THEN_SUCCEED -> {
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            yield failed(agentName, skill);
                        }
                        yield ok(agentName, skill);
                    }
                };
            } finally {
                inFlight.decrementAndGet();
            }
        }

        private boolean awaitGate(String agentName) {
            try {
                return gates.get(agentName).await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interruptedAgents.put(agentName, true);
                interrupts.release();
                Thread.currentThread().interrupt();
                return false;
            }
        }

        private static AgentResult ok(String agentName, String skill) {
            return new AgentResult(agentName, skill, agentName + " answer", Map.of(),
                    Duration.ZERO, true);
        }

        private static AgentResult failed(String agentName, String skill) {
            return AgentResult.failure(agentName, skill, agentName + " failed", Duration.ZERO);
        }

        @Override
        public void stream(String agentName, String skill, Map<String, Object> args,
                           Consumer<String> onToken, Runnable onComplete) {
            throw new UnsupportedOperationException("a gather never streams");
        }

        @Override
        public boolean isAvailable() {
            return true;
        }
    }

    /** A plain fleet over {@code transport}'s agents, bounded by {@code maxParallel}. */
    static DefaultAgentFleet fleet(ScriptedTransport transport, int maxParallel,
                                   String... agents) {
        var proxies = new LinkedHashMap<String, AgentProxy>();
        for (var name : agents) {
            proxies.put(name, new DefaultAgentProxy(name, "1.0.0", 1, true, 0, transport,
                    List.of(), AgentLimits.withTimeout(Duration.ofSeconds(60))));
        }
        return new DefaultAgentFleet(proxies, List.of(),
                DefaultAgentFleet.DEFAULT_PARALLEL_TIMEOUT_MS, List.of(), maxParallel);
    }

    /** Runs {@code gather} on its own thread so the test can drive the agents meanwhile. */
    static CompletableFuture<Gathered> async(Supplier<Gathered> gather) {
        var future = new CompletableFuture<Gathered>();
        Thread.ofVirtual().name("gather-test").start(() -> {
            try {
                future.complete(gather.get());
            } catch (RuntimeException | Error e) {
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    static Gathered await(CompletableFuture<Gathered> gathered) throws Exception {
        return gathered.get(10, TimeUnit.SECONDS);
    }
}
