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
package org.atmosphere.consoleinfo.defaults;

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
 * {@code /api/console/info} on Spring Boot 3 for an application without the
 * admin plane and with the actuator's default web exposure (health only), as
 * {@code samples/spring-boot-chat} runs under its {@code spring-boot3}
 * profile, which carries no {@code atmosphere-admin}. The Console must be
 * told there is no admin plane, or it probes {@code /api/admin/*} into 404s,
 * and must not be pointed at a {@code /actuator/metrics} that is not served.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = ConsoleInfoDefaultsHttpE2eTest.TestApp.class,
        properties = {
                "atmosphere.packages=org.atmosphere.consoleinfo.defaults",
                "spring.autoconfigure.exclude=org.atmosphere.spring.boot.AtmosphereAdminAutoConfiguration"
        })
class ConsoleInfoDefaultsHttpE2eTest {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void noAdminPlaneIsDeclaredAbsent() {
        var info = info();

        assertThat(info).containsEntry("hasAdmin", false);
        assertThat(info).containsEntry("hasWorkspace", false);
        assertThat(rest.getForEntity("/api/admin/agents", String.class)
                .getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void anUnexposedMetricsEndpointIsNotAdvertised() {
        var info = info();

        assertThat(info).containsEntry("hasActuator", true);
        assertThat(info).containsEntry("hasMetrics", false);
        assertThat(info).doesNotContainKey("metricsPath");
        assertThat(info).doesNotContainKey("metricsFormat");
        assertThat(rest.getForEntity("/actuator/metrics", String.class)
                .getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void noRoomOrPickerWithoutConfiguration() {
        var info = info();

        assertThat(info).doesNotContainKey("room");
        assertThat(info).doesNotContainKey("endpointOptions");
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
