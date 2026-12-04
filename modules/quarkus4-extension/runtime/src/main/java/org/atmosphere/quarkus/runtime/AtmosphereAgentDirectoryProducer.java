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
package org.atmosphere.quarkus.runtime;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import org.atmosphere.ai.invoke.AgentDirectory;

/**
 * Produces the application's {@link AgentDirectory}: the {@code @Agent},
 * {@code @Coordinator} and {@code @AiEndpoint} targets Java code in this
 * application can call in-process. It is the framework's own directory, which
 * the annotation processors fill at startup; the producer waits for the
 * framework like a WebSocket endpoint does, so a bean created before
 * Atmosphere starts should inject {@code Instance<AgentDirectory>} and resolve
 * it later.
 *
 * <p>There is no disposer: the framework owns the directory and its shutdown
 * empties it (Correctness Invariant #1). There is no override hook either: a
 * directory of the application's own would not be the one the processors
 * register into.</p>
 */
@ApplicationScoped
public class AtmosphereAgentDirectoryProducer {

    /**
     * The framework's directory.
     *
     * @return the directory the framework's processors register into
     */
    @Produces
    @Singleton
    public AgentDirectory agentDirectory() {
        return AgentDirectory.of(LazyAtmosphereConfigurator.awaitFramework().getAtmosphereConfig());
    }
}
