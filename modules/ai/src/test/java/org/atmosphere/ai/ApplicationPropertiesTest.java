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
package org.atmosphere.ai;

import org.atmosphere.ai.batch.BatchServing;
import org.atmosphere.ai.batch.BatchServingRegistrar;
import org.atmosphere.ai.bridge.ProtocolBridge;
import org.atmosphere.ai.bridge.ProtocolBridgeRegistry;
import org.atmosphere.ai.openai.OpenAiServing;
import org.atmosphere.ai.openai.OpenAiServingRegistrar;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The per-application registries kept in the configuration's property bag
 * (the OpenAI and batch serving handlers, the protocol bridges) belong to the
 * application: its shutdown removes what was published, only that, and a
 * destroyed application gets none published.
 */
class ApplicationPropertiesTest {

    private static final String KEY = "org.atmosphere.ai.test.registry";

    private final List<AtmosphereFramework> frameworks = new ArrayList<>();

    @AfterEach
    void destroy() {
        frameworks.forEach(AtmosphereFramework::destroy);
    }

    /** An application whose shutdown hooks the test runs, as AtmosphereConfig#destroy does. */
    private static final class Application {
        final Map<String, Object> properties = new ConcurrentHashMap<>();
        final List<AtmosphereConfig.ShutdownHook> hooks = new ArrayList<>();
        final AtmosphereFramework framework = mock(AtmosphereFramework.class);
        final AtmosphereConfig config = mock(AtmosphereConfig.class);

        Application(boolean servingEnabled) {
            when(framework.getAtmosphereConfig()).thenReturn(config);
            when(config.framework()).thenReturn(framework);
            when(config.properties()).thenReturn(properties);
            when(config.getInitParameter(eq(OpenAiServing.ENABLED_PARAM), eq(false))).thenReturn(servingEnabled);
            when(config.getInitParameter(eq(BatchServing.ENABLED_PARAM), eq(false))).thenReturn(servingEnabled);
            when(config.getInitParameter(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
            doAnswer(i -> {
                hooks.add(i.getArgument(0));
                return config;
            }).when(config).shutdownHook(any());
        }

        void shutdown() {
            hooks.forEach(AtmosphereConfig.ShutdownHook::shutdown);
            hooks.clear();
        }
    }

    private static AiPipeline pipeline() {
        return new AiPipeline(null, "sys", "model", null, null, List.of(), List.of(), null);
    }

    @Test
    void theShutdownRemovesOnlyWhatWasPublished() {
        var app = new Application(false);
        var published = ApplicationProperties.computeIfAbsent(app.config, KEY, Object::new).orElseThrow();
        assertSame(published, ApplicationProperties.computeIfAbsent(app.config, KEY, Object::new).orElseThrow(),
                "the value is published once");

        app.shutdown();
        assertFalse(app.properties.containsKey(KEY), "the shutdown removes the published value");

        var replaced = new Object();
        ApplicationProperties.computeIfAbsent(app.config, KEY, Object::new);
        app.properties.put(KEY, replaced);
        app.shutdown();
        assertSame(replaced, app.properties.get(KEY), "a value someone else put stays");
    }

    @Test
    void aDestroyedApplicationGetsNothingPublished() {
        var app = new Application(false);
        when(app.framework.isDestroyed()).thenReturn(true);
        var released = new ArrayList<Object>();

        assertTrue(ApplicationProperties.computeIfAbsent(app.config, KEY, Object::new, released::add).isEmpty());
        assertFalse(app.properties.containsKey(KEY));
        assertTrue(app.hooks.isEmpty());
        assertTrue(released.isEmpty(), "nothing was created, so nothing is released");
    }

    @Test
    void theOpenAiHandlerLeavesWithItsApplication() {
        var app = new Application(true);
        assertTrue(OpenAiServingRegistrar.registerAgent(app.framework, "demo", pipeline(), null));
        assertTrue(app.properties.containsKey("org.atmosphere.ai.openai.handler"));

        app.shutdown();

        assertFalse(app.properties.containsKey("org.atmosphere.ai.openai.handler"),
                "the application's shutdown removes its OpenAI handler");
    }

    @Test
    void theBatchHandlerLeavesWithItsApplication() {
        var app = new Application(true);
        try {
            assertTrue(BatchServingRegistrar.registerAgent(app.framework, "demo", pipeline(), null));
            assertTrue(BatchServingRegistrar.executor(app.framework).isPresent());

            app.shutdown();

            assertTrue(BatchServingRegistrar.executor(app.framework).isEmpty(),
                    "the application's shutdown removes its batch handler");
        } finally {
            app.properties.values().stream()
                    .filter(org.atmosphere.ai.batch.BatchHandler.class::isInstance)
                    .forEach(h -> ((org.atmosphere.ai.batch.BatchHandler) h).destroy());
        }
    }

    @Test
    void aDestroyedApplicationRegistersNoServingHandler() {
        var app = new Application(true);
        when(app.framework.isDestroyed()).thenReturn(true);

        assertFalse(OpenAiServingRegistrar.registerAgent(app.framework, "demo", pipeline(), null));
        assertFalse(BatchServingRegistrar.registerAgent(app.framework, "demo", pipeline(), null));
        assertTrue(app.properties.isEmpty(), app.properties.toString());
    }

    @Test
    void aValueCreatedWhileTheApplicationIsDestroyedIsReleasedNotPublished() {
        var app = new Application(false);
        // Not destroyed when the call starts, destroyed once the value exists:
        // the shutdown ran its hooks before this call added its own.
        when(app.framework.isDestroyed()).thenReturn(false, true);
        var released = new ArrayList<Object>();
        var created = new ArrayList<Object>();

        var result = ApplicationProperties.computeIfAbsent(app.config, KEY, () -> {
            var value = new Object();
            created.add(value);
            return value;
        }, released::add);

        assertTrue(result.isEmpty(), "a destroyed application gets nothing");
        assertFalse(app.properties.containsKey(KEY), "the value is withdrawn");
        assertEquals(created, released, "the created value is released");
    }

    @Test
    void theProtocolBridgesLeaveWithTheirApplicationAndADestroyedOneInstallsNone() {
        var first = new AtmosphereFramework();
        frameworks.add(first);
        var registry = ProtocolBridgeRegistry.install(first.getAtmosphereConfig(), bridge("a2a")).orElseThrow();
        assertSame(registry, ProtocolBridgeRegistry.installed(first.getAtmosphereConfig().properties()));

        first.destroy();
        assertTrue(ProtocolBridgeRegistry.install(first.getAtmosphereConfig(), bridge("a2a")).isEmpty(),
                "a destroyed application installs no bridge");
        assertFalse(first.getAtmosphereConfig().properties().containsKey(ProtocolBridgeRegistry.PROPERTY),
                "nothing is left behind in the destroyed application's configuration");
    }

    private static ProtocolBridge bridge(String name) {
        var bridge = mock(ProtocolBridge.class);
        when(bridge.name()).thenReturn(name);
        return bridge;
    }
}
