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

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.atmosphere.admin.AtmosphereAdmin;
import org.atmosphere.admin.metrics.MetricsController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** The admin metrics are read from the application's meter registry. */
class AdminMetricsWiringTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtmosphereAutoConfiguration.class, AtmosphereAdminAutoConfiguration.class));

    @Test
    void theRegistryOfTheApplicationIsRead() {
        var registry = new SimpleMeterRegistry();
        registry.counter("atmosphere.test.counter").increment(3);
        runner.withBean(MeterRegistry.class, () -> registry).run(context -> {
            MetricsController metrics = context.getBean(AtmosphereAdmin.class).metricsController();
            assertThat(metrics).isNotNull();
            assertThat(metrics.listMeters().toString()).contains("atmosphere.test.counter");
        });
    }

    @Test
    void withNoRegistryThereAreNoMetrics() {
        runner.run(context -> {
            MetricsController metrics = context.getBean(AtmosphereAdmin.class).metricsController();
            assertThat(metrics).isNull();
        });
    }

    @Test
    void withTheAdminOffTheApplicationStarts() {
        runner.withPropertyValues("atmosphere.admin.enabled=false")
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(AtmosphereAdmin.class));
    }
}
