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
package org.atmosphere.spring.boot;

import java.util.List;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.atmosphere.metrics.AtmosphereMetrics;
import org.atmosphere.ai.governance.GovernanceMetrics;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the atmosphere metrics auto-configuration through Boot's own auto-configuration
 * ordering, next to the auto-configurations that create the {@link MeterRegistry}.
 *
 * <p>No registry is registered by hand: a hand-registered bean is a user bean, which
 * exists before any auto-configuration is evaluated and so hides an ordering defect.
 * Here the registry exists only if Boot's auto-configurations ran first, which is the
 * situation of every application that gets its registry from the actuator.</p>
 */
class AtmosphereMetricsAutoConfigurationOrderingTest {

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    MetricsAutoConfiguration.class,
                    SimpleMetricsExportAutoConfiguration.class,
                    CompositeMeterRegistryAutoConfiguration.class,
                    AtmosphereAutoConfiguration.class,
                    AtmosphereMetricsAutoConfiguration.class,
                    AtmosphereGovernanceMetricsAutoConfiguration.class));

    @Test
    void bindsTheAtmosphereMetersToTheRegistryBootCreates() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(MeterRegistry.class);
            assertThat(context.getBean(MeterRegistry.class)).isInstanceOf(SimpleMeterRegistry.class);
            assertThat(context).hasSingleBean(AtmosphereMetrics.class);
            assertThat(atmosphereMeterNames(context.getBean(MeterRegistry.class)))
                    .contains("atmosphere.connections.active", "atmosphere.messages.broadcast");
        });
    }

    @Test
    void bindsTheAtmosphereMetersWhenTheRegistryComesFromTheCompositeAutoConfiguration() {
        // Without the simple export the registry is the CompositeMeterRegistry that
        // CompositeMeterRegistryAutoConfiguration creates, after every export
        // auto-configuration.
        contextRunner.withPropertyValues("management.simple.metrics.export.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(MeterRegistry.class);
                    assertThat(context.getBean(MeterRegistry.class))
                            .isInstanceOf(CompositeMeterRegistry.class);
                    assertThat(context).hasSingleBean(AtmosphereMetrics.class);
                    assertThat(atmosphereMeterNames(context.getBean(MeterRegistry.class)))
                            .contains("atmosphere.connections.active");
                });
    }

    @Test
    void wiresTheGovernanceMetricsToTheRegistryBootCreates() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(GovernanceMetrics.class);
            assertThat(context.getBean(GovernanceMetrics.class))
                    .isInstanceOf(MicrometerGovernanceMetrics.class);
        });
    }

    private static List<String> atmosphereMeterNames(MeterRegistry registry) {
        return registry.getMeters().stream()
                .map(Meter::getId)
                .map(Meter.Id::getName)
                .filter(name -> name.startsWith("atmosphere."))
                .toList();
    }
}
