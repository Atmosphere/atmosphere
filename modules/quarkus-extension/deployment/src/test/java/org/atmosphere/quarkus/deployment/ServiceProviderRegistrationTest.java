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
package org.atmosphere.quarkus.deployment;

import io.quarkus.deployment.builditem.nativeimage.ServiceProviderBuildItem;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Quarkus turns off GraalVM's own {@code ServiceLoader} registration, so a native
 * image holds only the providers an extension registers. Without the build step
 * under test every Atmosphere lookup came back empty in a Quarkus native image:
 * the AI registry fell back to its built-in runtime and the coordinator's journal,
 * evaluators and plan verifiers to none.
 */
class ServiceProviderRegistrationTest {

    private static List<ServiceProviderBuildItem> register() {
        var items = new ArrayList<ServiceProviderBuildItem>();
        new AtmosphereProcessor().registerServiceProviders(items::add);
        return items;
    }

    private static List<String> providersOf(List<ServiceProviderBuildItem> items, String iface) {
        return items.stream()
                .filter(i -> i.serviceDescriptorFile().equals("META-INF/services/" + iface))
                .flatMap(i -> i.providers().stream())
                .toList();
    }

    @Test
    void agentRuntimeProvidersAreRegistered() {
        var providers = providersOf(register(), "org.atmosphere.ai.AgentRuntime");

        assertTrue(providers.contains("org.atmosphere.ai.llm.BuiltInAgentRuntime"),
                "the built-in runtime ships in atmosphere-ai's service file and must be "
                        + "registered: " + providers);
    }

    @Test
    void providersOfEveryAtmosphereModuleOnTheClasspathAreRegistered() {
        var items = register();

        assertFalse(providersOf(items, "org.atmosphere.inject.Injectable").isEmpty(),
                "atmosphere-runtime's injectables: " + items);
        assertFalse(providersOf(items, "org.atmosphere.coordinator.evaluation.ResultEvaluator")
                        .isEmpty(),
                "atmosphere-coordinator's result evaluators: " + items);
    }

    @Test
    void anInterfaceWithNoProviderProducesNoItem() {
        var empty = register().stream().filter(i -> i.providers().isEmpty()).toList();

        assertTrue(empty.isEmpty(), "only interfaces with providers are registered: " + empty);
    }
}
