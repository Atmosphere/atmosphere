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

import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.cpr.AtmosphereConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Wakes the runs of one application that parked on a human's question, owned
 * by its {@link DurableRuns} ({@link DurableRuns#parkWakes()}): it records
 * the answer to a parked question on the answering thread, expires a question
 * when its run's timer fires, finds the runs the journal records as parked
 * after a restart, drives their bodies again through their endpoint's
 * {@link ParkDriver}, and ends a parked run an operator cancels.
 *
 * <h2>Ordering</h2>
 * Every driver of a run goes through the compare-and-set transitions of
 * {@link ParkedRuns} first, then claims the run's lease, then writes the
 * journal with {@link EffectJournal#commitIfPending}: of an answer, an expiry
 * and a reconcile racing, one records the question's ending and one drive
 * wakes the run.
 *
 * <h2>At least once</h2>
 * The run's timer stays armed until the run is finished or parks again: once
 * a question ended, it is armed to fire soon, so a crash before or during the
 * wake leaves a timer whose fire drives the run on. A timer the store lost is
 * armed again by the reconcile pass ({@link #reconcile()}), which runs when
 * the application's spine, park timers and an endpoint are all in place, and
 * then every {@value #RECONCILE_MINUTES} minutes.
 *
 * <h2>Bounds</h2>
 * At most {@value #MAX_DRIVES} bodies of parked runs are driven at once per
 * application, the others wait their turn (at most as many as runs are held);
 * at most {@value #MAX_FIRES} timer fires are handled at once, a fire past
 * that is armed again shortly; a run whose wake cannot be started
 * {@value #MAX_FAILED_STARTS} times, or whose timer kept firing for
 * {@link #GIVE_UP_AFTER} with nothing here to wake it and is that long past
 * its question's deadline, is finished as failed (Correctness Invariants #2
 * and #3). A wake refused because another owner holds the run's lease (a
 * process that died holding it keeps it until it lapses), or because its
 * endpoint is not deployed here, did not start: it does not count as a failed
 * start, and the run goes back to waiting on its timer. The first fire after
 * an outage, however long, gives nothing up: a run whose question ended is
 * driven on, and one whose question's deadline passed is expired.
 *
 * <h2>Nodes sharing a journal</h2>
 * A journal several nodes share ({@link EffectJournal#tracksNodes()}) lists
 * every node's parked runs to every node. While its park timers run, this
 * application announces its node in the journal
 * ({@link EffectJournal#announceNode}) and renews it every third of the
 * lease time; it withdraws it when they stop. A park records the node that
 * parked the run ({@link ParkRecord#owner()}), and the reconcile pass leaves
 * a run parked by another node that is still alive to that node: it neither
 * holds it, nor arms its timer, nor drives it. Once that node's presence
 * expires or is withdrawn, the next pass restores the run here; a pass that
 * left a run to a live node runs again sooner than every
 * {@value #RECONCILE_MINUTES} minutes, so a node that restarted under a new
 * owner takes its own earlier parks back soon after its old presence
 * expired. Every path that would hold or drive a run this node does not
 * hold asks the same: a fire of a timer this node kept for it, a resume
 * refused here, a give-up; and once its lease is claimed the wake reads
 * again which node parked it ({@link DurableRunSpine#beginWake}), so of two
 * nodes restoring the same run at once only one drives it. A run held here
 * whose park another live node recorded since is let go of here. The
 * question of a run parked by another node is not pending here: its answer
 * is recorded on that node (an answer sent to an AI endpoint here is
 * relayed there by the application's {@code ClusterHumanInputRelay} when
 * the cluster relay is on; one through an {@code AiPipeline} is not), and
 * its deadline expires it there. An answer reaching a hold here that
 * another live node's park superseded is not recorded here. An operator's cancel is recorded on whichever
 * node receives it.
 *
 * @since 4.0
 */
public final class ParkWakes {

    private static final Logger logger = LoggerFactory.getLogger(ParkWakes.class);

    /** How many parked runs' bodies an application drives at once. */
    static final int MAX_DRIVES = 16;

    /** How many timer fires an application handles at once. */
    static final int MAX_FIRES = 64;

    /** How many times a run's wake may fail to start before the run is finished as failed. */
    static final int MAX_FAILED_STARTS = 3;

    /** The reconcile pass's period, in minutes. */
    static final int RECONCILE_MINUTES = 5;

    /**
     * How long a run nothing here can wake is kept, past its question's
     * deadline and with its timer firing in vain all along, before it is
     * finished as failed.
     */
    public static final Duration GIVE_UP_AFTER = Duration.ofHours(24);

    /** The page the reconcile pass reads the journal's pending questions by. */
    static final int RECONCILE_PAGE = EffectJournal.MAX_PENDING_PAGE;

    /** The shortest wait before the next pass after one that left runs to a live node. */
    static final Duration LIVE_RECHECK_MIN = Duration.ofMinutes(1);

    /** The shortest period between two renewals of this node's presence. */
    private static final Duration PRESENCE_PERIOD_MIN = Duration.ofMillis(100);

    /** How the cancel of a parked run ({@link #cancel}) went. */
    public enum CancelOutcome {
        /** The run was finished as cancelled. */
        CANCELLED,
        /** The run is not parked here, nor in the journal: nothing was done. */
        NOT_PARKED,
        /** The run is being woken, or its journal refused: nothing was done; try again. */
        BUSY
    }

    private final DurableRuns runs;
    private final AtmosphereConfig config;
    private final Semaphore driveSlots = new Semaphore(MAX_DRIVES, true);
    private final Semaphore fireSlots = new Semaphore(MAX_FIRES);
    private final ConcurrentHashMap<String, ParkDriver> drivers = new ConcurrentHashMap<>();
    // Failed starts of a held run's wake; removed with the run.
    private final ConcurrentHashMap<String, AtomicInteger> failedStarts = new ConcurrentHashMap<>();
    private final AtomicBoolean reconciling = new AtomicBoolean();
    private final AtomicReference<CountDownLatch> loop = new AtomicReference<>();
    private final AtomicReference<HumanInputs> settling = new AtomicReference<>();
    // Held runs whose timer could not be armed; the reconcile pass arms them.
    // At most as many as runs are held: a run not held is dropped by the pass.
    private final java.util.Set<String> unarmed = ConcurrentHashMap.newKeySet();
    // Whether the last reconcile pass left a run to another live node: the
    // next pass then comes sooner (nextPassWait).
    private volatile boolean leftToLiveNodes;
    // This node's presence in a journal several nodes share, while the park
    // timers run: announced on start, renewed by the heartbeat, withdrawn on
    // stop. The fields are guarded by presenceLock, never held across a journal
    // call (one may block): a renewal that lands after the withdrawal sees
    // presenceOn false, or another generation, and withdraws what it announced.
    private final java.util.concurrent.locks.ReentrantLock presenceLock =
            new java.util.concurrent.locks.ReentrantLock();
    private boolean presenceOn;
    private long presenceGeneration;
    private Announced announced;
    private final AtomicReference<CountDownLatch> heartbeat = new AtomicReference<>();

    /** What this node announced, and in which journal: withdrawn from that journal. */
    private record Announced(EffectJournal journal, String owner) {
    }

    /**
     * @param runs   the application's durable-run state
     * @param config the application's configuration; {@code null} for state
     *               with no application, which wakes nothing
     */
    ParkWakes(DurableRuns runs, AtmosphereConfig config) {
        this.runs = Objects.requireNonNull(runs, "runs");
        this.config = config;
    }

    // ------------------------------------------------------------ lifecycle

    /**
     * The application's park timers were installed: answers to its parked
     * questions are recorded from now on, and the reconcile pass runs now and
     * then every {@value #RECONCILE_MINUTES} minutes until {@link #stop()}.
     */
    void start() {
        if (config != null) {
            var inputs = HumanInputs.of(config);
            inputs.parkedSettler(this::settle);
            var previous = settling.getAndSet(inputs);
            if (previous != null && previous != inputs) {
                previous.parkedSettler(null);
            }
            hearRelayedAnswers();
        }
        startPresence();
        var stop = new CountDownLatch(1);
        var running = loop.getAndSet(stop);
        if (running != null) {
            running.countDown();
        }
        Thread.ofVirtual().name("atmosphere-park-reconcile").start(() -> {
            try {
                do {
                    reconcile();
                } while (!stop.await(nextPassWait().toNanos(), TimeUnit.NANOSECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /**
     * Undo {@link #start()}: answers to parked questions are no longer
     * recorded, the reconcile pass stops, and this node's presence is
     * withdrawn from a journal several nodes share, so they take its parked
     * runs over without waiting for it to expire.
     */
    void stop() {
        var running = loop.getAndSet(null);
        if (running != null) {
            running.countDown();
        }
        var inputs = settling.getAndSet(null);
        if (inputs != null) {
            inputs.parkedSettler(null);
        }
        stopPresence();
    }

    /**
     * How long the reconcile loop waits for its next pass: every
     * {@value #RECONCILE_MINUTES} minutes, or, when the last pass left runs
     * to another live node, twice the lease time (at least
     * {@link #LIVE_RECHECK_MIN}), by which a node that stopped renewing its
     * presence is gone.
     */
    private Duration nextPassWait() {
        var period = Duration.ofMinutes(RECONCILE_MINUTES);
        if (!leftToLiveNodes) {
            return period;
        }
        var recheck = runs.ownSpine().leaseTtl().multipliedBy(2);
        if (recheck.compareTo(LIVE_RECHECK_MIN) < 0) {
            recheck = LIVE_RECHECK_MIN;
        }
        return recheck.compareTo(period) < 0 ? recheck : period;
    }

    // ------------------------------------------------------------ presence

    /** Announce this node now and renew it every third of the lease time until {@link #stopPresence()}. */
    private void startPresence() {
        presenceLock.lock();
        try {
            presenceOn = true;
            presenceGeneration++;
        } finally {
            presenceLock.unlock();
        }
        announce();
        var beat = new CountDownLatch(1);
        var previous = heartbeat.getAndSet(beat);
        if (previous != null) {
            previous.countDown();
        }
        Thread.ofVirtual().name("atmosphere-node-presence").start(() -> {
            try {
                while (!beat.await(presencePeriod().toNanos(), TimeUnit.NANOSECONDS)) {
                    // announce() survives what it calls; only stopPresence() ends this loop.
                    announce();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private Duration presencePeriod() {
        try {
            var period = runs.ownSpine().leaseTtl().dividedBy(3);
            return period.compareTo(PRESENCE_PERIOD_MIN) < 0 ? PRESENCE_PERIOD_MIN : period;
        } catch (Throwable e) {
            // An Error too: the heartbeat must keep renewing until it is stopped.
            logger.warn("Node presence: the lease time could not be read ({}); renewed again shortly", e.toString());
            return PRESENCE_PERIOD_MIN;
        }
    }

    /**
     * The answers to the questions this node's parked runs wait on may land
     * on another node: with the cluster relay on, this node hears them before
     * any request reaches one of its endpoints (a node that restarted). Tried
     * when the park timers start and on every reconcile pass, until the host
     * has set the application up; the application's shutdown removes the
     * relay.
     */
    private void hearRelayedAnswers() {
        if (config == null) {
            return;
        }
        try {
            org.atmosphere.ai.human.ClusterHumanInputRelay.forApplicationOnceSetUp(config);
        } catch (RuntimeException e) {
            logger.warn("Cluster human input relay could not be installed ({}); answers given on another "
                    + "node are not heard here until it is", e.toString(), e);
        }
    }

    /**
     * Announce, or renew, this node's presence in its spine's journal, for
     * the lease time, while the park timers run and the journal keeps the
     * presence of nodes: before a run of this node can park, so its park is
     * never taken for one no node holds. A spine replaced or removed since the
     * last announcement has that announcement withdrawn. Whatever fails,
     * journal or not, is logged: the next renewal tries again. No lock is
     * held across a journal call: an announcement that lands once the
     * presence was stopped is withdrawn again here, so none outlives the stop.
     */
    void announce() {
        try {
            announceOnce();
        } catch (Throwable e) {
            // An Error too: the heartbeat must keep renewing until it is stopped.
            logger.warn("Node presence could not be renewed ({}); the next renewal tries again", e.toString(), e);
        }
    }

    private void announceOnce() {
        Announced previous;
        Announced current;
        long generation;
        Duration ttl;
        presenceLock.lock();
        try {
            if (!presenceOn) {
                return;
            }
            var spine = runs.ownSpine();
            current = spine.enabled() && spine.journal().tracksNodes()
                    ? new Announced(spine.journal(), spine.owner()) : null;
            previous = announced != null && !announced.equals(current) ? announced : null;
            if (previous != null) {
                announced = null;
            }
            generation = presenceGeneration;
            ttl = spine.leaseTtl();
        } finally {
            presenceLock.unlock();
        }
        if (previous != null) {
            withdraw(previous);
        }
        if (current == null) {
            return;
        }
        Throwable failure = null;
        try {
            current.journal().announceNode(current.owner(), ttl);
        } catch (Throwable e) {
            // It may have been written all the same: what follows holds either way.
            failure = e;
        }
        boolean stopped;
        presenceLock.lock();
        try {
            stopped = !presenceOn;
            if (failure == null && !stopped && generation == presenceGeneration) {
                announced = current;
            }
        } finally {
            presenceLock.unlock();
        }
        if (stopped) {
            // Stopped while this announcement was in flight: it must not outlive the stop.
            withdrawSince(current, generation);
        }
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure != null) {
            logger.warn("Node {}: its presence could not be renewed in the journal ({}); the next renewal "
                    + "tries again", current.owner(), failure.toString());
        }
    }

    private void stopPresence() {
        var beat = heartbeat.getAndSet(null);
        if (beat != null) {
            beat.countDown();
        }
        Announced withdrawn;
        long generation;
        presenceLock.lock();
        try {
            presenceOn = false;
            generation = ++presenceGeneration;
            withdrawn = announced;
            announced = null;
        } finally {
            presenceLock.unlock();
        }
        if (withdrawn != null) {
            withdrawSince(withdrawn, generation);
        }
    }

    /**
     * Withdraw {@code announced}, outside the lock, as of presence generation
     * {@code generation}: when the presence was started again meanwhile (a
     * stop then a start), this withdrawal may have removed what that start
     * announced for the same node, so it is announced again.
     */
    private void withdrawSince(Announced announced, long generation) {
        withdraw(announced);
        boolean restarted;
        presenceLock.lock();
        try {
            restarted = presenceOn && presenceGeneration != generation;
            if (restarted) {
                this.announced = null;
            }
        } finally {
            presenceLock.unlock();
        }
        if (restarted) {
            announce();
        }
    }

    private static void withdraw(Announced announced) {
        try {
            announced.journal().withdrawNode(announced.owner());
        } catch (RuntimeException e) {
            logger.warn("Node {}: its presence could not be withdrawn from the journal ({}); it expires",
                    announced.owner(), e.toString());
        }
    }

    /** Register the driver of the endpoint at {@code endpointPath}, then reconcile: its parked runs can be driven. */
    void registerDriver(String endpointPath, ParkDriver driver) {
        drivers.put(Objects.requireNonNull(endpointPath, "endpointPath"), Objects.requireNonNull(driver, "driver"));
        reconcileSoon();
    }

    /** Remove the driver of the endpoint at {@code endpointPath}, when it is still {@code driver}. */
    void removeDriver(String endpointPath, ParkDriver driver) {
        if (endpointPath != null) {
            drivers.remove(endpointPath, driver);
        }
    }

    /** Drop every driver: the application shuts down. */
    void clearDrivers() {
        drivers.clear();
        failedStarts.clear();
        unarmed.clear();
    }

    /** Run the reconcile pass on a thread of its own, when everything it needs is in place. */
    void reconcileSoon() {
        if (ready()) {
            Thread.ofVirtual().name("atmosphere-park-reconcile").start(this::reconcile);
        }
    }

    private boolean ready() {
        return runs.parkTimers().isPresent() && runs.ownSpine().enabled() && !drivers.isEmpty()
                && runs.ownSpine().journal().listsPendingSteps();
    }

    // ------------------------------------------------------------ answer

    /**
     * Record {@code answer} to the parked question {@code question}, on the
     * answering thread, after its answerer was authorized and the answer read
     * as the question's type: the application's {@link HumanInputs} calls it
     * ({@link HumanInputs.ParkedSettler}). {@link HumanInputs.AnswerOutcome#ACCEPTED}
     * is returned only once the journal committed the answer; the question
     * then ends and the run is woken.
     */
    HumanInputs.AnswerOutcome settle(HumanInputs.ParkedQuestion question, HumanAnswer<?> answer) {
        var runId = question.runId();
        var parked = runs.parkedRuns();
        String payload;
        try {
            payload = HumanInputs.recordedAnswer(answer);
        } catch (IllegalArgumentException e) {
            logger.warn("Durable run {}: answer to {} cannot be recorded ({})", runId, question.requestId(),
                    e.getMessage());
            return HumanInputs.AnswerOutcome.MALFORMED;
        }
        final boolean fromParked;
        if (parked.transition(runId, ParkedRuns.State.PARKED, ParkedRuns.State.SETTLING)) {
            fromParked = true;
        } else if (parked.settleParking(runId)) {
            // Its drive still parks it and holds its lease: the commit decides,
            // and the drive wakes the run once it let go (ParkedRuns#parked).
            // Until this answer is recorded or refused, the park is not undone.
            fromParked = false;
        } else {
            var state = parked.state(runId).orElse(null);
            if (state == ParkedRuns.State.SETTLING || state == ParkedRuns.State.PARKING) {
                // Another answer, the expiry or a cancel is being recorded: it may
                // not end the question, so nothing is refused for good.
                logger.info("Durable run {}: answer to {} not recorded, its question is being ended; try again",
                        runId, question.requestId());
                return HumanInputs.AnswerOutcome.BUSY;
            }
            logger.info("Durable run {}: answer to {} not recorded, its question ended already", runId,
                    question.requestId());
            return HumanInputs.AnswerOutcome.ALREADY_ANSWERED;
        }
        var woken = false;
        try {
            var outcome = record(runId, question, answer, payload, fromParked);
            woken = outcome == HumanInputs.AnswerOutcome.ACCEPTED;
            return outcome;
        } finally {
            if (!fromParked) {
                // The lease is its drive's, never this answer's: nothing to give back.
                var stillParking = parked.settledParking(runId, woken);
                if (woken && !stillParking
                        && parked.transition(runId, ParkedRuns.State.PARKED, ParkedRuns.State.WAKING)) {
                    // Parked in between: woken here, not by its drive.
                    submit(runId);
                }
            }
        }
    }

    private HumanInputs.AnswerOutcome record(String runId, HumanInputs.ParkedQuestion question,
                                             HumanAnswer<?> answer, String payload, boolean fromParked) {
        var parked = runs.parkedRuns();
        var spine = runs.ownSpine();
        var journal = spine.journal();
        try {
            // A parked run's lease is free: this answer claims it, and gives it
            // back. A parking run's lease is its drive's, which gives it back as
            // it parks: this answer only renews it, never claims it, so it never
            // holds a lease of its own that nothing gives back (the drive may
            // have let go just before; then the answer is refused, to be sent
            // again once the run is parked).
            var held = fromParked ? journal.claimLease(runId, spine.owner(), spine.leaseTtl())
                    : journal.renewLease(runId, spine.owner(), spine.leaseTtl());
            if (!held) {
                revert(runId, fromParked);
                logger.info("Durable run {}: answer to {} not recorded, {}; try again", runId,
                        question.requestId(), fromParked ? "another node holds the run" : "its drive let go of it");
                return HumanInputs.AnswerOutcome.BUSY;
            }
        } catch (RuntimeException e) {
            revert(runId, fromParked);
            logger.warn("Durable run {}: answer to {} not recorded, its lease could not be claimed ({})", runId,
                    question.requestId(), e.toString());
            return HumanInputs.AnswerOutcome.BUSY;
        }
        if (fromParked) {
            // Held parked here, but another node that is alive may have parked the
            // run since (it restored it first): its question is pending there, and
            // an answer recorded here would end it behind that node's back. Read
            // with the lease held, which that node gave back as it parked.
            ParkRecord.Scan now;
            try {
                now = ParkRecord.scan(journal.fold(runId)).orElse(null);
            } catch (RuntimeException e) {
                releaseLease(runId);
                revert(runId, true);
                logger.warn("Durable run {}: answer to {} not recorded, its journal could not be read ({})", runId,
                        question.requestId(), e.toString());
                return HumanInputs.AnswerOutcome.BUSY;
            }
            if (now != null && now.live() && parkedByAnotherLiveNode(journal, now.record(), new HashMap<>())) {
                releaseLease(runId);
                leaveToLiveNode(runId, question.requestId(), ParkedRuns.State.SETTLING);
                logger.info("Durable run {}: answer to {} not recorded here, node {} holds the run", runId,
                        question.requestId(), now.record().owner());
                // Not pending here (any more): relayed to that node, or told the client.
                return HumanInputs.AnswerOutcome.UNKNOWN;
            }
        }
        boolean committed;
        try {
            committed = journal.commitIfPending(runId, question.stepKey(), payload);
        } catch (RuntimeException e) {
            if (fromParked) {
                releaseLease(runId);
            }
            revert(runId, fromParked);
            logger.warn("Durable run {}: answer to {} could not be recorded ({}); nothing was acknowledged", runId,
                    question.requestId(), e.toString());
            return HumanInputs.AnswerOutcome.BUSY;
        }
        if (!committed) {
            if (fromParked) {
                releaseLease(runId);
            }
            revert(runId, fromParked);
            logger.info("Durable run {}: answer to {} not recorded, its question ended already", runId,
                    question.requestId());
            return HumanInputs.AnswerOutcome.ALREADY_ANSWERED;
        }
        // Durable from here: the run wakes with this answer whatever happens next.
        var path = parked.lookup(runId).map(ParkedRuns.Parked::endpointPath).orElse(null);
        armSoon(runId, path);
        var inputs = settling.get();
        if (inputs != null) {
            inputs.endParked(question.requestId(), answer);
        }
        notParkedOn(runId);
        logger.info("Durable run {}: answer to {} recorded; the run wakes", runId, question.requestId());
        if (fromParked) {
            releaseLease(runId);
            if (parked.transition(runId, ParkedRuns.State.SETTLING, ParkedRuns.State.WAKING)) {
                submit(runId);
            }
        }
        return HumanInputs.AnswerOutcome.ACCEPTED;
    }

    private void revert(String runId, boolean fromParked) {
        if (fromParked) {
            runs.parkedRuns().transition(runId, ParkedRuns.State.SETTLING, ParkedRuns.State.PARKED);
        }
    }

    // ------------------------------------------------------------ wake

    /**
     * Drive the body of {@code runId}, which the application holds
     * {@link ParkedRuns.State#WAKING} or {@link ParkedRuns.State#RESTORING},
     * on a thread of its own once one of the {@value #MAX_DRIVES} drive slots
     * is free. A run in any other state is left as it is: only the transition
     * into those states (an answer, an expiry, a reconcile, a drive that
     * parked once its question ended) calls for a wake.
     */
    public void wake(String runId) {
        if (runs.parkedRuns().token(runId).isPresent()) {
            submit(runId);
        }
    }

    private void submit(String runId) {
        try {
            Thread.ofVirtual().name("atmosphere-park-wake").start(() -> drive(runId));
        } catch (RuntimeException | Error e) {
            logger.error("Durable run {}: its wake could not be started", runId, e);
            notStarted(runId);
        }
    }

    private void drive(String runId) {
        try {
            driveSlots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            notStarted(runId);
            return;
        }
        var slot = new AtomicBoolean(true);
        Runnable freeSlot = () -> {
            if (slot.compareAndSet(true, false)) {
                driveSlots.release();
            }
        };
        var parked = runs.parkedRuns();
        try {
            var held = parked.lookup(runId).orElse(null);
            var token = parked.token(runId).orElse(null);
            if (held == null || token == null) {
                // Ended or cancelled while it waited for a slot.
                freeSlot.run();
                return;
            }
            var restore = held.state() == ParkedRuns.State.RESTORING;
            var driver = held.endpointPath() != null ? drivers.get(held.endpointPath()) : null;
            if (driver == null) {
                logger.warn("Durable run {}: endpoint {} is not deployed here; its wake waits", runId,
                        held.endpointPath());
                freeSlot.run();
                // Not a failed start: its timer looks again once it is deployed.
                notNow(runId, held.endpointPath(), DurableRuns.parkRearmDelay(1));
                return;
            }
            if (driver.drivenElsewhere(runId, restore)) {
                // A drive of the run is live here already: it ends the run, and its
                // lease is not this wake's to take or give back. Not a failed start.
                logger.info("Durable run {}: driven here already; its park timer looks again later", runId);
                freeSlot.run();
                if (restore) {
                    // Only the restore's own hold: the live drive may be parking the run again.
                    parked.finishIf(runId, ParkedRuns.State.RESTORING);
                } else {
                    parked.transition(runId, ParkedRuns.State.WAKING, ParkedRuns.State.PARKED);
                }
                armAt(runId, held.endpointPath(), Instant.now().plus(DurableRuns.parkRearmDelay(1)));
                return;
            }
            var spine = runs.ownSpine();
            var outcome = spine.beginWake(token);
            if (outcome instanceof DurableRunSpine.ResumeOutcome.None none && none.isLeased()) {
                // Another owner holds the lease (a process that died holding it keeps
                // it until it lapses): nothing was claimed, and this is not a failed
                // start. The run waits on its timer until the lease is free.
                logger.info("Durable run {}: its lease is held by another owner; its wake waits for it", runId);
                freeSlot.run();
                notNow(runId, held.endpointPath(), leaseWait());
                return;
            }
            if (outcome instanceof DurableRunSpine.ResumeOutcome.None none && none.isNotParked()) {
                // Driven to its end since this wake was decided on (on another
                // node sharing the journal, say): nothing is left to wake, and
                // not a failed start. The spine gave the lease back.
                logger.info("Durable run {}: no longer parked; its wake is dropped", runId);
                freeSlot.run();
                forgetEnded(runId);
                return;
            }
            if (outcome instanceof DurableRunSpine.ResumeOutcome.None none && none.isParkedElsewhere()) {
                // Parked again by another node that is alive (it restored the run
                // first): that node holds it. Not a failed start; the spine gave
                // the lease back.
                freeSlot.run();
                leaveToLiveNode(runId, held.requestId(), held.state());
                return;
            }
            if (!(outcome instanceof DurableRunSpine.ResumeOutcome.Resume resume) || resume.prompt() == null) {
                if (outcome instanceof DurableRunSpine.ResumeOutcome.Resume other) {
                    spine.releaseDrive(other.context());
                }
                logger.warn("Durable run {}: its body cannot be driven again ({})", runId, outcome);
                freeSlot.run();
                notStarted(runId);
                return;
            }
            boolean started;
            try {
                started = driver.drive(resume.context(), resume.prompt(), restore ? null : held.requestId(),
                        restore, end -> {
                            freeSlot.run();
                            driveEnded(runId, end);
                        });
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: its body could not be driven again", runId, e);
                started = false;
            }
            if (!started) {
                spine.releaseDrive(resume.context());
                freeSlot.run();
                notStarted(runId);
                return;
            }
            failedStarts.remove(runId);
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its wake failed", runId, e);
            freeSlot.run();
            notStarted(runId);
        }
    }

    /**
     * The wake of {@code runId} did not start: it is armed to try again
     * shortly, until it failed {@value #MAX_FAILED_STARTS} times, when the
     * run is finished as failed.
     */
    private void notStarted(String runId) {
        var parked = runs.parkedRuns();
        var held = parked.lookup(runId).orElse(null);
        if (held == null) {
            return;
        }
        var failures = failedStarts.computeIfAbsent(runId, id -> new AtomicInteger()).incrementAndGet();
        if (failures >= MAX_FAILED_STARTS) {
            logger.error("Durable run {}: its wake failed to start {} times; the run is finished as failed",
                    runId, failures);
            finishFailed(runId, "its wake failed to start " + failures + " times");
            return;
        }
        notNow(runId, held.endpointPath(), DurableRuns.parkRearmDelay(failures));
    }

    /**
     * The wake of the held run {@code runId} was not driven now: its hold is
     * let go of ({@link #letGo}) and its timer armed to fire after
     * {@code delay}, when it is tried again.
     */
    private void notNow(String runId, String path, Duration delay) {
        letGo(runId);
        armAt(runId, path, Instant.now().plus(delay));
    }

    /**
     * Let go of the hold a wake or a restore of {@code runId} took: a
     * restore's hold goes (nothing of the run is kept here: its next fire
     * restores it), a wake's returns to parked; each only from its own state,
     * as one compare-and-set: a live drive may be parking the run again.
     */
    private void letGo(String runId) {
        var parked = runs.parkedRuns();
        if (!parked.finishIf(runId, ParkedRuns.State.RESTORING)) {
            parked.transition(runId, ParkedRuns.State.WAKING, ParkedRuns.State.PARKED);
        }
    }

    /**
     * How long a wake refused by another owner's lease waits: the lease's
     * time to live, by which a lease its owner no longer renews has lapsed,
     * within the park timers' backoff bounds.
     */
    private Duration leaseWait() {
        var ttl = runs.ownSpine().leaseTtl();
        if (ttl.compareTo(DurableRuns.PARK_REARM_FIRST) < 0) {
            return DurableRuns.PARK_REARM_FIRST;
        }
        return ttl.compareTo(DurableRuns.PARK_REARM_MAX) > 0 ? DurableRuns.PARK_REARM_MAX : ttl;
    }

    /** A drive of {@code runId} ended. */
    private void driveEnded(String runId, ParkDriver.DriveEnd end) {
        if (end == ParkDriver.DriveEnd.PARKED) {
            // Its drive parked it again (ParkedRuns#parked), its timer at the next deadline.
            return;
        }
        // Finished: its journal says so before its timer goes.
        cancelTimer(runId);
        runs.parkedRuns().finish(runId);
        failedStarts.remove(runId);
        logger.debug("Durable run {}: woken and finished ({})", runId, end);
    }

    // ------------------------------------------------------------ timer

    /**
     * A park timer fired, on the timer service's thread: the work is handed
     * to a thread of its own, or, past {@value #MAX_FIRES} fires in flight,
     * the timer is armed again shortly.
     */
    void fired(ParkTimers.Armed armed) {
        fired(armed, true);
    }

    /**
     * {@link #fired(ParkTimers.Armed)}, by the run's timer ({@code timer}) or
     * by a refused resume: what could not be done now is retried by arming the
     * timer later only for the timer's own fire. A refused resume never arms
     * the timer later than it was: the timer that is armed still fires.
     */
    private void fired(ParkTimers.Armed armed, boolean timer) {
        if (armed == null) {
            return;
        }
        Consumer<ParkTimers.Armed> retry = timer ? this::backOff : notNow -> { };
        if (!fireSlots.tryAcquire()) {
            if (timer) {
                rearm(armed, Instant.now().plus(DurableRuns.PARK_REARM_FIRST));
            }
            return;
        }
        try {
            Thread.ofVirtual().name("atmosphere-park-fire").start(() -> {
                try {
                    handleFire(armed, retry);
                } catch (RuntimeException e) {
                    if (timer) {
                        logger.warn("Durable run {}: its park timer could not be handled; armed again",
                                armed.runId(), e);
                        rearm(armed, Instant.now().plus(DurableRuns.parkRearmDelay(armed.attempt())));
                    } else {
                        logger.warn("Durable run {}: its park could not be looked at; its timer stands",
                                armed.runId(), e);
                    }
                } finally {
                    fireSlots.release();
                }
            });
        } catch (RuntimeException | Error e) {
            fireSlots.release();
            if (timer) {
                rearm(armed, Instant.now().plus(DurableRuns.PARK_REARM_FIRST));
            }
        }
    }

    private void handleFire(ParkTimers.Armed armed, Consumer<ParkTimers.Armed> retry) {
        var runId = armed.runId();
        var spine = runs.ownSpine();
        if (!spine.enabled() || !drivers.containsKey(armed.endpointPath())) {
            // Fired before the endpoint deployed here, or the spine was installed.
            retry.accept(armed);
            return;
        }
        var state = runs.parkedRuns().state(runId);
        if (state.isPresent() && state.get() != ParkedRuns.State.PARKED) {
            // Parking, settling or being driven: the timer stays until the run is
            // finished or parks again.
            retry.accept(armed);
            return;
        }
        due(armed, state.isPresent(), retry);
    }

    /** The timer of {@code armed}'s run fired while nothing drives it: what its journal says decides. */
    private void due(ParkTimers.Armed armed, boolean held, Consumer<ParkTimers.Armed> retry) {
        var runId = armed.runId();
        var parked = runs.parkedRuns();
        var journal = runs.ownSpine().journal();
        var scan = ParkRecord.scan(journal.fold(runId)).orElse(null);
        if (scan == null || (!scan.open() && !scan.ended())) {
            // No park recorded (a crash before its record), or its question was
            // withdrawn: nothing waits on this timer.
            logger.debug("Durable run {}: its park timer finds no park; dropped", runId);
            if (held) {
                parked.finish(runId);
            }
            return;
        }
        if (parkedByAnotherLiveNode(journal, scan.record(), new HashMap<>())) {
            // Parked by another node that is alive: its timer, its answers and a
            // resume refused there are that node's. A run held here as well (its
            // park passed to that node since) is let go of; this node's timer for
            // it is cancelled, and the reconcile pass restores it here once that
            // node is gone.
            if (!held) {
                // Not held here when it fired: only its timer here goes. What
                // holds the run here since (a pass that found its node gone)
                // decides the rest.
                cancelTimer(runId);
                logger.debug("Durable run {}: parked by live node {}; its timer here is dropped", runId,
                        scan.record().owner());
            } else if (!leaveToLiveNode(runId, scan.record().requestId(), ParkedRuns.State.PARKED)) {
                // Being answered, ended or driven here meanwhile: looked at again shortly.
                retry.accept(armed);
            }
            return;
        }
        var path = armed.endpointPath();
        var deadline = scan.record().deadline();
        var now = Instant.now();
        if (scan.ended()) {
            // Its question ended, the run was not driven on (a crash, a wake that
            // did not start): drive it now.
            if (driveOn(runId, path, scan, held) == DriveOn.BUSY) {
                retry.accept(armed);
            }
            return;
        }
        if (deadline.isAfter(now)) {
            if (held) {
                // Fired early (armed soon after a wake that did not start): its deadline stands.
                armAt(runId, path, deadline);
            } else if (hold(runId, ParkedRuns.State.RESTORING, path, scan)) {
                // Parked before this node restarted: its question is asked again.
                armAt(runId, path, deadline);
                submit(runId);
            } else {
                retry.accept(armed);
            }
            return;
        }
        // Its deadline passed with no answer: it expires.
        if (held ? !parked.transition(runId, ParkedRuns.State.PARKED, ParkedRuns.State.SETTLING)
                : !hold(runId, ParkedRuns.State.SETTLING, path, scan)) {
            retry.accept(armed);
            return;
        }
        expire(runId, path, scan, held, armed, retry);
    }

    /** What {@link #driveOn} did. */
    private enum DriveOn {
        /** The run is held to be driven, and its drive submitted. */
        DRIVEN,
        /** Something else holds the run, or moved it first: nothing was done. */
        BUSY
    }

    /**
     * Drive on the run {@code runId}, whose question ended ({@link ParkRecord.Scan#ended()})
     * while nothing drove it on: held here ({@code held}, {@link ParkedRuns.State#PARKED})
     * it is woken, otherwise it is held {@link ParkedRuns.State#RESTORING} and driven
     * again from its journal, which replays its question's ending. Its timer
     * is armed to fire soon, so a crash during the drive leaves a fire that
     * drives it on. The compare-and-set of the hold is what keeps a timer
     * fire, a reconcile pass and a refused resume from driving it twice.
     * However long ago its question ended, the run is driven on: what ended
     * it is recorded, and only wakes that fail to start give it up.
     */
    private DriveOn driveOn(String runId, String path, ParkRecord.Scan scan, boolean held) {
        var woken = held ? runs.parkedRuns().transition(runId, ParkedRuns.State.PARKED, ParkedRuns.State.WAKING)
                : hold(runId, ParkedRuns.State.RESTORING, path, scan);
        if (!woken) {
            return DriveOn.BUSY;
        }
        armSoon(runId, path);
        submit(runId);
        return DriveOn.DRIVEN;
    }

    private boolean hold(String runId, ParkedRuns.State state, String path, ParkRecord.Scan scan) {
        var seed = promptSeed(runId);
        return runs.parkedRuns().hold(runId, state, path, seed.map(EffectRecord.PromptSeed::memoryKey).orElse(null),
                scan.record().requestId(), scan.record().deadline());
    }

    private void expire(String runId, String path, ParkRecord.Scan scan, boolean held, ParkTimers.Armed armed,
                        Consumer<ParkTimers.Armed> retry) {
        var parked = runs.parkedRuns();
        Runnable undo = () -> {
            if (held) {
                parked.transition(runId, ParkedRuns.State.SETTLING, ParkedRuns.State.PARKED);
            } else {
                parked.finish(runId);
            }
        };
        var spine = runs.ownSpine();
        var journal = spine.journal();
        var deadline = scan.record().deadline();
        try {
            if (!journal.claimLease(runId, spine.owner(), spine.leaseTtl())) {
                undo.run();
                retry.accept(armed);
                return;
            }
        } catch (RuntimeException e) {
            undo.run();
            logger.warn("Durable run {}: its lease could not be claimed to expire its question ({})", runId,
                    e.toString());
            retry.accept(armed);
            return;
        }
        HumanAnswer<Object> expired = new HumanAnswer.Expired<>(deadline);
        try {
            if (journal.commitIfPending(runId, scan.stepKey(), HumanInputs.recordedAnswer(expired))) {
                logger.info("Durable run {}: human input {} expired at {}; the run wakes", runId,
                        scan.record().requestId(), deadline);
            }
        } catch (RuntimeException e) {
            releaseLease(runId);
            undo.run();
            logger.warn("Durable run {}: the expiry of its question could not be recorded ({})", runId,
                    e.toString());
            retry.accept(armed);
            return;
        }
        releaseLease(runId);
        // Committed here or by an answer just before: either way the question ended.
        armSoon(runId, path);
        var inputs = settling.get();
        if (inputs != null) {
            inputs.endParked(scan.record().requestId(), expired);
        }
        notParkedOn(runId);
        if (parked.transition(runId, ParkedRuns.State.SETTLING,
                held ? ParkedRuns.State.WAKING : ParkedRuns.State.RESTORING)) {
            submit(runId);
        }
    }

    /**
     * Arm the fired timer again after its backoff, or, for a run nothing
     * drives whose timer has been firing in vain for {@link #GIVE_UP_AFTER}
     * (its {@linkplain ParkTimers.Armed#attempt() re-arms} add up to that
     * long) and that is that long past its question's deadline, finish it as
     * failed. A first fire after an outage, however long, never gives up:
     * nothing was tried during the outage.
     */
    private void backOff(ParkTimers.Armed armed) {
        var runId = armed.runId();
        var state = runs.parkedRuns().state(runId).orElse(null);
        if ((state == null || state == ParkedRuns.State.PARKED)
                && DurableRuns.parkBackedOff(armed.attempt()).compareTo(GIVE_UP_AFTER) >= 0) {
            try {
                var scan = ParkRecord.scan(runs.ownSpine().journal().fold(runId)).orElse(null);
                if (scan != null && (scan.open() || scan.ended())
                        && Instant.now().isAfter(scan.record().deadline().plus(GIVE_UP_AFTER))) {
                    giveUp(runId, scan, armed.endpointPath(), "nothing could wake it for " + GIVE_UP_AFTER
                            + ", that long past its deadline", false, armed);
                    return;
                }
            } catch (RuntimeException e) {
                logger.debug("Durable run {}: its journal could not be read on its timer's fire", runId, e);
            }
        }
        rearm(armed, Instant.now().plus(DurableRuns.parkRearmDelay(armed.attempt())));
    }

    // ------------------------------------------------------------ reconcile

    /**
     * Find the runs the journal records as parked on a question they still
     * wait on, of the endpoints registered here, that this node does not hold
     * (it restarted since they parked, or their timer was lost): each one's
     * timer is armed again at its question's deadline, and one whose deadline
     * is still ahead is driven again so it parks again here, its question
     * answerable. A journal that lists committed steps is paged for runs whose
     * question ended but that were never driven on, and each is driven on
     * ({@code driveOnStranded}). A run parked by another node that is still
     * alive is left to that node (see the class Javadoc). Runs once at a
     * time; a pass already running makes this one return at once.
     *
     * @return how many runs this pass restored or drove on
     */
    public int reconcile() {
        hearRelayedAnswers();
        if (!ready() || !reconciling.compareAndSet(false, true)) {
            return 0;
        }
        var restored = 0;
        // Whether each node named by a park is alive, read once per pass.
        var liveness = new HashMap<String, Boolean>();
        try {
            var journal = runs.ownSpine().journal();
            var timers = runs.parkTimers().orElse(null);
            if (timers == null) {
                return 0;
            }
            armUnarmed();
            EffectJournal.PendingCursor cursor = null;
            do {
                var page = journal.pendingSteps(EffectKind.HUMAN_INPUT, RECONCILE_PAGE, cursor);
                for (var step : page.steps()) {
                    if (reconcile(journal, timers, step, liveness)) {
                        restored++;
                    }
                }
                cursor = page.next();
            } while (cursor != null);
            if (journal.listsCommittedSteps()) {
                restored += driveOnStranded(journal, liveness);
            }
        } catch (RuntimeException e) {
            logger.warn("Parked runs: the reconcile pass failed ({}); the next one tries again", e.toString(), e);
        } finally {
            leftToLiveNodes = liveness.containsValue(Boolean.TRUE);
            reconciling.set(false);
        }
        if (restored > 0) {
            logger.info("Parked runs: {} run(s) this node did not hold were restored or driven on", restored);
        }
        return restored;
    }

    /**
     * Arm the timers of the held runs whose timer could not be armed: a
     * {@link ParkedRuns.State#PARKED} one to fire soon, when its journal
     * decides what is due (the pass below skips the runs held here); one held
     * in any other state is being driven and arms its own. A run no longer
     * held is forgotten.
     */
    private void armUnarmed() {
        var parked = runs.parkedRuns();
        for (var runId : List.copyOf(unarmed)) {
            var held = parked.lookup(runId).orElse(null);
            if (held == null) {
                unarmed.remove(runId);
            } else if (held.state() == ParkedRuns.State.PARKED) {
                armSoon(runId, held.endpointPath());
            }
        }
    }

    /**
     * Find the runs whose question ended (answered or expired, its step
     * committed) while their park is not closed and the run not finished, of
     * the endpoints registered here, that this node does not hold: a crash
     * between the commit and the wake, or a timer the store lost, left them
     * with nothing to drive them on. Each one is driven on ({@link #driveOn}).
     * The journal lists the committed questions of the runs not marked
     * terminal; each run is read once per pass, and what its last park says
     * decides ({@link ParkRecord#scan}), not the step listed: a run parked on
     * a later question keeps its earlier ones committed.
     *
     * @return how many runs were driven on
     */
    private int driveOnStranded(EffectJournal journal, Map<String, Boolean> liveness) {
        var parked = runs.parkedRuns();
        var driven = 0;
        String last = null;
        EffectJournal.PendingCursor cursor = null;
        do {
            var page = journal.committedSteps(EffectKind.HUMAN_INPUT, RECONCILE_PAGE, cursor);
            for (var step : page.steps()) {
                var runId = step.runId();
                if (runId.equals(last)) {
                    continue;
                }
                last = runId;
                var heldHere = parked.state(runId).orElse(null);
                if (heldHere != null && heldHere != ParkedRuns.State.PARKED) {
                    continue;
                }
                ParkRecord.Scan scan;
                try {
                    scan = ParkRecord.scan(journal.fold(runId)).orElse(null);
                } catch (RuntimeException e) {
                    logger.debug("Durable run {}: its journal could not be read by the reconcile pass", runId, e);
                    continue;
                }
                if (heldHere != null) {
                    // Held parked here: its timer drives it on, unless another live
                    // node parked it since, which then holds it.
                    if (scan != null && scan.live() && parkedByAnotherLiveNode(journal, scan.record(), liveness)) {
                        leaveToLiveNode(runId, scan.record().requestId(), ParkedRuns.State.PARKED);
                    }
                    continue;
                }
                if (scan == null || !scan.ended() || parkedByAnotherLiveNode(journal, scan.record(), liveness)) {
                    continue;
                }
                var seed = promptSeed(runId).orElse(null);
                if (seed == null || seed.endpointPath() == null || !drivers.containsKey(seed.endpointPath())) {
                    continue;
                }
                logger.info("Durable run {}: its question {} ended but nothing drove the run on; driven on now",
                        runId, scan.record().requestId());
                if (driveOn(runId, seed.endpointPath(), scan, false) == DriveOn.DRIVEN) {
                    driven++;
                }
            }
            cursor = page.next();
        } while (cursor != null);
        return driven;
    }

    /**
     * A resume of {@code runId} was refused because a park holds it
     * ({@link DurableRunSpine.ResumeOutcome.None#parked()}): unless this node
     * holds the run (what drives it here arms its timer), its timer may have
     * been lost, so it is handled as a fire of that timer now
     * ({@link #fired}): what its journal says decides, through the same
     * compare-and-set as a fire. Nothing is pushed later: what cannot be done
     * now (the run held elsewhere in this application, no place to handle
     * it, its lease taken) is left to its timer, armed as it was. A run
     * another node that is alive parked is left to it.
     */
    void resumeRefused(String runId) {
        if (runId == null || !ready() || runs.parkedRuns().holds(runId)) {
            return;
        }
        var path = promptSeed(runId).map(EffectRecord.PromptSeed::endpointPath).orElse(null);
        if (path == null || !drivers.containsKey(path)) {
            return;
        }
        logger.debug("Durable run {}: a resume was refused, its park holds it; its park is looked at now", runId);
        fired(new ParkTimers.Armed(runId, path, Instant.now(), 0), false);
    }

    /**
     * Whether {@code record} names a node other than this one that is still
     * alive ({@link EffectJournal#isNodeAlive}): the run is that node's to
     * wake, and the reconcile pass leaves it alone. Each node is asked about
     * once per pass ({@code liveness}); a journal that cannot tell is taken
     * to say it is alive, so a run is never driven twice on a read that
     * failed: the next pass asks again.
     */
    private boolean parkedByAnotherLiveNode(EffectJournal journal, ParkRecord record,
                                            Map<String, Boolean> liveness) {
        var owner = record.owner();
        if (owner == null || owner.equals(runs.ownSpine().owner())) {
            return false;
        }
        return liveness.computeIfAbsent(owner, node -> {
            try {
                return journal.isNodeAlive(node);
            } catch (RuntimeException e) {
                logger.warn("Node {}: whether it is alive could not be read ({}); its parked runs are left to "
                        + "it until the next pass", node, e.toString());
                return true;
            }
        });
    }

    private boolean reconcile(EffectJournal journal, ParkTimers timers, EffectRecord step,
                              Map<String, Boolean> liveness) {
        var runId = step.runId();
        var parked = runs.parkedRuns();
        var heldHere = parked.state(runId).orElse(null);
        if (heldHere != null && heldHere != ParkedRuns.State.PARKED) {
            // Being parked, answered or driven here: what does that decides.
            return false;
        }
        var park = journal.lookupCommitted(runId, EffectKeys.humanInputPark(step.idempotencyKey()));
        if (park.isEmpty()) {
            // A question asked live, or a park record itself: nothing parked on it.
            return false;
        }
        ParkRecord record;
        try {
            record = ParkRecord.decode(park.get().resultPayload());
        } catch (IllegalArgumentException e) {
            logger.debug("Durable run {}: unreadable park record", runId, e);
            return false;
        }
        if (parkedByAnotherLiveNode(journal, record, liveness)) {
            // Parked by another node that is alive: its timer and its answers
            // wake it there. Neither held nor armed here, so it takes no place
            // under this node's cap; a hold this node kept from before that
            // node parked it is let go of.
            if (heldHere == null || !leaveToLiveNode(runId, record.requestId(), ParkedRuns.State.PARKED)) {
                logger.debug("Durable run {}: parked by live node {}; left to it", runId, record.owner());
            }
            return false;
        }
        if (heldHere != null) {
            // Held parked here, by this node's own park: its timer decides.
            return false;
        }
        var seed = promptSeed(runId).orElse(null);
        if (seed == null || seed.endpointPath() == null || !drivers.containsKey(seed.endpointPath())) {
            return false;
        }
        try {
            timers.arm(runId, seed.endpointPath(), record.deadline());
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its park timer could not be armed again ({})", runId, e.toString());
        }
        if (!record.deadline().isAfter(Instant.now())) {
            // Due: its timer, armed in the past, expires it.
            return false;
        }
        if (!parked.hold(runId, ParkedRuns.State.RESTORING, seed.endpointPath(), seed.memoryKey(),
                record.requestId(), record.deadline())) {
            return false;
        }
        submit(runId);
        return true;
    }

    // ------------------------------------------------------------ cancel

    /**
     * End the parked run {@code runId} as an operator cancelling it: its
     * question's step is marked failed and the run terminal (failed), its
     * timer cancelled, its question removed, its hold freed, and its replay
     * buffer ended with a {@code cancelled} frame. A run that is being woken
     * is not cancelled ({@link CancelOutcome#BUSY}).
     */
    public CancelOutcome cancel(String runId) {
        Objects.requireNonNull(runId, "runId");
        var parked = runs.parkedRuns();
        var spine = runs.ownSpine();
        if (!spine.enabled()) {
            return CancelOutcome.NOT_PARKED;
        }
        var journal = spine.journal();
        ParkRecord.Scan scan;
        try {
            scan = ParkRecord.scan(journal.fold(runId)).filter(ParkRecord.Scan::open).orElse(null);
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its journal could not be read to cancel it ({})", runId, e.toString());
            return CancelOutcome.BUSY;
        }
        var state = parked.state(runId).orElse(null);
        final boolean held;
        if (state == ParkedRuns.State.PARKED) {
            if (!parked.transition(runId, ParkedRuns.State.PARKED, ParkedRuns.State.SETTLING)) {
                return CancelOutcome.BUSY;
            }
            held = true;
        } else if (state != null) {
            return CancelOutcome.BUSY;
        } else if (scan != null && hold(runId, ParkedRuns.State.SETTLING, null, scan)) {
            held = false;
        } else {
            return CancelOutcome.NOT_PARKED;
        }
        Runnable undo = () -> {
            if (held) {
                parked.transition(runId, ParkedRuns.State.SETTLING, ParkedRuns.State.PARKED);
            } else {
                parked.finish(runId);
            }
        };
        if (scan == null) {
            undo.run();
            return CancelOutcome.NOT_PARKED;
        }
        try {
            if (!journal.claimLease(runId, spine.owner(), spine.leaseTtl())) {
                undo.run();
                return CancelOutcome.BUSY;
            }
        } catch (RuntimeException e) {
            undo.run();
            logger.warn("Durable run {}: its lease could not be claimed to cancel it ({})", runId, e.toString());
            return CancelOutcome.BUSY;
        }
        // Read again now that nothing else here moves the run: an answer may
        // have woken and finished it since the first read.
        ParkRecord.Scan now;
        try {
            now = ParkRecord.scan(journal.fold(runId)).orElse(null);
        } catch (RuntimeException e) {
            releaseLease(runId);
            undo.run();
            logger.warn("Durable run {}: its journal could not be read again to cancel it ({})", runId,
                    e.toString());
            return CancelOutcome.BUSY;
        }
        if (now == null || !now.open() || !now.stepKey().equals(scan.stepKey())) {
            releaseLease(runId);
            undo.run();
            logger.info("Durable run {}: its question ended before it could be cancelled; not cancelled", runId);
            return CancelOutcome.NOT_PARKED;
        }
        try {
            journal.markFailed(runId, scan.stepKey(), "cancelled by an operator");
            journal.markTerminal(runId, EffectStatus.FAILED);
        } catch (RuntimeException e) {
            releaseLease(runId);
            undo.run();
            logger.warn("Durable run {}: its cancel could not be recorded ({})", runId, e.toString());
            return CancelOutcome.BUSY;
        }
        releaseLease(runId);
        cancelTimer(runId);
        endHere(runId, scan.record().requestId(), RunCancelledException.FRAME_TYPE,
                RunCancelledException.Reason.OPERATOR.wire());
        logger.info("Durable run {}: parked on human input {}, cancelled by an operator", runId,
                scan.record().requestId());
        return CancelOutcome.CANCELLED;
    }

    // ------------------------------------------------------------ give up

    /**
     * Finish {@code runId} as failed, for {@code why}. Every exit that does
     * not finish it leaves it recoverable: its timer armed to try again (the
     * timer that {@code fired}, when its fire gives the run up, so its re-arms
     * still count) and, for a run this wake or restore held ({@code held}),
     * that hold let go of ({@link #letGo}), so the timer's fire, the reconcile
     * pass and a cancel find it as they would any parked run.
     */
    private void giveUp(String runId, ParkRecord.Scan scan, String path, String why, boolean held,
                        ParkTimers.Armed fired) {
        var spine = runs.ownSpine();
        var journal = spine.journal();
        try {
            if (!journal.claimLease(runId, spine.owner(), spine.leaseTtl())) {
                giveUpLater(runId, path, held, fired, DurableRuns.PARK_REARM_MAX);
                return;
            }
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its lease could not be claimed to end it ({}); its timer tries again",
                    runId, e.toString());
            giveUpLater(runId, path, held, fired, DurableRuns.PARK_REARM_MAX);
            return;
        }
        // Read again under the lease: the run may have been woken and finished
        // since the scan this was decided on.
        try {
            var now = ParkRecord.scan(journal.fold(runId)).orElse(null);
            if (now != null && now.live() && !now.stepKey().equals(scan.stepKey())) {
                // Parked again, on another question: that park decides.
                releaseLease(runId);
                giveUpLater(runId, path, held, fired, DurableRuns.PARK_REARM_FIRST);
                logger.info("Durable run {}: parked on another question since; not ended", runId);
                return;
            }
            if (now == null || !now.live()) {
                // It ended (or its question was withdrawn) since: what this node
                // still keeps for it goes, and nothing more is recorded.
                releaseLease(runId);
                forgetEnded(runId);
                logger.info("Durable run {}: no longer held by its park; not ended again", runId);
                return;
            }
            if (parkedByAnotherLiveNode(journal, now.record(), new HashMap<>())) {
                // Parked by another node that is alive: that node ends it, or wakes it.
                releaseLease(runId);
                // This node's own wake held it, as it was (a fire of its timer holds nothing).
                leaveToLiveNode(runId, now.record().requestId(),
                        held ? runs.parkedRuns().state(runId).orElse(null) : null);
                return;
            }
            scan = now;
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its journal could not be read to end it ({}); its timer tries again", runId,
                    e.toString());
            releaseLease(runId);
            giveUpLater(runId, path, held, fired, DurableRuns.PARK_REARM_MAX);
            return;
        }
        try {
            if (scan.open()) {
                journal.markFailed(runId, scan.stepKey(), why);
            } else {
                // Its question ended and stays committed: the park is closed so a
                // later fire does not drive the failed run on.
                runs.ownSpine().closePark(runId);
            }
            journal.markTerminal(runId, EffectStatus.FAILED);
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its end could not be recorded ({}); its timer tries again", runId,
                    e.toString());
            releaseLease(runId);
            giveUpLater(runId, path, held, fired, DurableRuns.PARK_REARM_MAX);
            return;
        }
        releaseLease(runId);
        cancelTimer(runId);
        endHere(runId, scan.record().requestId(), "error", "The run parked on a human's question was ended: " + why);
        logger.error("Durable run {}: parked on human input {}, finished as failed: {}", runId,
                scan.record().requestId(), why);
    }

    /**
     * The give-up of {@code runId} did not finish it: the hold this wake or
     * restore took ({@code held}) is let go of, with no lease held, and its
     * timer armed to fire after {@code delay}: the timer that {@code fired}
     * armed again, its re-arms counted on, or armed anew.
     */
    private void giveUpLater(String runId, String path, boolean held, ParkTimers.Armed fired, Duration delay) {
        if (held) {
            letGo(runId);
        }
        if (fired != null) {
            rearm(fired, Instant.now().plus(delay));
        } else {
            armAt(runId, path, Instant.now().plus(delay));
        }
    }

    /**
     * What this node keeps for {@code runId}, which no park holds any more
     * (it ended), goes: its timer, its hold and its endpoints' state of it.
     * Nothing is recorded, and no lease is touched.
     */
    private void forgetEnded(String runId) {
        cancelTimer(runId);
        runs.parkedRuns().finish(runId);
        failedStarts.remove(runId);
        unarmed.remove(runId);
        for (var driver : drivers.values()) {
            try {
                driver.forget(runId);
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: an endpoint could not let go of it ({})", runId, e.toString());
            }
        }
    }

    /** The end a client following a run here sees once another live node holds it. */
    static final String HANDED_OVER = "The run is held by another node now; reconnect to follow it there";

    /**
     * Let go of what this node keeps for {@code runId}, parked by another
     * node that is alive, which holds it: its hold here ({@code heldAs}, its
     * state as this node holds it, or {@code null} when it is not held here),
     * only while it is still held so (a hold taken since is left to what took
     * it); its timer here; its question ({@code requestId}), no longer pending
     * here, so an answer reaching this node is not recorded here; its run's
     * registration, given up (not kept as a finished run, so a later restore
     * here registers it again and is not taken for a live drive), its replay
     * ended for the clients following it here ({@link #HANDED_OVER}); and what
     * its endpoint kept. The run is not ended: it goes on on
     * that node.
     *
     * @return whether this node let go of it; {@code false} when it is held
     *         here otherwise since
     */
    private boolean leaveToLiveNode(String runId, String requestId, ParkedRuns.State heldAs) {
        var parked = runs.parkedRuns();
        if (heldAs != null ? !parked.finishIf(runId, heldAs) : parked.holds(runId)) {
            // Held here again since (a pass that found that node gone): that hold decides.
            if (heldAs == null) {
                cancelTimer(runId);
            }
            logger.debug("Durable run {}: held here again since; not let go of", runId);
            return false;
        }
        cancelTimer(runId);
        var inputs = settling.get();
        if (inputs != null && requestId != null) {
            inputs.dropParked(requestId);
        }
        failedStarts.remove(runId);
        unarmed.remove(runId);
        if (config != null) {
            try {
                var registry = RunRegistries.of(config);
                registry.lookup(runId).ifPresent(handle -> {
                    // Given up, not kept as a finished run: the id stays free, so a
                    // restore here once that node is gone registers the run again.
                    if (registry.release(handle)) {
                        handle.replayBuffer().parkedOn(null);
                        handle.replayBuffer().terminate("error", HANDED_OVER);
                        handle.executionHandle().cancel();
                    }
                });
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: its registration here could not be ended ({})", runId, e.toString(),
                        e);
            }
        }
        for (var driver : drivers.values()) {
            try {
                driver.forget(runId);
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: an endpoint could not let go of it ({})", runId, e.toString());
            }
        }
        logger.info("Durable run {}: parked by another live node, which holds it; let go of here", runId);
        return true;
    }

    /** A held run whose wake failed to start too often: finished as failed. */
    private void finishFailed(String runId, String why) {
        var path = runs.parkedRuns().lookup(runId).map(ParkedRuns.Parked::endpointPath).orElse(null);
        ParkRecord.Scan scan;
        try {
            scan = ParkRecord.scan(runs.ownSpine().journal().fold(runId)).orElse(null);
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its journal could not be read to end it ({}); its timer tries again", runId,
                    e.toString());
            giveUpLater(runId, path, true, null, DurableRuns.PARK_REARM_MAX);
            return;
        }
        if (scan == null) {
            runs.parkedRuns().finish(runId);
            failedStarts.remove(runId);
            return;
        }
        giveUp(runId, scan, path, why, true, null);
    }

    /**
     * What this node keeps for the run {@code runId} that ended outside a
     * drive goes: its question, its hold, its endpoint's turn, and its replay
     * buffer ends with {@code frameType}.
     */
    private void endHere(String runId, String requestId, String frameType, String payload) {
        var inputs = settling.get();
        if (inputs != null && requestId != null) {
            inputs.dropParked(requestId);
        }
        runs.parkedRuns().finish(runId);
        failedStarts.remove(runId);
        if (config != null) {
            RunRegistries.of(config).lookup(runId).ifPresent(handle -> {
                handle.replayBuffer().parkedOn(null);
                handle.replayBuffer().terminate(frameType, payload);
                // Its end is in the buffer: the registry retires the run.
                handle.executionHandle().cancel();
            });
        }
        for (var driver : drivers.values()) {
            try {
                driver.forget(runId);
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: an endpoint could not let go of it ({})", runId, e.toString());
            }
        }
    }

    // ------------------------------------------------------------ helpers

    /** The run's {@code @Prompt} input, when its journal has a readable one. */
    private Optional<EffectRecord.PromptSeed> promptSeed(String runId) {
        try {
            return runs.ownSpine().journal().lookupCommitted(runId, EffectKeys.promptInput(runId))
                    .map(record -> PromptSeeds.deserialize(record.resultPayload()));
        } catch (RuntimeException e) {
            logger.debug("Durable run {}: unreadable prompt seed", runId, e);
            return Optional.empty();
        }
    }

    /** The parked runs this node holds now. */
    public List<ParkedRuns.Parked> list() {
        return runs.parkedRuns().list();
    }

    private void notParkedOn(String runId) {
        if (config != null) {
            RunRegistries.of(config).lookup(runId).ifPresent(handle -> handle.replayBuffer().parkedOn(null));
        }
    }

    private void releaseLease(String runId) {
        var spine = runs.ownSpine();
        try {
            spine.journal().releaseLease(runId, spine.owner());
        } catch (RuntimeException e) {
            logger.warn("Durable run {}: its lease could not be given back ({}); it lapses", runId, e.toString());
        }
    }

    /** Arm the run's timer to fire soon: its question ended, it is to be driven on. */
    private void armSoon(String runId, String path) {
        armAt(runId, path, Instant.now().plus(DurableRuns.PARK_REARM_FIRST));
    }

    private void armAt(String runId, String path, Instant at) {
        var timers = runs.parkTimers().orElse(null);
        var endpointPath = path != null ? path
                : promptSeed(runId).map(EffectRecord.PromptSeed::endpointPath).orElse(null);
        if (timers == null || endpointPath == null) {
            return;
        }
        try {
            timers.arm(runId, endpointPath, at);
            unarmed.remove(runId);
        } catch (RuntimeException e) {
            if (runs.parkedRuns().holds(runId)) {
                unarmed.add(runId);
            }
            logger.warn("Durable run {}: its park timer could not be armed ({}); the reconcile pass arms it", runId,
                    e.toString());
        }
    }

    private void rearm(ParkTimers.Armed armed, Instant at) {
        var timers = runs.parkTimers().orElse(null);
        if (timers == null) {
            return;
        }
        try {
            timers.rearm(armed, at);
        } catch (RuntimeException e) {
            logger.error("Durable run {}: its park timer could not be armed again; the reconcile pass arms it",
                    armed.runId(), e);
        }
    }

    private void cancelTimer(String runId) {
        runs.parkTimers().ifPresent(timers -> {
            try {
                timers.cancel(runId);
            } catch (RuntimeException e) {
                logger.warn("Durable run {}: its park timer could not be cancelled ({}); its fire finds the run "
                        + "finished", runId, e.toString());
            }
        });
    }
}
