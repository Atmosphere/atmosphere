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

import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A resume refused because a park holds the run, for a run this node does
 * not hold: it is looked at as a fire of its timer would, in case the timer
 * was lost. A question still waiting is restored here, its timer armed at its
 * deadline; what cannot be done now is left to the timer as it was armed, so
 * resumes refused over and over never push the timer later.
 */
class ParkResumeRefusedTest {

    private static final String PATH = "/ai/park";

    @AfterEach
    void tearDown() {
        DurableRunSpineHolder.reset();
    }

    /** An in-memory journal the reconcile pass finds nothing in, so only the refused resume acts. */
    private static final class Journal extends ForwardingJournal {
        final AtomicInteger claims = new AtomicInteger();
        final InMemoryEffectJournal memory;

        Journal() {
            this(new InMemoryEffectJournal());
        }

        private Journal(InMemoryEffectJournal memory) {
            super(memory);
            this.memory = memory;
        }

        @Override
        public boolean claimLease(String runId, String owner, Duration ttl) {
            if ("node".equals(owner)) {
                claims.incrementAndGet();
            }
            return super.claimLease(runId, owner, ttl);
        }

        @Override
        public boolean supportsCommitIfPending() {
            return true;
        }

        @Override
        public boolean commitIfPending(String runId, String idempotencyKey, String resultPayload) {
            return memory.commitIfPending(runId, idempotencyKey, resultPayload);
        }

        @Override
        public boolean listsPendingSteps() {
            return true;
        }

        @Override
        public PendingPage pendingSteps(EffectKind kind, int limit, PendingCursor after) {
            return new PendingPage(List.of(), null);
        }
    }

    /** A run of alice parked on a question; returns the question's step key. */
    private static String parked(EffectJournal journal, String runId, Instant deadline) {
        var prompt = EffectKeys.promptInput(runId);
        journal.appendPending(runId, EffectKind.PROMPT_INPUT, prompt, "prompt");
        journal.commit(runId, prompt, PromptSeeds.serialize(
                new EffectRecord.PromptSeed("order", "conn-1", "conv-1", "alice", PATH, null, null)));
        var step = EffectKeys.humanInput(runId, "confirm", "alice", 0);
        journal.appendPending(runId, EffectKind.HUMAN_INPUT, step, "question");
        var park = EffectKeys.humanInputPark(step);
        journal.appendPending(runId, EffectKind.HUMAN_INPUT, park, "park");
        journal.commit(runId, park, new ParkRecord("hin_000000000000000000000001", deadline).encode());
        return step;
    }

