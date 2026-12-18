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

import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DetachedEffectJournalTest {

    /** Stands for a transaction bound to the calling thread, as JTA binds one. */
    private static final ThreadLocal<String> TRANSACTION = new ThreadLocal<>();

    @Test
    void everyMethodOfTheJournalIsItsOwnSoNoneRunsOnTheCallersThreadThroughADefault() {
        var missing = new ArrayList<String>();
        for (var method : EffectJournal.class.getMethods()) {
            if (Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            try {
                DetachedEffectJournal.class.getDeclaredMethod(method.getName(), method.getParameterTypes());
            } catch (NoSuchMethodException e) {
                missing.add(method.toString());
            }
        }
        assertEquals(List.of(), missing, "a default method inherited would call the journal from the caller's "
                + "thread, or skip the wrapped journal's own implementation");
    }

    @Test
    void everyCallReachesTheJournalOutsideTheCallersThreadContext() {
        var seen = new ArrayList<String>();
        var callers = new ArrayList<Thread>();
        var recording = (EffectJournal) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {EffectJournal.class}, (proxy, method, args) -> {
                    seen.add(method.getName() + "=" + TRANSACTION.get());
                    callers.add(Thread.currentThread());
                    return switch (method.getName()) {
                        case "appendPending" -> 7L;
                        case "claimLease", "isNodeAlive" -> true;
                        case "fold" -> List.of();
                        default -> null;
                    };
                });
        var journal = new DetachedEffectJournal(recording);
        TRANSACTION.set("tx-1");
        try {
            assertEquals(7L, journal.appendPending("r1", EffectKind.TOOL_CALL, "k1", "d"));
            journal.commit("r1", "k1", "ok");
            assertTrue(journal.claimLease("r1", "node", Duration.ofMinutes(1)));
            journal.announceNode("node", Duration.ofMinutes(1));
            assertTrue(journal.isNodeAlive("node"));
            assertEquals(List.of(), journal.fold("r1"));
        } finally {
            TRANSACTION.remove();
        }
        assertEquals(List.of("appendPending=null", "commit=null", "claimLease=null", "announceNode=null",
                "isNodeAlive=null", "fold=null"), seen);
        for (var caller : callers) {
            assertNotSame(Thread.currentThread(), caller);
        }
    }

    @Test
    void whatTheJournalThrowsIsThrownAsItWas() {
        var refused = new IllegalStateException("lease lost");
        var broken = new AssertionError("broken");
        var failing = (EffectJournal) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {EffectJournal.class}, (proxy, method, args) -> {
                    if ("commit".equals(method.getName())) {
                        throw refused;
                    }
                    throw broken;
                });
        var journal = new DetachedEffectJournal(failing);
        assertSame(refused, assertThrows(IllegalStateException.class, () -> journal.commit("r1", "k1", "ok")));
        assertSame(broken, assertThrows(AssertionError.class, () -> journal.fold("r1")));
    }

    @Test
    void anInterruptedCallerWaitsForTheCallAndKeepsItsInterrupt() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new AtomicBoolean();
        var slow = (EffectJournal) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {EffectJournal.class}, (proxy, method, args) -> {
                    entered.countDown();
                    release.await();
                    finished.set(true);
                    return null;
                });
        var journal = new DetachedEffectJournal(slow);
        var returnedAfterFinish = new AtomicReference<Boolean>();
        var interruptKept = new AtomicReference<Boolean>();
        var caller = Thread.ofVirtual().start(() -> {
            journal.commit("r1", "k1", "ok");
            returnedAfterFinish.set(finished.get());
            interruptKept.set(Thread.currentThread().isInterrupted());
        });
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        caller.interrupt();
        Thread.sleep(50);
        assertNull(returnedAfterFinish.get(), "the interrupted caller still waits for the write");
        release.countDown();
        caller.join(5_000);
        assertFalse(caller.isAlive());
        assertEquals(Boolean.TRUE, returnedAfterFinish.get());
        assertEquals(Boolean.TRUE, interruptKept.get());
    }

    @Test
    void closingClosesTheJournalItWraps() throws Exception {
        var closed = new AtomicBoolean();
        new DetachedEffectJournal(new ClosingJournal(closed)).close();
        assertTrue(closed.get());
        new DetachedEffectJournal(new InMemoryEffectJournal()).close();
    }

    private static final class ClosingJournal implements EffectJournal, AutoCloseable {
        private final EffectJournal journal = new InMemoryEffectJournal();
        private final AtomicBoolean closed;

        ClosingJournal(AtomicBoolean closed) {
            this.closed = closed;
        }

        @Override
        public void close() {
            closed.set(true);
        }

        @Override
        public long appendPending(String runId, EffectKind kind, String idempotencyKey, String requestDigest) {
            return journal.appendPending(runId, kind, idempotencyKey, requestDigest);
        }

        @Override
        public void commit(String runId, String idempotencyKey, String resultPayload) {
            journal.commit(runId, idempotencyKey, resultPayload);
        }

        @Override
        public void markFailed(String runId, String idempotencyKey, String reason) {
            journal.markFailed(runId, idempotencyKey, reason);
        }

        @Override
        public java.util.Optional<EffectRecord> lookupCommitted(String runId, String idempotencyKey) {
            return journal.lookupCommitted(runId, idempotencyKey);
        }

        @Override
        public List<EffectRecord> fold(String runId) {
            return journal.fold(runId);
        }

        @Override
        public boolean claimLease(String runId, String owner, Duration ttl) {
            return journal.claimLease(runId, owner, ttl);
        }

        @Override
        public void releaseLease(String runId, String owner) {
            journal.releaseLease(runId, owner);
        }

        @Override
        public void markTerminal(String runId, EffectStatus terminal) {
            journal.markTerminal(runId, terminal);
        }

        @Override
        public void removeRun(String runId) {
            journal.removeRun(runId);
        }

        @Override
        public boolean durable() {
            return false;
        }

        @Override
        public String name() {
            return "closing";
        }

        @Override
        public int maxEffectsPerRun() {
            return journal.maxEffectsPerRun();
        }
    }
}
