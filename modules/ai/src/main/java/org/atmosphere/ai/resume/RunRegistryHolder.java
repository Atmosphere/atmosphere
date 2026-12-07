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

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The process default {@link RunRegistry}, for code with no application (a
 * test, a library use). Framework code uses its application's registry
 * ({@link RunRegistries#of}); an application uses this one instead of its own
 * only while code with no application has {@linkplain #install installed} one
 * here, which the Spring and Quarkus integrations never do.
 */
public final class RunRegistryHolder {

    private static final AtomicReference<RunRegistry> HOLDER =
            new AtomicReference<>(new RunRegistry());

    /** Whether the registry held was {@linkplain #install installed}, not the default. */
    private static volatile boolean installed;

    private RunRegistryHolder() {
        // static holder
    }

    /** Install the process-wide registry. */
    public static void install(RunRegistry registry) {
        HOLDER.set(Objects.requireNonNull(registry, "registry"));
        installed = true;
    }

    /** Restore the default in-memory registry. Primarily for tests. */
    public static void reset() {
        installed = false;
        HOLDER.set(new RunRegistry());
    }

    /** The registry {@linkplain #install installed} here, if one is: every application then uses it. */
    public static java.util.Optional<RunRegistry> installed() {
        return installed ? java.util.Optional.of(HOLDER.get()) : java.util.Optional.empty();
    }

    /** Fetch the current registry. Never {@code null}. */
    public static RunRegistry get() {
        return HOLDER.get();
    }
}
