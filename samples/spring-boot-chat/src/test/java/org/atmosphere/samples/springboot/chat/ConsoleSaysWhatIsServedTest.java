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
package org.atmosphere.samples.springboot.chat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.util.ClassUtils;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the Console says this application serves, on the Spring Boot line it is
 * built for: only the Spring Boot 4 starter has a WebTransport server and a
 * rooms view.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleSaysWhatIsServedTest {

    private static final boolean HAS_WEB_TRANSPORT = ClassUtils.isPresent(
            "org.atmosphere.spring.boot.webtransport.ReactorNettyTransportServer",
            ConsoleSaysWhatIsServedTest.class.getClassLoader());

    @LocalServerPort
    private int port;

    @Value("${atmosphere.web-transport.enabled}")
    private boolean webTransportEnabled;

    @Test
    void webTransportIsNamedOnlyWhereItIsServed() throws Exception {
        var response = get("/api/console/info");
        assertThat(response.statusCode()).isEqualTo(200);
        var info = new ObjectMapper().readTree(response.body());

        assertThat(webTransportEnabled).isEqualTo(HAS_WEB_TRANSPORT);
        assertThat(info.get("subtitle").asString().contains("WebTransport")).isEqualTo(HAS_WEB_TRANSPORT);
        assertThat(info.get("subtitle").asString()).contains("WebSocket");
        // Not asked of the Spring Boot 4 build: it says so only once its fixed port is bound.
        if (!HAS_WEB_TRANSPORT) {
            assertThat(info.has("webTransport")).isFalse();
        }
    }

    @Test
    void theTabsAreThoseTheServerHasARouteFor() throws Exception {
        var info = new ObjectMapper().readTree(get("/api/console/info").body());

        assertThat(info.get("hasActuator").asBoolean()).isTrue();
        assertThat(get("/actuator/health").statusCode()).isEqualTo(200);
        assertThat(get("/api/admin/rooms").statusCode())
                .isEqualTo(info.get("hasRooms").asBoolean() ? 200 : 404);
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
