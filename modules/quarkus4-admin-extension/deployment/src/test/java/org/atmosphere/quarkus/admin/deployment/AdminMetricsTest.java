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
package org.atmosphere.quarkus.admin.deployment;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.inject.Inject;
import org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The admin metrics are read from the meters of the application. */
public class AdminMetricsTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClass(AdminMetricsTest.class))
            .overrideConfigKey("quarkus.http.test-port", "0");

    @TestHTTPResource("/api/admin/metrics")
    URL metrics;

    @Inject
    MeterRegistry registry;

    @Test
    public void theMetersOfTheApplicationAreRead() throws Exception {
        // quarkus-micrometer alone has no backend, so no meter keeps a value.
        assertTrue(Metrics.globalRegistry.getRegistries().isEmpty(), "another test left its registry");
        assertTrue(get(metrics.toString()).contains("No Micrometer registry"), "no figure is made up");
        assertEquals("[]", get(metrics + "/all"));

        var backend = new SimpleMeterRegistry();
        Metrics.addRegistry(backend);
        try {
            registry.counter("atmosphere.test.counter").increment(3);

            var snapshot = get(metrics.toString());
            assertFalse(snapshot.contains("No Micrometer registry"), snapshot);
            var meters = get(metrics + "/all");
            var counter = meters.substring(Math.max(0, meters.indexOf("atmosphere.test.counter")));
            assertTrue(meters.contains("atmosphere.test.counter") && counter.contains("3.0"), meters);

            // Created while the application started, before the metrics were installed.
            var broadcasters = LazyAtmosphereConfigurator.getFramework().getBroadcasterFactory().lookupAll().size();
            assertTrue(broadcasters > 0, "the application has broadcasters");
            assertTrue(snapshot.contains("\"activeBroadcasters\":" + broadcasters + ".0"),
                    broadcasters + " broadcasters: " + snapshot);
        } finally {
            Metrics.removeRegistry(backend);
        }
    }

    private static String get(String url) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create(url)).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        }
    }
}
