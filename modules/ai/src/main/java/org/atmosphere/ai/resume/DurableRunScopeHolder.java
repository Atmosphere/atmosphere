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

import org.atmosphere.ai.StreamingSession;

import java.util.concurrent.ConcurrentHashMap;

/**
 * A process-wide map from {@code runId} to a {@link DurableRunContext}, for
 * code that drives a run with no session to carry its scope. The framework does
 * not use it: a run's scope travels with the run's session, and
 * {@link DurableRunContext#of} reads this map only when the session carries
 * none. Code that installs a scope here removes it on the run's terminal path.
 *
 * @since 4.0
 */
public final class DurableRunScopeHolder {

    private static final ConcurrentHashMap<String, DurableRunContext> SCOPES = new ConcurrentHashMap<>();

    private DurableRunScopeHolder() {
        // static holder
    }

    /** Install the durable scope for a run. */
    public static void install(String runId, DurableRunContext context) {
        if (runId != null && context != null) {
            SCOPES.put(runId, context);
        }
    }

    /** The scope for {@code runId}, or {@code null} if none is installed. */
    public static DurableRunContext get(String runId) {
        return runId == null ? null : SCOPES.get(runId);
    }

    /**
     * The scope for the run the session belongs to, resolved from
     * {@code session.runId()}, or {@code null} when the session carries no
     * run id or no scope is installed (the non-durable fast path).
     */
    public static DurableRunContext current(StreamingSession session) {
        if (session == null) {
            return null;
        }
        return session.runId().map(DurableRunScopeHolder::get).orElse(null);
    }

    /** Remove the scope for a run on the terminal path. */
    public static void remove(String runId) {
        if (runId != null) {
            SCOPES.remove(runId);
        }
    }

    /** Drop all scopes. Primarily for test isolation. */
    public static void clear() {
        SCOPES.clear();
    }
}
