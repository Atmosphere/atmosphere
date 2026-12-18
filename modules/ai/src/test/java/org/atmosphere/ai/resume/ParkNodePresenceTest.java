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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The parks of a journal several nodes share, seen from one node: a run
 * parked by another node that is alive is left to that node by the reconcile
 * pass (not held, its timer not armed, its body not driven, no place taken
 * under this node's cap), and restored here once that node is gone; a park
 * that names no node, or a node that is gone, is restored as it always was.
 * This node announces itself while its park timers run and withdraws on
 * their removal; a wake decided on for a run driven to its end since is
 * dropped once its lease is claimed.
 */
class ParkNodePresenceTest {

    private static final String PATH = "/ai/park";
    private static final String SELF = "node-b";

    private final List<DurableRunSpine> spines = new ArrayList<>();

    @AfterEach
    void tearDown() {
        spines.forEach(DurableRunSpine::close);
        DurableRunSpineHolder.reset();
    }

    /** An in-memory journal that keeps the presence of nodes, as a shared journal does. */
    private static final class SharedJournal extends ForwardingJournal {
        final InMemoryEffectJournal memory;
        final Map<String, Boolean> alive = new ConcurrentHashMap<>();
        final List<String> presence = new CopyOnWriteArrayList<>();

        SharedJournal() {
            this(new InMemoryEffectJournal());
        }

        private SharedJournal(InMemoryEffectJournal memory) {
            super(memory);
            this.memory = memory;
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
            return memory.pendingSteps(kind, limit, after);
        }

        @Override
        public boolean listsCommittedSteps() {
            return true;
        }

        @Override
        public PendingPage committedSteps(EffectKind kind, int limit, PendingCursor after) {
            return memory.committedSteps(kind, limit, after);
        }

        @Override
        public boolean tracksNodes() {
            return true;
        }

        @Override
        public void announceNode(String owner, Duration ttl) {
            presence.add("announce:" + owner + ":" + ttl);
            alive.put(owner, true);
        }

        @Override
        public boolean isNodeAlive(String owner) {
            return alive.getOrDefault(owner, false);
        }

        @Override
        public void withdrawNode(String owner) {
            presence.add("withdraw:" + owner);
            alive.put(owner, false);
        }
    }

    /** A run of alice parked on a question by {@code owner} ({@code null}: a record naming no node). */
    private static String parked(EffectJournal journal, String runId, String owner, Instant deadline) {
        var prompt = EffectKeys.promptInput(runId);
        journal.appendPending(runId, EffectKind.PROMPT_INPUT, prompt, "prompt");
        journal.commit(runId, prompt, PromptSeeds.serialize(
                new EffectRecord.PromptSeed("order", "conn-1", "conv-1", "alice", PATH, null, null)));
        var step = EffectKeys.humanInput(runId, "confirm", "alice", 0);
        journal.appendPending(runId, EffectKind.HUMAN_INPUT, step, "question");
        var park = EffectKeys.humanInputPark(step);
        journal.appendPending(runId, EffectKind.HUMAN_INPUT, park, "park");
        journal.commit(runId, park, new ParkRecord("hin_000000000000000000000001", deadline, owner).encode());
        return step;
    }

    private DurableRuns runs(EffectJournal journal, Timers timers, Driver driver, Duration leaseTtl) {
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        var spine = new DurableRunSpine(journal, new DurableRunConfig(true, leaseTtl, true), SELF, null,
                (tick, period) -> () -> { });
        spines.add(spine);
        runs.install(spine);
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

    /** Run reconcile passes until {@code condition} holds: a pass already running makes one return at once. */
    private static void reconcileUntil(DurableRuns runs, BooleanSupplier condition, String what)
            throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            runs.parkWakes().reconcile();
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    @Test
    void aRunParkedByAnotherLiveNodeIsLeftToItAndRestoredHereOnceThatNodeIsGone() throws Exception {
        var journal = new SharedJournal();
        journal.alive.put("node-a", true);
        var deadline = Instant.now().plus(Duration.ofHours(1));
        parked(journal, "r-live", "node-a", deadline);
        parked(journal, "r-gone", "node-gone", deadline);
        parked(journal, "r-unnamed", null, deadline);
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver, Duration.ofMinutes(1));

        // The control: a park naming a node that is gone, or none, is restored here.
        reconcileUntil(runs, () -> driver.drives.containsAll(List.of("r-gone:restore", "r-unnamed:restore")),
                "the orphaned parks are restored here: " + driver.drives);
        runs.parkWakes().reconcile();

        assertFalse(driver.drives.contains("r-live:restore"), "not driven here: " + driver.drives);
        assertFalse(runs.parkedRuns().holds("r-live"), "not held here");
        assertFalse(timers.armed.containsKey("r-live"), "its timer not armed here: " + timers.calls);

        // Node A stops renewing its presence (it crashed): the next pass restores its run here.
        journal.alive.put("node-a", false);
        reconcileUntil(runs, () -> driver.drives.contains("r-live:restore"), "restored once node A is gone");
        assertEquals(1, driver.drives.stream().filter("r-live:restore"::equals).count(), driver.drives.toString());
        assertTrue(timers.armed.containsKey("r-live"), "its timer armed here");
    }

    @Test
    void theParksOfAnotherLiveNodeTakeNoPlaceUnderThisNodesCap() throws Exception {
        var journal = new SharedJournal();
        journal.alive.put("node-a", true);
        var deadline = Instant.now().plus(Duration.ofHours(1));
        for (var i = 0; i < 3; i++) {
            parked(journal, "r-" + i, "node-a", deadline);
        }
        parked(journal, "r-control", "node-gone", deadline);
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver, Duration.ofMinutes(1));
        runs.parkedRuns().resize(2);

        reconcileUntil(runs, () -> driver.drives.contains("r-control:restore"), "the control run is restored");
        runs.parkWakes().reconcile();

        assertEquals(1, runs.parkedRuns().count(), "only the control run is held: " + runs.parkedRuns().list());
        assertTrue(runs.parkedRuns().reserve("own-run", PATH, null),
                "this node's own question still parks under its cap");
        assertEquals(List.of("r-control:restore"), driver.drives);
    }

    @Test
    void theNodeAnnouncesItselfRenewsItAndWithdrawsWhenItsParkTimersStop() throws Exception {
        var journal = new SharedJournal();
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver, Duration.ofMillis(600));

        assertEquals("announce:" + SELF + ":PT0.6S", journal.presence.get(0),
                "announced for the lease time as the park timers start: " + journal.presence);
        await(() -> journal.presence.stream().filter(call -> call.startsWith("announce:")).count() >= 3,
                "renewed every third of the lease time: " + journal.presence);
        assertTrue(journal.isNodeAlive(SELF));

        assertTrue(runs.uninstallParkTimers(timers));

        assertFalse(journal.isNodeAlive(SELF), "withdrawn as the park timers stop: " + journal.presence);
        var calls = journal.presence.size();
        Thread.sleep(500);
        assertEquals(calls, journal.presence.size(), "no renewal after the withdrawal: " + journal.presence);
    }

    @Test
    void aJournalThatKeepsNoPresenceSeesNoNodeAliveAndRestoresEveryPark() throws Exception {
        var journal = new ForwardingJournalWithSteps();
        var deadline = Instant.now().plus(Duration.ofHours(1));
        parked(journal, "r-1", "node-a", deadline);
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver, Duration.ofMinutes(1));

        reconcileUntil(runs, () -> driver.drives.contains("r-1:restore"),
                "a single-node journal restores the parks of any earlier owner, as before");
    }

    @Test
    void aWakeOfARunDrivenToItsEndSinceIsDroppedAndItsLeaseGivenBack() throws Exception {
        var journal = new SharedJournal();
        var step = parked(journal, "r-done", SELF, Instant.now().plus(Duration.ofHours(1)));
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver, Duration.ofMinutes(1));
        // A wake is decided on here; meanwhile the run is answered, driven to its
        // end and retained on another node sharing the journal.
        assertTrue(runs.parkedRuns().hold("r-done", ParkedRuns.State.WAKING, PATH, null,
                "hin_000000000000000000000001", Instant.now().plus(Duration.ofHours(1))));
        assertTrue(journal.commitIfPending("r-done", step, "{\"answer\":\"ship\"}"));
        var closed = EffectKeys.humanInputParkClosed(step);
        journal.appendPending("r-done", EffectKind.HUMAN_INPUT, closed, "closed");
        journal.commit("r-done", closed, "{}");
        journal.markTerminal("r-done", EffectStatus.COMMITTED);

        runs.parkWakes().wake("r-done");

        await(() -> !runs.parkedRuns().holds("r-done"), "its hold is dropped");
        assertEquals(List.of(), driver.drives, "its body is not driven again");
        assertTrue(journal.claimLease("r-done", "node-c", Duration.ofMinutes(1)), "its lease was given back");
        assertTrue(timers.calls.contains("cancel:r-done"), "its timer is cancelled: " + timers.calls);
    }

    /** An in-memory journal that lists its steps and keeps no presence (the SPI defaults). */
    private static final class ForwardingJournalWithSteps extends ForwardingJournal {
        final InMemoryEffectJournal memory;

        ForwardingJournalWithSteps() {
            this(new InMemoryEffectJournal());
        }

        private ForwardingJournalWithSteps(InMemoryEffectJournal memory) {
            super(memory);
            this.memory = memory;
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
            return memory.pendingSteps(kind, limit, after);
        }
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

    /** An endpoint that records the drives asked of it and starts each, never ending it: the run stays held. */
    private static final class Driver implements ParkDriver {
        final List<String> drives = new CopyOnWriteArrayList<>();

        @Override
        public boolean drive(DurableRunContext context, EffectRecord.PromptSeed seed, String requestId,
                             boolean restore, Consumer<DriveEnd> ended) {
            drives.add(context.runId() + (restore ? ":restore" : ":wake"));
            return true;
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
