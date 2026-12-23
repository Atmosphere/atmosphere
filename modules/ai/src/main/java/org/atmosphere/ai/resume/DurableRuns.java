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

import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.ApplicationProperties;
import org.atmosphere.ai.tool.ToolDefinition;
import org.atmosphere.cpr.AtmosphereConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The durable-run state of one application: its {@link DurableRunSpine} and the
 * re-drive context of each of its {@code @AiEndpoint}s, by path. Two
 * applications in one JVM each have their own, so one's spine, journal and
 * endpoints never serve the other's runs, and an application's shutdown drops
 * them (Correctness Invariant #1).
 *
 * <p>The Spring and Quarkus integrations {@linkplain #install install} the spine
 * they build on the application's own instance. An application that installs
 * none uses {@link DurableRunSpineHolder}'s, the process default, which is
 * disabled unless code with no application installs one there; the same holds
 * for an endpoint path this application has not registered and
 * {@link ResumableEndpointRegistry}.</p>
 *
 * <p>A run's {@link DurableRunContext} is not kept here: it travels with the
 * run's session ({@link DurableRunContext#of}).</p>
 *
 * @since 4.0
 */
public final class DurableRuns {

    private static final Logger logger = LoggerFactory.getLogger(DurableRuns.class);

    /** The configuration property that holds an application's durable-run state. */
    static final String PROPERTY = DurableRuns.class.getName();

    // Disabled: no journal, no lease, nothing of any application.
    private static final DurableRunSpine NO_SPINE = DurableRunSpine.disabled();

    private final AtomicReference<DurableRunSpine> spine = new AtomicReference<>();
    private final ConcurrentHashMap<String, ResumableEndpointRegistry.EndpointContext> endpoints =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<EffectKind>> endpointSteps = new ConcurrentHashMap<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean reported = new AtomicBoolean();
    private final AtomicReference<ParkTimers> parkTimers = new AtomicReference<>();
    private final ParkedRuns parkedRuns;
    private final ParkWakes parkWakes;

    private DurableRuns(int maxParkedRuns, AtmosphereConfig config) {
        this.parkedRuns = new ParkedRuns(maxParkedRuns);
        this.parkWakes = new ParkWakes(this, config);
    }

    /**
     * The durable-run state of the application {@code config} belongs to,
     * created on first use. The application's shutdown drops its spine and
     * endpoints and removes it.
     *
     * @param config the application's configuration
     * @return the application's state; a detached one, with nothing installed,
     *         once the application was destroyed
     */
    public static DurableRuns of(AtmosphereConfig config) {
        Objects.requireNonNull(config, "config");
        return ApplicationProperties.<DurableRuns>computeIfAbsent(config, PROPERTY, () -> {
            var created = new DurableRuns(ParkedRuns.capacityOf(config), config);
            // The application's shutdown drops its spine and endpoints, not only
            // the published reference: a handler still holding it finds nothing.
            config.shutdownHook(created::clear);
            // Once the application started (its endpoints deployed), it logs
            // the steps its durable runs can record (Correctness Invariant #5).
            // The bound on parked runs is read again then too: an init
            // parameter set before the framework initialized (Spring creates
            // this state before) is readable only once it did.
            config.startupHook(framework -> created.started(config));
            return created;
        }, DurableRuns::clear).orElseGet(() -> new DurableRuns(0, null));
    }

    /**
     * The spine this application installed ({@link #install}), else a
     * disabled one: never the process default, which can hold the runs of
     * another application. What parks and wakes runs reads this one.
     */
    DurableRunSpine ownSpine() {
        var own = spine.get();
        return own != null ? own : NO_SPINE;
    }

    /**
     * The application's spine: the one installed here, else the process
     * default ({@link DurableRunSpineHolder#get()}). Never {@code null}.
     */
    public DurableRunSpine spine() {
        var own = spine.get();
        return own != null ? own : DurableRunSpineHolder.get();
    }

    /** Install the application's spine (the Spring or Quarkus durable-runs wiring). */
    public void install(DurableRunSpine installed) {
        spine.set(Objects.requireNonNull(installed, "spine"));
        reportSteps();
        // Before a run of this spine can park: its node is announced in a
        // journal several nodes share, when the park timers run already.
        parkWakes.announce();
        parkWakes.reconcileSoon();
    }

    /**
     * Remove the application's spine, when it is still {@code installed}: a
     * spine another installer put in its place stays.
     *
     * @return whether {@code installed} was removed
     */
    public boolean uninstall(DurableRunSpine installed) {
        if (!spine.compareAndSet(installed, null)) {
            return false;
        }
        // Its node's presence goes with it.
        parkWakes.announce();
        return true;
    }

    /**
     * Register the live re-drive context of the endpoint at {@code endpointPath},
     * so an admin-triggered resume, which starts from only a run id, can rebuild
     * the endpoint's runtime and tool set.
     */
    public void registerEndpoint(String endpointPath, AgentRuntime runtime,
                                 Supplier<List<ToolDefinition>> tools) {
        registerEndpoint(endpointPath, runtime, tools, null);
    }

    /**
     * {@link #registerEndpoint(String, AgentRuntime, Supplier)} for an endpoint
     * whose {@code @Prompt} body {@code redriver} invokes again on a resume.
     *
     * @param redriver the endpoint's body re-driver, or {@code null}
     */
    public void registerEndpoint(String endpointPath, AgentRuntime runtime,
                                 Supplier<List<ToolDefinition>> tools, PromptRedriver redriver) {
        registerEndpoint(endpointPath, runtime, tools, redriver, Set.of());
    }

    /**
     * {@link #registerEndpoint(String, AgentRuntime, Supplier, PromptRedriver)}
     * for an endpoint whose durable runs can record {@code steps}: what the
     * application's startup log reports for it.
     *
     * @param steps the step kinds the endpoint's runs can record
     */
    public void registerEndpoint(String endpointPath, AgentRuntime runtime,
                                 Supplier<List<ToolDefinition>> tools, PromptRedriver redriver,
                                 Set<EffectKind> steps) {
        if (endpointPath != null && runtime != null && tools != null) {
            endpoints.put(endpointPath, new ResumableEndpointRegistry.EndpointContext(runtime, tools, redriver));
            var recorded = steps == null || steps.isEmpty()
                    ? EnumSet.noneOf(EffectKind.class) : EnumSet.copyOf(steps);
            endpointSteps.put(endpointPath, recorded);
            if (reported.get() && spine().enabled()) {
                // Deployed after the application started: reported on its own.
                logger.info("Durable runs: endpoint {} can record {}", endpointPath, recorded);
            }
        }
    }

    /**
     * The step kinds the durable runs of each endpoint of this application
     * can record, by endpoint path, as their endpoints registered them.
     */
    public java.util.Map<String, Set<EffectKind>> steps() {
        return java.util.Map.copyOf(endpointSteps);
    }

    /**
     * Remove the endpoint at {@code endpointPath} when it is still served by
     * {@code runtime}: an endpoint registered in its place stays.
     */
    public void removeEndpoint(String endpointPath, AgentRuntime runtime) {
        if (endpointPath != null) {
            endpoints.computeIfPresent(endpointPath, (path, context) -> {
                if (context.runtime() != runtime) {
                    return context;
                }
                endpointSteps.remove(path);
                return null;
            });
        }
    }

    /**
     * The re-drive context of the endpoint at {@code endpointPath}: this
     * application's, else one registered in the process default
     * ({@link ResumableEndpointRegistry#lookup}).
     */
    public Optional<ResumableEndpointRegistry.EndpointContext> endpoint(String endpointPath) {
        if (endpointPath == null) {
            return Optional.empty();
        }
        var own = endpoints.get(endpointPath);
        return own != null ? Optional.of(own) : ResumableEndpointRegistry.lookup(endpointPath);
    }

    /**
     * Install the application's park timers (the host that owns the timer
     * service), so a run whose question outlives its turn can park: every fire
     * is routed here. Timers installed before are replaced, their fires no
     * longer routed here; nothing is closed (the host owns them).
     */
    public void installParkTimers(ParkTimers timers) {
        Objects.requireNonNull(timers, "timers");
        var previous = parkTimers.getAndSet(timers);
        if (previous != null && previous != timers) {
            previous.onFire(null);
        }
        timers.onFire(this::parkTimerFired);
        parkWakes.start();
        logger.debug("Durable runs: park timers installed ({} parked runs at most)", parkedRuns.capacity());
    }

    /**
     * Remove the application's park timers, when they are still
     * {@code installed}: their fires are no longer routed here. Nothing is
     * closed, and no run parks from now on.
     *
     * @return whether {@code installed} was removed
     */
    public boolean uninstallParkTimers(ParkTimers installed) {
        if (installed == null || !parkTimers.compareAndSet(installed, null)) {
            return false;
        }
        installed.onFire(null);
        parkWakes.stop();
        return true;
    }

    /** The application's park timers, when its host installed them. */
    public Optional<ParkTimers> parkTimers() {
        return Optional.ofNullable(parkTimers.get());
    }

    /** The application's runs parked on a human's question, or on their way in or out of it. */
    public ParkedRuns parkedRuns() {
        return parkedRuns;
    }

    /**
     * Whether a run of this application can park on a question now, as far
     * as what is running tells (Correctness Invariant #5): park timers are
     * installed and running ({@link ParkTimers#running()}), parking is not
     * turned off ({@link ParkedRuns#capacity()}), and the application's own
     * spine drives runs durably over a journal that survives a restart, lists
     * the pending and the committed steps of runs it does not hold, commits
     * conditionally and renews a lease atomically.
     * The process default's spine never parks a run.
     */
    public boolean parkingAvailable() {
        return parkedRuns.capacity() > 0 && parkingRunning();
    }

    /**
     * Whether the run {@code runId} can park on a question now:
     * {@link #parkingAvailable()}, or, for a run this application holds
     * already, being woken or restored ({@link ParkedRuns#reenter}), whatever
     * the cap: such a run parked before and is durable, so turning parking
     * off ({@code 0}) does not expire its question.
     */
    public boolean parkingAvailable(String runId) {
        if (parkingAvailable()) {
            return true;
        }
        var state = parkedRuns.state(runId).orElse(null);
        return (state == ParkedRuns.State.WAKING || state == ParkedRuns.State.RESTORING) && parkingRunning();
    }

    private boolean parkingRunning() {
        var own = spine.get();
        var timers = parkTimers.get();
        if (timers == null || !timers.running() || own == null || !own.enabled()) {
            return false;
        }
        var journal = own.journal();
        return journal.durable() && journal.listsPendingSteps() && journal.listsCommittedSteps()
                && journal.supportsCommitIfPending() && journal.renewsLeaseAtomically();
    }

    /**
     * A park timer fired, on the timer service's thread: handed to
     * {@link ParkWakes}, which does its work on a thread of its own.
     */
    void parkTimerFired(ParkTimers.Armed armed) {
        if (armed == null || parkTimers.get() == null) {
            return;
        }
        parkWakes.fired(armed);
    }

    /**
     * What wakes this application's parked runs: their answers, their timers'
     * fires, the reconcile pass after a restart, an operator's cancel.
     */
    public ParkWakes parkWakes() {
        return parkWakes;
    }

    /**
     * Register what drives the {@code @Prompt} body of a parked run of the
     * endpoint at {@code endpointPath} again (the endpoint, at deploy): its
     * parked runs can be woken from now on.
     */
    public void registerParkDriver(String endpointPath, ParkDriver driver) {
        parkWakes.registerDriver(endpointPath, driver);
    }

    /** Remove the park driver of the endpoint at {@code endpointPath}, when it is still {@code driver}. */
    public void removeParkDriver(String endpointPath, ParkDriver driver) {
        parkWakes.removeDriver(endpointPath, driver);
    }

    /**
     * Whether this application's journal records {@code runId} as held by a
     * park ({@link ParkRecord.Scan#live()}): parked on a human's question it
     * still waits on, or whose question ended while the run is not finished
     * yet. A host that rebuilds its run registry after a restart leaves such
     * a run out, for its park timer or reconcile drives it
     * ({@code RunRegistry.rehydrate}). {@code false} when the journal
     * cannot be read or no spine of this application drives runs durably.
     */
    public boolean parkedInJournal(String runId) {
        var own = spine.get();
        if (runId == null || own == null || !own.enabled()) {
            return false;
        }
        try {
            return own.parkedInJournal(runId);
        } catch (RuntimeException e) {
            logger.debug("Durable run {}: its journal could not be read", runId, e);
            return false;
        }
    }

    /** The first delay a park timer that could not be handled is armed again after. */
    static final java.time.Duration PARK_REARM_FIRST = java.time.Duration.ofSeconds(5);

    /** The longest delay a park timer that could not be handled is armed again after. */
    static final java.time.Duration PARK_REARM_MAX = java.time.Duration.ofMinutes(10);

    /** The delay before the {@code attempt}-th re-arm: doubling from {@link #PARK_REARM_FIRST}, at most {@link #PARK_REARM_MAX}. */
    static java.time.Duration parkRearmDelay(int attempt) {
        var shift = Math.min(Math.max(attempt, 0), 16);
        var delay = PARK_REARM_FIRST.multipliedBy(1L << shift);
        return delay.compareTo(PARK_REARM_MAX) > 0 ? PARK_REARM_MAX : delay;
    }

    /**
     * How long a park timer re-armed {@code attempts} times after firing has
     * at least been firing: the sum of the {@link #parkRearmDelay delays}
     * of its first {@code attempts} re-arms.
     */
    static java.time.Duration parkBackedOff(int attempts) {
        var total = java.time.Duration.ZERO;
        var growing = 0;
        while (growing < attempts && parkRearmDelay(growing).compareTo(PARK_REARM_MAX) < 0) {
            total = total.plus(parkRearmDelay(growing));
            growing++;
        }
        return total.plus(PARK_REARM_MAX.multipliedBy(Math.max(attempts - growing, 0)));
    }

    /** A resumer over the application's spine and endpoints. */
    public DurableRunResumer resumer() {
        // A run its park holds is not resumed: its park timer is looked at
        // instead, in case it was lost (ParkWakes#resumeRefused).
        return new DurableRunResumer(spine(), this::endpoint, parkWakes::resumeRefused);
    }

    private void clear() {
        spine.set(null);
        endpoints.clear();
        endpointSteps.clear();
        // The host owns the timers: their fires are no longer routed here, and
        // what the journal and the timer store hold survives the shutdown.
        var timers = parkTimers.getAndSet(null);
        if (timers != null) {
            timers.onFire(null);
        }
        parkWakes.stop();
        parkWakes.clearDrivers();
        parkedRuns.clear();
    }

    /** The application started: its endpoints are deployed, and its init parameters readable. */
    private void started(AtmosphereConfig config) {
        parkedRuns.resize(ParkedRuns.capacityOf(config));
        started.set(true);
        reportSteps();
    }

    /**
     * Log, once, the steps this application's durable runs can record: when it
     * has started and its spine drives runs durably, whichever comes last
     * (Spring installs the spine before the application starts, Quarkus
     * after). Nothing is logged while durable runs are off.
     */
    private void reportSteps() {
        var current = spine();
        if (!started.get() || !current.enabled() || !reported.compareAndSet(false, true)) {
            return;
        }
        var journal = current.journal();
        var byEndpoint = new TreeMap<String, Set<EffectKind>>(endpointSteps);
        logger.info("Durable runs on (journal {}, {}): {}", journal.name(),
                journal.durable() ? "crash-durable" : "in-memory, not crash-durable",
                byEndpoint.isEmpty() ? "no durable endpoint deployed" : "steps each endpoint can record " + byEndpoint);
    }
}
