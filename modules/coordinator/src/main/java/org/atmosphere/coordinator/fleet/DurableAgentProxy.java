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
package org.atmosphere.coordinator.fleet;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The proxy a {@link DurableTurnFleet} hands out: {@link #call},
 * {@link #callAsync} and {@link #callWithHandle} are steps of the durable run,
 * replayed from its journal once committed. {@link #stream} is always live.
 */
final class DurableAgentProxy implements AgentProxy {

    private final AgentProxy delegate;
    private final DurableTurnFleet fleet;

    DurableAgentProxy(AgentProxy delegate, DurableTurnFleet fleet) {
        this.delegate = delegate;
        this.fleet = fleet;
    }

    @Override public String name() { return delegate.name(); }
    @Override public String version() { return delegate.version(); }
    @Override public boolean isAvailable() { return delegate.isAvailable(); }
    @Override public int weight() { return delegate.weight(); }
    @Override public boolean isLocal() { return delegate.isLocal(); }
    @Override public int maxTurns() { return delegate.maxTurns(); }

    @Override
    public AgentResult call(String skill, Map<String, Object> args) {
        var step = fleet.prepare(name(), skill, args);
        if (step.replayed() != null) {
            return step.replayed();
        }
        AgentResult result;
        try {
            result = delegate.call(skill, args);
        } catch (RuntimeException e) {
            fleet.abandon(step, String.valueOf(e.getMessage()));
            throw e;
        }
        fleet.settle(step, result);
        return result;
    }

    @Override
    public CompletableFuture<AgentResult> callAsync(String skill, Map<String, Object> args) {
        var step = fleet.prepare(name(), skill, args);
        if (step.replayed() != null) {
            return CompletableFuture.completedFuture(step.replayed());
        }
        CompletableFuture<AgentResult> started;
        try {
            started = delegate.callAsync(skill, args);
        } catch (RuntimeException e) {
            fleet.abandon(step, String.valueOf(e.getMessage()));
            throw e;
        }
        return fleet.settleOnEnd(step, started);
    }

    @Override
    public AgentExecution callWithHandle(String skill, Map<String, Object> args) {
        var step = fleet.prepare(name(), skill, args);
        if (step.replayed() != null) {
            return new AgentExecution.Running(name(), skill, Instant.now(),
                    CompletableFuture.completedFuture(step.replayed()));
        }
        AgentExecution started;
        try {
            started = delegate.callWithHandle(skill, args);
        } catch (RuntimeException e) {
            fleet.abandon(step, String.valueOf(e.getMessage()));
            throw e;
        }
        return fleet.settleOnEnd(step, started);
    }

    @Override
    public void stream(String skill, Map<String, Object> args,
                       Consumer<String> onToken, Runnable onComplete) {
        // A stream's tokens go to the caller as they come: there is no result to replay.
        delegate.stream(skill, args, onToken, onComplete);
    }

    @Override
    public AgentProxy withDispatchMetadata(Map<String, Object> dispatchMetadata) {
        var view = delegate.withDispatchMetadata(dispatchMetadata);
        return view == delegate ? this : new DurableAgentProxy(view, fleet);
    }

    @Override
    public AgentProxy withCancellation(BooleanSupplier cancelled) {
        var view = delegate.withCancellation(cancelled);
        return view == delegate ? this : new DurableAgentProxy(view, fleet);
    }
}
