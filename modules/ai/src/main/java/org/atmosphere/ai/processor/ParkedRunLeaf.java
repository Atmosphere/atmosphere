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

import org.atmosphere.ai.StreamingSession;

import java.util.Optional;

/**
 * The leaf session of a parked run's body driven again with no client: it
 * writes nothing anywhere. The run's capture above it records every frame in
 * the run's replay buffer, from which a client that reattaches, live or later,
 * is written them.
 */
final class ParkedRunLeaf implements StreamingSession {

    private final String runId;
    private volatile boolean closed;

    ParkedRunLeaf(String runId) {
        this.runId = runId;
    }

    @Override
    public String sessionId() {
        return DetachedRunResource.UUID_PREFIX + runId;
    }

    @Override
    public Optional<String> runId() {
        return Optional.of(runId);
    }

    @Override
    public void send(String text) {
        // Nobody is connected: the run's replay buffer holds the frame.
    }

    @Override
    public void sendMetadata(String key, Object value) {
        // Nobody is connected: the run's replay buffer holds the frame.
    }

    @Override
    public void progress(String message) {
        // Nobody is connected: the run's replay buffer holds the frame.
    }

    @Override
    public void complete() {
        closed = true;
    }

    @Override
    public void complete(String summary) {
        closed = true;
    }

    @Override
    public void error(Throwable t) {
        closed = true;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }
}
