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

import org.atmosphere.ai.ApplicationProperties;
import org.atmosphere.cpr.AtmosphereConfig;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The AI endpoints of one application. What an endpoint keeps under a
 * tracking id (sessions, replies waiting for a poll, the conversation) is
 * keyed by the id alone, so an endpoint asked to release an id it holds
 * nothing under has to know whether another endpoint of its application is
 * using it. One per application, dropped with it; an endpoint adds itself
 * when it first serves a connection and removes itself when it is destroyed.
 */
final class ApplicationEndpoints {

    private static final String PROPERTY = ApplicationEndpoints.class.getName();

    private final Set<AiEndpointHandler> endpoints = ConcurrentHashMap.newKeySet();

    private ApplicationEndpoints() {
    }

    /** The endpoints of the application {@code config} belongs to; empty once it was destroyed. */
    static Optional<ApplicationEndpoints> of(AtmosphereConfig config) {
        if (config == null) {
            return Optional.empty();
        }
        return ApplicationProperties.<ApplicationEndpoints>computeIfAbsent(config, PROPERTY,
                ApplicationEndpoints::new, held -> held.endpoints.clear());
    }

    void add(AiEndpointHandler endpoint) {
        endpoints.add(endpoint);
    }

    void remove(AiEndpointHandler endpoint) {
        endpoints.remove(endpoint);
    }

    /** Whether an endpoint other than {@code asking} is using the tracking id {@code uuid}. */
    boolean usedAtAnother(String uuid, AiEndpointHandler asking) {
        for (var endpoint : endpoints) {
            if (endpoint != asking && endpoint.usesTrackingId(uuid)) {
                return true;
            }
        }
        return false;
    }
}
