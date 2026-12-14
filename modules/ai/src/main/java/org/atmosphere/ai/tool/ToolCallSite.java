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

import org.atmosphere.ai.StreamingSession;

import java.util.Map;

/**
 * Where one tool call runs, as {@link ToolExecutionHelper} puts it in the
 * call's injectables under {@code ToolCallSite.class}: the session the call
 * writes its frames to and, under a durable run, the idempotency key the call
 * is recorded under.
 *
 * <p>A tool that asks a person (the built-in {@code ask_human}) emits its
 * question on {@link #session()}, so whatever wraps the turn's session for
 * this call sees it, and derives its question's key from {@link #effectKey()},
 * so the question of a call keeps one identity on every drive of the run,
 * whichever recorded calls a resume replays before it. Other tools do not
 * need it; it does not change what {@link ToolScopes#session(Map)} returns.</p>
 *
 * @param session   the session the call writes to, or {@code null} when it has none
 * @param effectKey the call's {@code TOOL_CALL} idempotency key under a durable
 *                  run, or {@code null} off the durable path
 */
public record ToolCallSite(StreamingSession session, String effectKey) {

    /**
     * The call site in {@code injectables}, when the helper put one there.
     *
     * @param injectables a tool call's injectables (may be {@code null})
     * @return the call site, or {@code null}
     */
    public static ToolCallSite of(Map<Class<?>, Object> injectables) {
        return injectables != null && injectables.get(ToolCallSite.class) instanceof ToolCallSite site
                ? site : null;
    }
}
