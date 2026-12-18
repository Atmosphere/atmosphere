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

import io.opentelemetry.api.OpenTelemetry;
import org.atmosphere.metrics.AtmosphereTracing;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the tracing auto-configuration through Boot's own auto-configuration ordering,
 * next to {@link OpenTelemetrySdkAutoConfiguration}, which creates the
 * {@link OpenTelemetry} bean. No bean is registered by hand: a user bean exists before
 * any auto-configuration is evaluated and so would hide an ordering defect.
 */
class AtmosphereTracingAutoConfigurationOrderingTest {

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenTelemetrySdkAutoConfiguration.class,
                    AtmosphereAutoConfiguration.class,
                    AtmosphereTracingAutoConfiguration.class));

    @Test
    void installsTracingOnTheOpenTelemetryBootCreates() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(OpenTelemetry.class);
            assertThat(context).hasSingleBean(AtmosphereTracing.class);
        });
    }
}
