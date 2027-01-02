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
package org.atmosphere.consoleinfo.exposed;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /api/console/info} on Spring Boot 3, read over HTTP the way the
 * Console reads it, for an application configured like
 * {@code samples/spring-boot-chat}: an explicit console endpoint, a Room
 * Protocol room, and the actuator metrics endpoint exposed. Without these
 * fields the Console fell back to {@code /atmosphere/ai-chat} in demo mode,
 * showed only the Chat tab and never joined the room.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = ConsoleInfoParityHttpE2eTest.TestApp.class,
        properties = {
                "atmosphere.packages=org.atmosphere.consoleinfo.exposed",
                "atmosphere.console-endpoint=/atmosphere/chat",
                "atmosphere.console-room=lobby",
                "atmosphere.console-endpoints=Math=/atmosphere/classroom/math,Code=/atmosphere/classroom/code",
                "management.endpoints.web.exposure.include=health,metrics"
        })
class ConsoleInfoParityHttpE2eTest {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void theConsoleIsPointedAtTheConfiguredEndpointAndRoom() {
        var info = info();

        assertThat(info).containsEntry("endpoint", "/atmosphere/chat");
        assertThat(info).containsEntry("hasChat", true);
        assertThat(info).containsEntry("room", "lobby");
        assertThat(info.get("endpointOptions")).isEqualTo(List.of(
                Map.of("label", "Math", "endpoint", "/atmosphere/classroom/math"),
                Map.of("label", "Code", "endpoint", "/atmosphere/classroom/code")));
    }

    @Test
    void theObservabilityPlaneIsAdvertisedAndServed() {
        var info = info();

        assertThat(info).containsEntry("hasActuator", true);
        assertThat(info).containsEntry("hasMetrics", true);
        assertThat(info).containsEntry("metricsFormat", "actuator");
        assertThat(info).containsEntry("metricsPath", "/actuator/metrics");
        // The advertised path answers, and lists the atmosphere.* meters the
        // Observability tab shows.
        var metrics = rest.getForEntity("/actuator/metrics", String.class);
        assertThat(metrics.getStatusCode().value()).isEqualTo(200);
        assertThat(metrics.getBody()).contains("atmosphere.");
        assertThat(rest.getForEntity("/actuator/health", String.class)
                .getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void everyCapabilityFlagIsAnExplicitBoolean() {
        var info = info();

        // atmosphere-admin is on this module's test classpath, so the admin
        // read plane is live.
        assertThat(info).containsEntry("hasAdmin", true);
        // This starter maps no route behind these tabs: they are reported
        // absent, never left for the Console to probe into a 404.
        assertThat(info).containsEntry("hasWorkspace", false);
        assertThat(info).containsEntry("hasRooms", false);
        assertThat(info).containsEntry("hasInteractions", false);
        assertThat(info).containsEntry("hasVerifier", false);
        assertThat(info).containsEntry("hasCheckpoints", false);
        // This starter has no WebTransport sidecar.
        assertThat(info).doesNotContainKey("webTransport");
    }

    /** The admin plane of this starter serves no governance view: the Console is told, so it does not ask. */
    @Test
    void theGovernanceViewsAreDeclaredAbsentAndAreNotServed() {
        assertThat(info()).containsEntry("hasAdmin", true).containsEntry("hasGovernance", false);
        for (var view : List.of("summary", "policies", "owasp", "commitments")) {
            assertThat(rest.getForEntity("/api/admin/governance/" + view, String.class)
                    .getStatusCode().value()).as(view).isEqualTo(404);
        }
    }

    private Map<String, Object> info() {
        var response = rest.exchange("/api/console/info", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() { });
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody();
    }

    @SpringBootApplication
    static class TestApp {
    }
}
