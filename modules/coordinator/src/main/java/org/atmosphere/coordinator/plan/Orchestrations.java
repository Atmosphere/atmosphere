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
package org.atmosphere.coordinator.plan;

import org.atmosphere.ai.ApplicationProperties;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.verifier.ast.Workflow;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The plans the coordinators of one application declared with
 * {@code @Orchestration} and that were verified when they registered, by
 * coordinator and by name. The coordinator processor publishes a
 * coordinator's plans once they all passed verification; the application's
 * shutdown empties and removes the registry. Nothing here is process-wide.
 */
public final class Orchestrations {

    /** The configuration property that holds an application's registry. */
    static final String PROPERTY = Orchestrations.class.getName();

    private final ConcurrentMap<String, Map<String, Workflow>> byCoordinator = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private Orchestrations() {
    }

    /**
     * The registry of the application {@code config} belongs to, created on
     * first use.
     *
     * @param config the application's configuration
     * @return the application's registry; an empty, closed one once the
     *         application was destroyed
     */
    public static Orchestrations of(AtmosphereConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("config is required");
        }
        return ApplicationProperties.<Orchestrations>computeIfAbsent(config, PROPERTY, () -> {
            var created = new Orchestrations();
            config.shutdownHook(created::close);
            return created;
        }, Orchestrations::close).orElseGet(() -> {
            var closed = new Orchestrations();
            closed.close();
            return closed;
        });
    }

    /**
     * Publishes the verified plans of {@code coordinator}, in place of the
     * ones it had. Called by the coordinator processor once every plan of the
     * coordinator passed verification; a closed registry ignores it.
     *
     * @param coordinator the coordinator's name
     * @param plans       its plans
     */
    public void register(String coordinator, Collection<NamedPlan> plans) {
        Objects.requireNonNull(coordinator, "coordinator");
        Objects.requireNonNull(plans, "plans");
        if (closed.get()) {
            return;
        }
        var byName = new LinkedHashMap<String, Workflow>();
        for (var plan : plans) {
            byName.put(plan.name(), plan.plan());
        }
        if (byName.isEmpty()) {
            byCoordinator.remove(coordinator);
        } else {
            byCoordinator.put(coordinator, Collections.unmodifiableMap(byName));
        }
        if (closed.get()) {
            byCoordinator.clear();
        }
    }

    /**
     * The verified plan {@code coordinator} declared under {@code name}.
     *
     * @return the plan, or empty when the coordinator declared none by that name
     */
    public Optional<Workflow> plan(String coordinator, String name) {
        if (coordinator == null || name == null) {
            return Optional.empty();
        }
        var plans = byCoordinator.get(coordinator);
        return plans == null ? Optional.empty() : Optional.ofNullable(plans.get(name));
    }

    /**
     * Every verified plan, by coordinator (sorted) and by name (in
     * declaration order); a read-only snapshot.
     */
    public Map<String, Map<String, Workflow>> plans() {
        return Collections.unmodifiableMap(new TreeMap<>(byCoordinator));
    }

    private void close() {
        closed.set(true);
        byCoordinator.clear();
    }
}
