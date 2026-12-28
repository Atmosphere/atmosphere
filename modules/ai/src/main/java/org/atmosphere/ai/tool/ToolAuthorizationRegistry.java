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
package org.atmosphere.ai.tool;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Authorization requirements attached to a tool by name, for a tool that
 * carries none itself. An {@link org.atmosphere.ai.annotation.Authorize
 * @Authorize} method's requirement is on its {@link ToolDefinition}
 * ({@link ToolDefinition#authorization()}), and so is one set with
 * {@link ToolDefinition.Builder#authorization}: prefer those. This registry
 * remains for code that attached a requirement to a builder-made tool by
 * name, which was the only way before the definition carried it.
 * {@link ToolExecutionHelper#executeWithApproval} reads it only when the
 * tool being run has no requirement of its own.
 *
 * <p>The map is process-wide and keyed by name alone: two tools of one name
 * in two registries (two applications in one JVM, two endpoints with their
 * own tools) share one entry here, the last registered. A requirement that
 * must hold for one of them only belongs on its definition.</p>
 */
public final class ToolAuthorizationRegistry {

    private static final ConcurrentHashMap<String, ToolAuthorization> AUTHORIZATIONS =
            new ConcurrentHashMap<>();

    private ToolAuthorizationRegistry() {
    }

    /**
     * Register an authorization requirement for a tool. Empty
     * authorizations are a no-op so callers can register unconditionally
     * without first checking {@link ToolAuthorization#isEmpty()}.
     */
    public static void register(String toolName, ToolAuthorization authorization) {
        if (toolName == null || toolName.isBlank() || authorization == null
                || authorization.isEmpty()) {
            return;
        }
        AUTHORIZATIONS.put(toolName, authorization);
    }

    /**
     * Look up the authorization requirement for a tool. Returns
     * {@link ToolAuthorization#NONE} when nothing was registered, so
     * callers can always call {@link ToolAuthorization#isAuthorized}
     * without a null check.
     */
    public static ToolAuthorization get(String toolName) {
        if (toolName == null) {
            return ToolAuthorization.NONE;
        }
        return AUTHORIZATIONS.getOrDefault(toolName, ToolAuthorization.NONE);
    }

    /**
     * Remove a tool's authorization requirement. Used by tests for
     * isolation; production code should treat the registry as
     * write-once-on-startup.
     */
    public static void unregister(String toolName) {
        if (toolName != null) {
            AUTHORIZATIONS.remove(toolName);
        }
    }

    /** Test-only: clear every registration. */
    public static void clear() {
        AUTHORIZATIONS.clear();
    }
}
