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
package org.atmosphere.ai.invoke;

import org.atmosphere.cpr.AtmosphereConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The agents of one application that Java code in the same JVM can send a
 * turn to, by name.
 *
 * <p>There is one directory per {@code AtmosphereFramework}: {@link #of}
 * stores it in the framework's configuration and the framework's shutdown
 * empties and removes it, so two applications in one JVM never see each
 * other's agents. The {@code @Agent} processor registers an agent once its
 * pipeline is built; only agents whose registration completed are listed.</p>
 *
 * <pre>{@code
 * Ticket ticket = AgentDirectory.of(config).agent("support").ask(text, Ticket.class);
 * }</pre>
 */
public final class AgentDirectory {

    private static final Logger logger = LoggerFactory.getLogger(AgentDirectory.class);

    /** The configuration property that holds an application's directory. */
    static final String PROPERTY = AgentDirectory.class.getName();

    private final ConcurrentMap<String, InProcessAgent> agents = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private AgentDirectory() {
    }

    /**
     * The directory of the application {@code config} belongs to, created on
     * first use. The application's shutdown empties and removes it.
     *
     * @param config the application's configuration
     * @return the application's directory; an empty, closed one once the
     *         application was destroyed
     */
    public static AgentDirectory of(AtmosphereConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("config is required");
        }
        synchronized (AgentDirectory.class) {
            if (config.properties().get(PROPERTY) instanceof AgentDirectory existing) {
                return existing;
            }
            var created = new AgentDirectory();
            if (config.framework() != null && config.framework().isDestroyed()) {
                created.close();
                return created;
            }
            config.properties().put(PROPERTY, created);
            config.shutdownHook(() -> {
                created.close();
                config.properties().remove(PROPERTY, created);
            });
            return created;
        }
    }

    /**
     * The agent named {@code name}.
     *
     * @return the agent, or empty when none by that name is registered
     */
    public Optional<InProcessAgent> find(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(agents.get(name));
    }

    /**
     * The agent named {@code name}.
     *
     * @throws NoSuchElementException naming the registered agents when none has that name
     */
    public InProcessAgent agent(String name) {
        return find(name).orElseThrow(() -> new NoSuchElementException(
                "no in-process agent named '" + name + "'; registered: " + names()));
    }

    /** The names of the registered agents, sorted. */
    public Set<String> names() {
        return Set.copyOf(new TreeSet<>(agents.keySet()));
    }

    /**
     * Register an agent. Called by the framework once the agent's pipeline is built.
     *
     * @return {@code false} when the directory is closed or another agent
     *         already has the name (the first one stays)
     */
    public boolean register(InProcessAgent agent) {
        if (agent == null) {
            throw new IllegalArgumentException("agent is required");
        }
        if (closed.get()) {
            return false;
        }
        var previous = agents.putIfAbsent(agent.name(), agent);
        if (previous != null) {
            logger.warn("An in-process agent named '{}' is already registered; the second one is not", agent.name());
            return false;
        }
        if (closed.get()) {
            // Closed while registering: the shutdown already emptied the map.
            agents.remove(agent.name(), agent);
            return false;
        }
        return true;
    }

    /**
     * Remove the agent named {@code name}.
     *
     * @return {@code true} when one was removed
     */
    public boolean unregister(String name) {
        return name != null && agents.remove(name) != null;
    }

    /** Whether the application's shutdown closed this directory. */
    public boolean isClosed() {
        return closed.get();
    }

    private void close() {
        if (closed.compareAndSet(false, true)) {
            agents.clear();
        }
    }
}
