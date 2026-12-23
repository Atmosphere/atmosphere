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
package org.atmosphere.admin.workflow;

import org.atmosphere.coordinator.fleet.AgentCall;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.coordinator.fleet.AgentProxy;
import org.atmosphere.coordinator.fleet.AgentResult;
import org.atmosphere.coordinator.fleet.DefaultAgentFleet;
import org.atmosphere.coordinator.fleet.DefaultAgentProxy;
import org.atmosphere.coordinator.transport.AgentTransport;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Scripted agents behind a real {@link DefaultAgentFleet}, so both workflow
 * engines dispatch through the same fleet: the graph engine through
 * {@code pipeline}/{@code parallel}, the plan engine through
 * {@code AgentFleet.execute}. Every call is recorded with its arguments.
 */
final class RecordingAgents implements AgentTransport {

    final List<AgentCall> dispatched = new CopyOnWriteArrayList<>();
    private final Map<String, Function<String, AgentResult>> script = new ConcurrentHashMap<>();

    /** {@code agent} answers {@code fn} of its {@code input} argument. */
    RecordingAgents respond(String agent, Function<String, String> fn) {
        script.put(agent, input -> new AgentResult(agent, "run", fn.apply(input), Map.of(), Duration.ZERO, true));
        return this;
    }

    /** {@code agent} fails with {@code error}. */
    RecordingAgents failWith(String agent, String error) {
        script.put(agent, input -> AgentResult.failure(agent, "run", error, Duration.ZERO));
        return this;
    }

    /** A fleet of the agents named, each dispatching through these scripted agents. */
    AgentFleet fleet(String... names) {
        var proxies = new LinkedHashMap<String, AgentProxy>();
        for (var name : names) {
            proxies.put(name, new DefaultAgentProxy(name, "1.0.0", 1, true, this));
        }
        return new DefaultAgentFleet(proxies);
    }

    List<String> dispatchedAgents() {
        return dispatched.stream().map(AgentCall::agentName).toList();
    }

    @Override
    public AgentResult send(String agentName, String skill, Map<String, Object> args) {
        dispatched.add(new AgentCall(agentName, skill, args));
        var fn = script.get(agentName);
        if (fn == null) {
            return AgentResult.failure(agentName, skill, "no script for " + agentName, Duration.ZERO);
        }
        return fn.apply(String.valueOf(args.get("input")));
    }

    @Override
    public void stream(String agentName, String skill, Map<String, Object> args,
                       Consumer<String> onToken, Runnable onComplete) {
        throw new UnsupportedOperationException("a workflow never streams");
    }

    @Override
    public boolean isAvailable() {
        return true;
    }
}
