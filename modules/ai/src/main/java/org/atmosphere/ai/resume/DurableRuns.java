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

    private final AtomicReference<DurableRunSpine> spine = new AtomicReference<>();
    private final ConcurrentHashMap<String, ResumableEndpointRegistry.EndpointContext> endpoints =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<EffectKind>> endpointSteps = new ConcurrentHashMap<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean reported = new AtomicBoolean();

    private DurableRuns() {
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
            var created = new DurableRuns();
            // The application's shutdown drops its spine and endpoints, not only
            // the published reference: a handler still holding it finds nothing.
            config.shutdownHook(created::clear);
            // Once the application started (its endpoints deployed), it logs
            // the steps its durable runs can record (Correctness Invariant #5).
            config.startupHook(framework -> created.started());
            return created;
        }, DurableRuns::clear).orElseGet(DurableRuns::new);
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
    }

    /**
     * Remove the application's spine, when it is still {@code installed}: a
     * spine another installer put in its place stays.
     *
     * @return whether {@code installed} was removed
     */
    public boolean uninstall(DurableRunSpine installed) {
        return spine.compareAndSet(installed, null);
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

    /** A resumer over the application's spine and endpoints. */
    public DurableRunResumer resumer() {
        return new DurableRunResumer(spine(), this::endpoint);
    }

    private void clear() {
        spine.set(null);
        endpoints.clear();
        endpointSteps.clear();
    }

    /** The application started: its endpoints are deployed. */
    private void started() {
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
