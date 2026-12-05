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
package org.atmosphere.ai;

import org.atmosphere.cpr.AtmosphereConfig;

import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Publishes a value in an application's {@link AtmosphereConfig#properties()}
 * for the life of that application: the application's shutdown removes what
 * this published, and a destroyed application gets nothing published.
 *
 * <p>Framework code that keeps a per-application registry in the property bag
 * (a serving handler, the agents' state, the coordinators' fleets, the
 * protocol bridges) publishes it here, so a registration that races the
 * application's shutdown does not leave the registry behind it, reachable
 * through the configuration and holding the application's objects.</p>
 */
public final class ApplicationProperties {

    private ApplicationProperties() {
    }

    /**
     * The value under {@code key}, published from {@code factory} when absent.
     * The application's shutdown removes the value this call published, not
     * one put under the key by anyone else.
     *
     * @param config  the application's configuration
     * @param key     the property key, owned by the caller
     * @param factory creates the value; called only when the key is absent and
     *                the application is not destroyed
     * @param <T>     the value's type; every publisher of {@code key} uses the same one
     * @return the value, or empty when the application was destroyed and
     *         holds none
     */
    public static <T> Optional<T> computeIfAbsent(AtmosphereConfig config, String key,
                                                  Supplier<? extends T> factory) {
        return computeIfAbsent(config, key, factory, created -> { });
    }

    /**
     * As {@link #computeIfAbsent(AtmosphereConfig, String, Supplier)}, releasing
     * the value {@code factory} created when the application is destroyed
     * while it is being published (the value is then not returned, so the
     * caller cannot release it).
     *
     * @param release releases a value this call created and did not publish
     */
    public static <T> Optional<T> computeIfAbsent(AtmosphereConfig config, String key,
                                                  Supplier<? extends T> factory,
                                                  Consumer<? super T> release) {
        if (config == null || key == null || factory == null || release == null) {
            throw new IllegalArgumentException("config, key, factory and release are required");
        }
        var properties = config.properties();
        synchronized (ApplicationProperties.class) {
            var existing = properties.get(key);
            if (existing != null) {
                // The key's owner publishes a single type under it.
                @SuppressWarnings("unchecked")
                var typed = (T) existing;
                return Optional.of(typed);
            }
            if (destroyed(config)) {
                return Optional.empty();
            }
            T created = factory.get();
            properties.put(key, created);
            config.shutdownHook(() -> properties.remove(key, created));
            if (destroyed(config)) {
                // Destroyed while publishing: the shutdown may have run its
                // hooks before this one was added.
                properties.remove(key, created);
                release.accept(created);
                return Optional.empty();
            }
            return Optional.of(created);
        }
    }

    private static boolean destroyed(AtmosphereConfig config) {
        return config.framework() != null && config.framework().isDestroyed();
    }
}
