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
package org.atmosphere.quarkus.admin.runtime;

import io.micrometer.core.instrument.Metrics;
import org.atmosphere.admin.AtmosphereAdmin;
import org.atmosphere.admin.metrics.MetricsController;

/** The admin metrics, read from where the application publishes them; loaded only with Micrometer on the classpath. */
final class MetricsAdminWiring {

    private MetricsAdminWiring() {
    }

    static void install(AtmosphereAdmin admin) {
        // The Quarkus Micrometer extension adds the application's registries to the global one.
        admin.setMetricsController(new MetricsController(Metrics.globalRegistry));
    }
}
