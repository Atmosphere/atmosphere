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

import org.atmosphere.ai.ApplicationProperties;
import org.atmosphere.cpr.AtmosphereConfig;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The {@link RunRegistry} of each application: the runs it started, their replay
 * buffers and owners. Two applications in one JVM each have their own, so a
 * reattach under a run id finds a run of its own application only, and one
 * application's shutdown or registry replacement never drops another's runs
 * (Correctness Invariant #1).
 *
 * <p>An application uses the registry installed on it ({@link #install}, the
 * Spring durable-resume wiring), else one of its own, created on first use.
 * {@link RunRegistryHolder} stays the registry of code with no application, and
 * is the one an application uses while code with no application has
 * {@linkplain RunRegistryHolder#install installed} one there.</p>
 *
 * @since 4.0
 */
public final class RunRegistries {

    /** The configuration property that holds an application's registries. */
    static final String PROPERTY = RunRegistries.class.getName();

    /**
     * Every application's registry, weakly: for the process-wide sweepers that
     * know only a departed client's tracking id ({@link #forEachLive}).
     */
    private static final Set<RunRegistry> LIVE = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));

    private final RunRegistry own = track(new RunRegistry());
    private final AtomicReference<RunRegistry> installed = new AtomicReference<>();

    private RunRegistries() {
    }

    /**
     * The registry of the application {@code config} belongs to: the one
     * installed on it, else the process default when code with no application
     * installed one, else its own. The process default for a {@code null}
     * config or a destroyed application.
     */
    public static RunRegistry of(AtmosphereConfig config) {
        if (config == null) {
            return RunRegistryHolder.get();
        }
        return ApplicationProperties.<RunRegistries>computeIfAbsent(config, PROPERTY, RunRegistries::new)
                .map(RunRegistries::current)
                .orElseGet(RunRegistryHolder::get);
    }

    /** Install {@code registry} as the application's (the Spring durable-resume wiring). */
    public static void install(AtmosphereConfig config, RunRegistry registry) {
        Objects.requireNonNull(registry, "registry");
        ApplicationProperties.<RunRegistries>computeIfAbsent(Objects.requireNonNull(config, "config"),
                PROPERTY, RunRegistries::new).ifPresent(registries -> {
                    registries.installed.set(track(registry));
                });
    }

    /**
     * Remove {@code registry} from the application, when it is still the one
     * installed there: one installed in its place stays.
     *
     * @return whether it was removed
     */
    public static boolean uninstall(AtmosphereConfig config, RunRegistry registry) {
        if (config == null || !(config.properties().get(PROPERTY) instanceof RunRegistries registries)) {
            return false;
        }
        return registries.installed.compareAndSet(registry, null);
    }

    /**
     * Run {@code action} on every live application's registry and the process
     * default: for a process-wide sweep that knows only a departed client
     * (a tracking id is unique to its connection, so every registry may forget it).
     */
    public static void forEachLive(Consumer<RunRegistry> action) {
        List<RunRegistry> snapshot;
        synchronized (LIVE) {
            snapshot = List.copyOf(LIVE);
        }
        var processDefault = RunRegistryHolder.get();
        visit(action, processDefault);
        for (var registry : snapshot) {
            if (registry != processDefault) {
                visit(action, registry);
            }
        }
    }

    /** One registry failing the action does not keep it from the others. */
    private static void visit(Consumer<RunRegistry> action, RunRegistry registry) {
        try {
            action.accept(registry);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(RunRegistries.class)
                    .debug("A run registry failed a process-wide action", e);
        }
    }

    private RunRegistry current() {
        var mine = installed.get();
        if (mine != null) {
            return mine;
        }
        return RunRegistryHolder.installed().orElse(own);
    }

    private static RunRegistry track(RunRegistry registry) {
        LIVE.add(registry);
        return registry;
    }
}
