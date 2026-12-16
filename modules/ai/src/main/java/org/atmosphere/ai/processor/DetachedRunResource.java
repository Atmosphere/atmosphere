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
package org.atmosphere.ai.processor;

import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResource;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The resource a parked run's body is driven on again with no client
 * connected: made by the application's resource factory over a request that
 * holds only what the run's request held (its attributes, no roles), with the
 * factory's no-op broadcaster, and never registered where a connection is
 * found by its id. Nothing written to it reaches anyone; the run's frames go
 * to its replay buffer, which a client that reattaches reads.
 */
final class DetachedRunResource {

    /** The request attribute that marks a resource with no client behind it. */
    static final String DETACHED_ATTRIBUTE = "ai.detached";

    /** The id prefix of a detached resource: {@code parked-<runId>}. */
    static final String UUID_PREFIX = "parked-";

    private DetachedRunResource() {
    }

    /**
     * A resource for the body of {@code runId} driven on {@code endpointPath}
     * of the application {@code config}, its request holding {@code attributes}.
     */
    static AtmosphereResource create(AtmosphereConfig config, String runId, String endpointPath,
                                     Map<String, Object> attributes) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(runId, "runId");
        var request = new AtmosphereRequestImpl.Builder()
                .method("POST")
                .requestURI(endpointPath != null ? endpointPath : "/")
                .pathInfo(endpointPath)
                .attributes(new ConcurrentHashMap<>(attributes))
                .build();
        return config.resourcesFactory().create(config, UUID_PREFIX + runId, request);
    }
}
