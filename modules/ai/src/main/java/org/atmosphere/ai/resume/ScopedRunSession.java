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

import org.atmosphere.ai.DelegatingStreamingSession;
import org.atmosphere.ai.StreamingSession;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * A session that carries a run's {@link DurableRunContext}: it reports the
 * run's id and offers the context among its injectables, so the journaled
 * seams resolve it ({@link DurableRunContext#of}) on every runtime.
 */
final class ScopedRunSession extends DelegatingStreamingSession {

    private final DurableRunContext context;
    private volatile boolean ended;

    ScopedRunSession(StreamingSession delegate, DurableRunContext context) {
        super(delegate);
        this.context = context;
    }

    @Override
    public Optional<String> runId() {
        return Optional.of(context.runId());
    }

    /** The run is over: from now on this session carries no scope, so nothing journals into it. */
    void end() {
        ended = true;
    }

    @Override
    public Map<Class<?>, Object> injectables() {
        if (ended) {
            return delegate.injectables();
        }
        var carried = new LinkedHashMap<Class<?>, Object>(delegate.injectables());
        carried.put(DurableRunContext.class, context);
        return Map.copyOf(carried);
    }
}