    private static DurableRuns runs(EffectJournal journal, Timers timers, Driver driver) {
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        runs.install(new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMinutes(1), true), "node"));
        runs.installParkTimers(timers);
        runs.registerParkDriver(PATH, driver);
        return runs;
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    @Test
    void aRefusedResumeOfAQuestionStillWaitingRestoresItHereArmedAtItsDeadline() throws Exception {
        var journal = new Journal();
        var deadline = Instant.now().plus(Duration.ofHours(1)).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        parked(journal, "r1", deadline);
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver);

        runs.parkWakes().resumeRefused("r1");

        await(() -> !driver.drives.isEmpty(), "the run is driven again here");
        assertEquals(List.of("r1:restore"), driver.drives, "restored, to ask its question again");
        assertEquals("arm:r1@" + deadline, timers.calls.get(0), "armed at its deadline: " + timers.calls);
    }

    @Test
    void aResumeOfAnotherPrincipalsParkedRunIsRefusedAndLeavesItAsItWas() throws Exception {
        var journal = new Journal();
        parked(journal, "r1", Instant.now().plus(Duration.ofHours(1)));
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver);

        // mallory is not the run's principal (alice) and reconnects with its id.
        var status = runs.resumer().resume("r1", "mallory", List.of(), null, null, new CapturingRunSession("r1"));
        Thread.sleep(200);

        assertEquals(DurableRunResumer.Status.REFUSED, status, "a requester other than the run's principal");
        assertTrue(driver.drives.isEmpty(), "nothing restored: " + driver.drives);
        assertEquals(List.of(), timers.calls, "no timer armed");
        assertFalse(runs.parkedRuns().holds("r1"), "nothing held");
        assertEquals(0, journal.claims.get(), "no lease taken");

        // The control: its principal is declined as parked, and the run restored here.
        var owner = runs.resumer().resume("r1", "alice", List.of(), null, null, new CapturingRunSession("r1"));
        assertEquals(DurableRunResumer.Status.NOT_FOUND, owner);
        await(() -> !driver.drives.isEmpty(), "the run is driven again here");
        assertEquals(List.of("r1:restore"), driver.drives);
    }

    @Test
    void aRefusedResumeThatCannotEndTheQuestionNowLeavesItsTimerAsItWas() throws Exception {
        var journal = new Journal();
        var step = parked(journal, "r1", Instant.now().minus(Duration.ofMinutes(1)));
        assertTrue(journal.claimLease("r1", "other", Duration.ofMinutes(1)), "another node drives the run");
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver);

        for (var i = 0; i < 3; i++) {
            var claimed = journal.claims.get();
            runs.parkWakes().resumeRefused("r1");
            await(() -> journal.claims.get() > claimed && !runs.parkedRuns().holds("r1"),
                    "its expiry is tried, and the run let go");
        }

        assertEquals(List.of(), timers.calls, "its timer is neither armed again nor pushed later");
        assertTrue(journal.lookupCommitted("r1", step).isEmpty(), "nothing recorded");
        assertTrue(driver.drives.isEmpty());
    }

    @Test
    void aRefusedResumeOfARunHeldHereChangesNothing() {
        var journal = new Journal();
        parked(journal, "r1", Instant.now().plus(Duration.ofHours(1)));
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver);
        assertTrue(runs.parkedRuns().hold("r1", ParkedRuns.State.PARKED, PATH, null, null, null));

        runs.parkWakes().resumeRefused("r1");

        assertEquals(0, journal.claims.get());
        assertEquals(List.of(), timers.calls);
        assertTrue(driver.drives.isEmpty());
        assertEquals(ParkedRuns.State.PARKED, runs.parkedRuns().state("r1").orElseThrow());
        assertFalse(timers.armed.containsKey("r1"));
    }

    private static final class Timers implements ParkTimers {
        final ConcurrentHashMap<String, Armed> armed = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        public void arm(String runId, String endpointPath, Instant fireAt) {
            calls.add("arm:" + runId + "@" + fireAt);
            armed.put(runId, new Armed(runId, endpointPath, fireAt, 0));
        }

        @Override
        public void rearm(Armed fired, Instant fireAt) {
            calls.add("rearm:" + fired.runId() + "@" + fireAt);
            armed.put(fired.runId(), new Armed(fired.runId(), fired.endpointPath(), fireAt, fired.attempt() + 1));
        }

        @Override
        public boolean cancel(String runId) {
            calls.add("cancel:" + runId);
            return armed.remove(runId) != null;
        }

        @Override
        public boolean running() {
            return true;
        }

        @Override
        public void onFire(Consumer<Armed> handler) {
        }
    }

    /** An endpoint that records the drives asked of it and starts none. */
    private static final class Driver implements ParkDriver {
        final List<String> drives = new CopyOnWriteArrayList<>();

        @Override
        public boolean drive(DurableRunContext context, EffectRecord.PromptSeed seed, String requestId,
                             boolean restore, Consumer<DriveEnd> ended) {
            drives.add(context.runId() + (restore ? ":restore" : ":wake"));
            return false;
        }

        @Override
        public boolean drivenElsewhere(String runId, boolean restore) {
            return false;
        }

        @Override
        public void forget(String runId) {
        }
    }
}
