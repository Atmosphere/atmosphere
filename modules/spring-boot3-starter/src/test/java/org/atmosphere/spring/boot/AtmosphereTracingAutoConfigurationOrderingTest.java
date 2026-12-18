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

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.Configurations;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the tracing auto-configuration after Boot's {@link OpenTelemetryAutoConfiguration},
 * which creates the {@code OpenTelemetry} bean its {@code @ConditionalOnBean} looks for.
 *
 * <p>Asserts the order Boot's own sorter produces rather than running a context: the
 * OpenTelemetry SDK that auto-configuration needs is not on this module's test
 * classpath. The candidates are passed with the tracing auto-configuration first, and
 * by name it also sorts first, so only the declared ordering can move it.</p>
 */
class AtmosphereTracingAutoConfigurationOrderingTest {

    @Test
    void runsAfterTheAutoConfigurationThatCreatesTheOpenTelemetryBean() {
        var order = List.of(Configurations.getClasses(AutoConfigurations.of(
                AtmosphereTracingAutoConfiguration.class,
                OpenTelemetryAutoConfiguration.class)));

        assertThat(order.indexOf(AtmosphereTracingAutoConfiguration.class))
                .isGreaterThan(order.indexOf(OpenTelemetryAutoConfiguration.class));
    }
}
