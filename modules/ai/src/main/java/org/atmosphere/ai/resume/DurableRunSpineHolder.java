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
 * The process default {@link DurableRunSpine}, for code with no application:
 * an application that installs none of its own ({@link DurableRuns#install})
 * drives its runs through this one. The Spring and Quarkus integrations install
 * on their application, never here, so two applications in one JVM never share
 * a spine. The default is {@link DurableRunSpine#disabled()}: a deployment that
 * never opts in pays nothing.
 *
 * @since 4.0
 */
public final class DurableRunSpineHolder {

    private static final AtomicReference<DurableRunSpine> HOLDER =
            new AtomicReference<>(DurableRunSpine.disabled());

    private DurableRunSpineHolder() {
        // static holder
    }

    /** Install the process-wide spine (auto-config opt-in). */
    public static void install(DurableRunSpine spine) {
        HOLDER.set(Objects.requireNonNull(spine, "spine"));
    }

    /** Restore the default disabled spine. Primarily for tests. */
    public static void reset() {
        HOLDER.set(DurableRunSpine.disabled());
    }

    /** Fetch the current spine. Never {@code null}. */
    public static DurableRunSpine get() {
        return HOLDER.get();
    }
}
