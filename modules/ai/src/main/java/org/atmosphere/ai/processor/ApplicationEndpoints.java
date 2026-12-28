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
 * The AI endpoints of one application, and which of them each tracking id
 * is in use at. What an endpoint keeps under a tracking id (sessions, replies
 * waiting for a poll, the conversation) is keyed by the id alone, so one id
 * is one endpoint's at a time: a connection or a close message that names, at
 * another endpoint, an id in use here would release or carry on what this
 * endpoint keeps under it. The decision is made here, in one place for the
 * application, so two endpoints cannot both take an id at the same moment.
 *
 * <p>One per application, dropped with it. An endpoint joins when it first
 * serves a connection and leaves, with every id it held, when it is
 * destroyed. An id is released by its endpoint when the endpoint keeps
 * nothing under it any more, and at each pass of the AI sweeper for the ids a
 * release was not asked for ({@link #releaseUnused}). Bounded by
 * {@link #MAX_HELD}: past it no new id is taken until some are released.</p>
 */
final class ApplicationEndpoints {

    private static final String PROPERTY = ApplicationEndpoints.class.getName();

    /** Bound on the ids held at once across the endpoints of the application. */
    static final int MAX_HELD = 1_000_000;

    /** What {@link #hold} decided. */
    enum Hold {
        /** The id is the asking endpoint's. */
        MINE,
        /** The id is in use at another endpoint of the application. */
        ANOTHERS,
        /** No more ids can be held: see {@link #MAX_HELD}. */
        FULL
    }

    private record Held(AiEndpointHandler endpoint, long sinceNanos) {
    }

    private final Set<AiEndpointHandler> endpoints = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Held> held = new ConcurrentHashMap<>();

    private ApplicationEndpoints() {
    }

    /** The endpoints of the application {@code config} belongs to; empty once it was destroyed. */
    static Optional<ApplicationEndpoints> of(AtmosphereConfig config) {
        if (config == null || config.properties() == null) {
            return Optional.empty();
        }
        return ApplicationProperties.<ApplicationEndpoints>computeIfAbsent(config, PROPERTY,
                ApplicationEndpoints::new, ApplicationEndpoints::clear);
    }

    void add(AiEndpointHandler endpoint) {
        endpoints.add(endpoint);
    }

    /** {@code endpoint} was destroyed: it leaves, and every id it held is free. */
    void remove(AiEndpointHandler endpoint) {
        endpoints.remove(endpoint);
        held.values().removeIf(entry -> entry.endpoint() == endpoint);
    }

    private void clear() {
        endpoints.clear();
        held.clear();
    }

    /**
     * Take the tracking id {@code uuid} for {@code asking}, in one step with
     * the check that no other endpoint has it. An id whose endpoint was
     * destroyed is free.
     */
    Hold hold(String uuid, AiEndpointHandler asking) {
        var full = new boolean[1];
        var now = System.nanoTime();
        var entry = held.compute(uuid, (id, current) -> {
            if (current != null && (current.endpoint() == asking || endpoints.contains(current.endpoint()))) {
                return current;
            }
            if (current == null && held.size() >= MAX_HELD) {
                full[0] = true;
                return null;
            }
            return new Held(asking, now);
        });
        if (entry == null) {
            return full[0] ? Hold.FULL : Hold.ANOTHERS;
        }
        return entry.endpoint() == asking ? Hold.MINE : Hold.ANOTHERS;
    }

    /** {@code endpoint} keeps nothing under {@code uuid} any more: the id is free if it was its own. */
    void release(String uuid, AiEndpointHandler endpoint) {
        held.computeIfPresent(uuid, (id, current) -> current.endpoint() == endpoint ? null : current);
    }

    /** Whether the tracking id {@code uuid} is in use at an endpoint other than {@code asking}. */
    boolean heldByAnother(String uuid, AiEndpointHandler asking) {
        var current = held.get(uuid);
        return current != null && current.endpoint() != asking && endpoints.contains(current.endpoint());
    }

    /**
     * Release the ids {@code endpoint} holds and keeps nothing under, taken
     * longer ago than {@code olderThanNanos}: a connection being admitted
     * holds its id before the endpoint keeps anything under it.
     */
    void releaseUnused(AiEndpointHandler endpoint, long olderThanNanos) {
        var now = System.nanoTime();
        held.forEach((uuid, current) -> {
            if (current.endpoint() == endpoint && now - current.sinceNanos() >= olderThanNanos
                    && !endpoint.usesTrackingId(uuid)) {
                held.computeIfPresent(uuid, (id, latest) ->
                        latest == current && !endpoint.usesTrackingId(id) ? null : latest);
            }
        });
    }

    /** The number of ids held across the application's endpoints. */
    int held() {
        return held.size();
    }
}
