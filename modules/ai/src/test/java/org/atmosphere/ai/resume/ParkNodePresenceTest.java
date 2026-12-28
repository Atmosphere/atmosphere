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
    private static class SharedJournal extends ForwardingJournal {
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

    private DurableRuns runs(EffectJournal journal, Timers timers, ParkDriver driver, Duration leaseTtl) {
        return runs(journal, timers, driver, leaseTtl, SELF);
    }

    private DurableRuns runs(EffectJournal journal, Timers timers, ParkDriver driver, Duration leaseTtl,
                             String owner) {
        var runs = DurableRuns.of(new AtmosphereFramework().getAtmosphereConfig());
        var spine = new DurableRunSpine(journal, new DurableRunConfig(true, leaseTtl, true), owner, null,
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
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver, Duration.ofMinutes(1));
        // A wake is decided on here; meanwhile the run is answered, driven to its
        // end and retained on another node sharing the journal.
        assertTrue(runs.parkedRuns().hold("r-done", ParkedRuns.State.WAKING, PATH, null,
                "hin_000000000000000000000001", Instant.now().plus(Duration.ofHours(1))));
        // The park is written once the run is held here: the pass the park timers start
        // on their own thread leaves a run held here alone, while a park it found unheld
        // it would hold itself.
        var step = parked(journal, "r-done", SELF, Instant.now().plus(Duration.ofHours(1)));
        assertTrue(journal.commitIfPending("r-done", step, "{\"answer\":\"ship\"}"));
        var closed = EffectKeys.humanInputParkClosed(step);
        journal.appendPending("r-done", EffectKind.HUMAN_INPUT, closed, "closed");
        journal.commit("r-done", closed, "{}");
        journal.markTerminal("r-done", EffectStatus.COMMITTED);

        runs.parkWakes().wake("r-done");

        await(() -> !runs.parkedRuns().holds("r-done"), "its hold is dropped");
        assertEquals(List.of(), driver.drives, "its body is not driven again");
        assertTrue(journal.claimLease("r-done", "node-c", Duration.ofMinutes(1)), "its lease was given back");
        await(() -> timers.calls.contains("cancel:r-done"), "its timer is cancelled: " + timers.calls);
    }

    @Test
    void theParkTimersOfAnApplicationWithTheClusterRelayOnHearAnswersGivenOnAnotherNode() {
        var config = new AtmosphereFramework().getAtmosphereConfig();
        var runs = DurableRuns.of(config);
        var spine = new DurableRunSpine(new SharedJournal(), new DurableRunConfig(true, Duration.ofMinutes(1), true),
                SELF, null, (tick, period) -> () -> { });
        spines.add(spine);
        runs.install(spine);
        var timers = new Timers();
        var relay = org.atmosphere.ai.human.ClusterHumanInputRelay.class.getName();

        // Installed before the host attached the application's AI environment:
        // nothing is installed, or remembered, and no environment is attached.
        runs.installParkTimers(timers);
        assertEquals(null, config.properties().get(relay), "nothing remembered before the host set up");
        assertTrue(org.atmosphere.ai.AiEnvironment.find(config).isEmpty(), "no environment attached by it");

        org.atmosphere.ai.AiEnvironment.create(config,
                key -> org.atmosphere.ai.AiConfig.APPROVAL_CLUSTER_RELAY_PROPERTY.equals(key) ? "true" : null);
        runs.parkWakes().reconcile();

        assertTrue(config.properties().get(relay) instanceof org.atmosphere.ai.human.ClusterHumanInputRelay,
                "the next pass installed it, with no request to an endpoint");
        assertTrue(runs.uninstallParkTimers(timers));
    }

    @Test
    void aRefusedResumeOfARunParkedByAnotherLiveNodeLeavesItToThatNode() throws Exception {
        var journal = new SharedJournal();
        journal.alive.put("node-a", true);
        parked(journal, "r-a", "node-a", Instant.now().plus(Duration.ofHours(1)));
        parked(journal, "r-gone", "node-gone", Instant.now().plus(Duration.ofHours(1)));
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver, Duration.ofMinutes(1));

        // The control: a refused resume of a run whose node is gone restores it here.
        runs.parkWakes().resumeRefused("r-gone");
        await(() -> driver.drives.contains("r-gone:restore"), "the orphaned run is restored: " + driver.drives);

        runs.parkWakes().resumeRefused("r-a");
        Thread.sleep(200);
        assertFalse(driver.drives.contains("r-a:restore"), "not driven here: " + driver.drives);
        assertFalse(runs.parkedRuns().holds("r-a"), "not held here");
        assertTrue(journal.claimLease("r-a", "probe", Duration.ofMillis(1)), "its lease was not taken");
    }

    @Test
    void aTimerFireOfARunHeldHereButParkedSinceByAnotherLiveNodeLetsGoOfIt() throws Exception {
        var journal = new SharedJournal();
        journal.alive.put("node-a", true);
        var deadline = Instant.now().plus(Duration.ofHours(1));
        parked(journal, "r-moved", "node-a", deadline);
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver, Duration.ofMinutes(1));
        assertTrue(runs.parkedRuns().hold("r-moved", ParkedRuns.State.PARKED, PATH, null,
                "hin_000000000000000000000001", deadline));

        runs.parkWakes().fired(new ParkTimers.Armed("r-moved", PATH, Instant.now(), 0));

        await(() -> !runs.parkedRuns().holds("r-moved"), "its hold here is let go of");
        assertEquals(List.of(), driver.drives);
        await(() -> timers.calls.contains("cancel:r-moved"), "its timer here is cancelled: " + timers.calls);
    }

    @Test
    void theReconcilePassLetsGoOfARunHeldHereThatAnotherLiveNodeParkedSince() throws Exception {
        var journal = new SharedJournal();
        journal.alive.put("node-a", true);
        var deadline = Instant.now().plus(Duration.ofHours(1));
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver, Duration.ofMinutes(1));
        runs.parkedRuns().resize(1);
        assertTrue(runs.parkedRuns().hold("r-moved", ParkedRuns.State.PARKED, PATH, null,
                "hin_000000000000000000000001", deadline));
        // The park is written once the run is held here: the pass the park timers start
        // on their own thread leaves a run held here alone, while a park it found unheld
        // it would hold itself.
        parked(journal, "r-moved", "node-a", deadline);
        parked(journal, "r-mine", SELF, deadline);

        reconcileUntil(runs, () -> !runs.parkedRuns().holds("r-moved"), "its hold here is let go of");

        await(() -> timers.calls.contains("cancel:r-moved"), "its timer here is cancelled: " + timers.calls);
        assertFalse(driver.drives.contains("r-moved:restore"), driver.drives.toString());
        reconcileUntil(runs, () -> driver.drives.contains("r-mine:restore"),
                "its place under the cap is free again, for this node's own park: " + driver.drives);
    }

    @Test
    void ofTwoNodesRestoringTheSameRunAtOnceOnlyOneDrivesIt() throws Exception {
        var journal = new SharedJournal();
        journal.alive.put("node-a", true);
        journal.alive.put(SELF, true);
        var deadline = Instant.now().plus(Duration.ofHours(1));
        var step = EffectKeys.humanInput("r-both", "confirm", "alice", 0);
        var drivers = new ArrayList<ParkingDriver>();
        var nodes = new ArrayList<DurableRuns>();
        for (var owner : List.of("node-a", SELF)) {
            var driver = new ParkingDriver(journal, step);
            drivers.add(driver);
            nodes.add(runs(journal, new Timers(), driver, Duration.ofMinutes(1), owner));
        }
        // Both passed their reconcile pass before either drove the run.
        for (var node : nodes) {
            assertTrue(node.parkedRuns().hold("r-both", ParkedRuns.State.RESTORING, PATH, null,
                    "hin_000000000000000000000001", deadline));
        }
        // The park is written once the run is held here: the pass the park timers start
        // on their own thread leaves a run held here alone, while a park it found unheld
        // it would hold itself.
        // A park naming no node, or one that is gone: both nodes may restore it.
        assertEquals(step, parked(journal, "r-both", null, deadline));

        nodes.get(0).parkWakes().wake("r-both");
        await(() -> drivers.get(0).drives.size() == 1, "node A drives it and parks it again as its own");
        nodes.get(1).parkWakes().wake("r-both");
        await(() -> !nodes.get(1).parkedRuns().holds("r-both"), "node B lets go of it");

        assertEquals(List.of(), drivers.get(1).drives, "node B does not drive it again");
        assertTrue(journal.claimLease("r-both", "probe", Duration.ofMillis(1)), "node B gave its lease back");
    }

    @Test
    void theHeartbeatKeepsRenewingThroughAnErrorAndOnlyItsStopEndsIt() throws Exception {
        var journal = new SharedJournal() {
            final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

            @Override
            public void announceNode(String owner, Duration ttl) {
                if (calls.incrementAndGet() == 2) {
                    throw new AssertionError("an Error in the journal");
                }
                super.announceNode(owner, ttl);
            }
        };
        var timers = new Timers();
        var runs = runs(journal, timers, new Driver(), Duration.ofMillis(600));

        await(() -> journal.calls.get() >= 4, "renewed after the Error: " + journal.calls.get());
        assertTrue(runs.uninstallParkTimers(timers));
        assertFalse(journal.isNodeAlive(SELF));
    }

    @Test
    void aRenewalThatBlocksInTheJournalNeitherBlocksTheStopNorOutlivesIt() throws Exception {
        var block = new java.util.concurrent.CountDownLatch(1);
        var blocked = new java.util.concurrent.CountDownLatch(1);
        var journal = new SharedJournal() {
            final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

            @Override
            public void announceNode(String owner, Duration ttl) {
                if (calls.incrementAndGet() == 2) {
                    blocked.countDown();
                    try {
                        block.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                super.announceNode(owner, ttl);
            }
        };
        var timers = new Timers();
        var runs = runs(journal, timers, new Driver(), Duration.ofMillis(600));
        assertTrue(blocked.await(10, java.util.concurrent.TimeUnit.SECONDS), "a renewal blocks in the journal");

        var stop = Thread.ofVirtual().start(() -> runs.uninstallParkTimers(timers));
        stop.join(Duration.ofSeconds(5));
        assertFalse(stop.isAlive(), "the stop does not wait for the blocked renewal");
        assertFalse(journal.isNodeAlive(SELF), "withdrawn");

        block.countDown();
        await(() -> journal.presence.get(journal.presence.size() - 1).equals("withdraw:" + SELF),
                "the renewal that landed after the stop is withdrawn again: " + journal.presence);
        assertFalse(journal.isNodeAlive(SELF));
    }

    @Test
    void aRunGivenUpOnHereWhileAnotherLiveNodeParkedItIsLeftToThatNode() throws Exception {
        var refused = new java.util.concurrent.atomic.AtomicInteger();
        var reparked = new java.util.concurrent.atomic.AtomicBoolean();
        var ended = new CopyOnWriteArrayList<String>();
        var question = new java.util.concurrent.atomic.AtomicReference<String>();
        var journal = new SharedJournal() {
            @Override
            public boolean claimLease(String runId, String owner, Duration ttl) {
                if ("r-given".equals(runId) && SELF.equals(owner)
                        && refused.get() == ParkWakes.MAX_FAILED_STARTS && reparked.compareAndSet(false, true)) {
                    // Its last wake refused, this node claims the run's lease to end it:
                    // node A, alive, restored the run and parked it again as its own just before.
                    var park = EffectKeys.humanInputPark(question.get());
                    var record = ParkRecord.decode(lookupCommitted(runId, park).orElseThrow().resultPayload());
                    commit(runId, park, record.withOwner("node-a").encode());
                }
                return super.claimLease(runId, owner, ttl);
            }

            @Override
            public void markTerminal(String runId, EffectStatus terminal) {
                ended.add(runId + ":" + terminal);
                super.markTerminal(runId, terminal);
            }
        };
        journal.alive.put("node-a", true);
        var driver = new Driver() {
            @Override
            public boolean drive(DurableRunContext context, EffectRecord.PromptSeed seed, String requestId,
                                 boolean restore, Consumer<DriveEnd> end) {
                refused.incrementAndGet();
                return false;
            }
        };
        var timers = new Timers();
        var runs = runs(journal, timers, driver, Duration.ofMinutes(1));
        var deadline = Instant.now().plus(Duration.ofHours(1));
        assertTrue(runs.parkedRuns().hold("r-given", ParkedRuns.State.WAKING, PATH, null,
                "hin_000000000000000000000001", deadline));
        question.set(parked(journal, "r-given", SELF, deadline));

        // Its wake fails to start, again and again, until the run is to be finished as failed.
        for (var i = 1; i <= ParkWakes.MAX_FAILED_STARTS; i++) {
            var failures = i;
            if (failures > 1) {
                // Woken again, as an answer would.
                assertTrue(runs.parkedRuns().transition("r-given", ParkedRuns.State.PARKED,
                        ParkedRuns.State.WAKING));
            }
            runs.parkWakes().wake("r-given");
            await(() -> refused.get() == failures, "wake " + failures + " is refused");
            if (failures < ParkWakes.MAX_FAILED_STARTS) {
                await(() -> timers.calls.stream().filter(call -> call.startsWith("arm:r-given")).count() >= failures
                        && journal.claimLease("r-given", "probe", Duration.ofMillis(1)),
                        "wake " + failures + " was counted and its lease given back");
                Thread.sleep(5);
            }
        }

        await(reparked::get, "this node claims the lease to end the run");
        await(() -> !runs.parkedRuns().holds("r-given"), "its hold here is let go of");
        assertEquals(List.of(), ended, "not finished as failed: node A holds it");
        assertEquals("node-a", ParkRecord.scan(journal.fold("r-given")).orElseThrow().record().owner());
    }

    @Test
    void aWithdrawalLandingAfterTheTimersStartedAgainLeavesTheNodePresent() throws Exception {
        var withdrawing = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var journal = new SharedJournal() {
            final java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);

            @Override
            public void withdrawNode(String owner) {
                if (first.compareAndSet(true, false)) {
                    withdrawing.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                super.withdrawNode(owner);
            }
        };
        var timers = new Timers();
        var runs = runs(journal, timers, new Driver(), Duration.ofMinutes(1));
        assertTrue(journal.isNodeAlive(SELF));

        // The park timers stop, their withdrawal slow; they start again meanwhile.
        var stop = Thread.ofVirtual().start(() -> runs.uninstallParkTimers(timers));
        assertTrue(withdrawing.await(10, java.util.concurrent.TimeUnit.SECONDS));
        var again = new Timers();
        runs.installParkTimers(again);
        release.countDown();
        stop.join(Duration.ofSeconds(10));

        await(() -> journal.isNodeAlive(SELF), "present again: " + journal.presence);
        assertTrue(journal.isNodeAlive(SELF), "the stale withdrawal does not remove the restarted presence: "
                + journal.presence);
        assertTrue(runs.uninstallParkTimers(again));
        assertFalse(journal.isNodeAlive(SELF));
    }

    @Test
    void aRenewalThatFailsOnceWrittenAfterTheStopIsWithdrawnAgain() throws Exception {
        var block = new java.util.concurrent.CountDownLatch(1);
        var blocked = new java.util.concurrent.CountDownLatch(1);
        var journal = new SharedJournal() {
            final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

            @Override
            public void announceNode(String owner, Duration ttl) {
                if (calls.incrementAndGet() == 2) {
                    blocked.countDown();
                    try {
                        block.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    // Written, then the call fails all the same (its commit acknowledgement lost).
                    super.announceNode(owner, ttl);
                    throw new IllegalStateException("connection reset");
                }
                super.announceNode(owner, ttl);
            }
        };
        var timers = new Timers();
        var runs = runs(journal, timers, new Driver(), Duration.ofMillis(600));
        assertTrue(blocked.await(10, java.util.concurrent.TimeUnit.SECONDS), "a renewal blocks in the journal");

        assertTrue(runs.uninstallParkTimers(timers));
        assertFalse(journal.isNodeAlive(SELF), "withdrawn");
        block.countDown();

        await(() -> journal.presence.get(journal.presence.size() - 1).equals("withdraw:" + SELF),
                "the failed renewal that landed after the stop is withdrawn again: " + journal.presence);
        assertFalse(journal.isNodeAlive(SELF));
    }

    @Test
    void aLeaseThatCannotBeGivenBackOnADroppedWakeIsNotAFailedStart() throws Exception {
        var journal = new SharedJournal() {
            @Override
            public void releaseLease(String runId, String owner) {
                throw new IllegalStateException("database unreachable");
            }
        };
        var timers = new Timers();
        var driver = new Driver();
        var runs = runs(journal, timers, driver, Duration.ofMinutes(1));
        assertTrue(runs.parkedRuns().hold("r-done", ParkedRuns.State.WAKING, PATH, null,
                "hin_000000000000000000000001", Instant.now().plus(Duration.ofHours(1))));
        // The park is written once the run is held here: the pass the park timers start
        // on their own thread leaves a run held here alone, while a park it found unheld
        // it would hold itself.
        var step = parked(journal, "r-done", SELF, Instant.now().plus(Duration.ofHours(1)));
        assertTrue(journal.commitIfPending("r-done", step, "{\"answer\":\"ship\"}"));
        var closed = EffectKeys.humanInputParkClosed(step);
        journal.appendPending("r-done", EffectKind.HUMAN_INPUT, closed, "closed");
        journal.commit("r-done", closed, "{}");

        runs.parkWakes().wake("r-done");

        await(() -> !runs.parkedRuns().holds("r-done"), "its hold is dropped");
        await(() -> timers.calls.contains("cancel:r-done"), "dropped as ended: " + timers.calls);
        assertTrue(timers.calls.stream().noneMatch(call -> call.startsWith("arm:")),
                "not armed again as a wake that failed to start: " + timers.calls);
    }

    /**
     * An endpoint whose drive parks the run again on its question, as the
     * node driving it ({@code HumanInputPark} records the parking node), and
     * gives its lease back.
     */
    private static final class ParkingDriver implements ParkDriver {
        final List<String> drives = new CopyOnWriteArrayList<>();
        private final EffectJournal journal;
        private final String step;

        ParkingDriver(EffectJournal journal, String step) {
            this.journal = journal;
            this.step = step;
        }

        @Override
        public boolean drive(DurableRunContext context, EffectRecord.PromptSeed seed, String requestId,
                             boolean restore, Consumer<DriveEnd> ended) {
            drives.add(context.runId() + (restore ? ":restore" : ":wake"));
            var park = EffectKeys.humanInputPark(step);
            var record = ParkRecord.decode(journal.lookupCommitted(context.runId(), park).orElseThrow()
                    .resultPayload());
            journal.commit(context.runId(), park, record.withOwner(context.owner()).encode());
            journal.releaseLease(context.runId(), context.owner());
            ended.accept(DriveEnd.PARKED);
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
    private static class Driver implements ParkDriver {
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
