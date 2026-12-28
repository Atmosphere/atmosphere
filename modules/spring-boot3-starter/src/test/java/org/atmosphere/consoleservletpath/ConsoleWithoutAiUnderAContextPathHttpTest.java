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
package org.atmosphere.consoleservletpath;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Console shell keeps its headers in an application that turned the AI
 * auto-configuration off, and in one deployed under a context path, when
 * Spring's static resource handler is what serves {@code /atmosphere/console/*}
 * behind the Console filter.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = ConsoleUnderAnotherServletPathHttpTest.TestApp.class,
        properties = {"atmosphere.packages=org.atmosphere.consoleservletpath",
                "atmosphere.servlet-path=/realtime/*",
                "atmosphere.ai.enabled=false",
                "server.servlet.context-path=/app"})
class ConsoleWithoutAiUnderAContextPathHttpTest {

    @LocalServerPort
    private int port;

    @Test
    void theShellIsServedWithItsHeaders() throws Exception {
        var response = get("/app/atmosphere/console/index.html");

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Security-Policy").orElse("")
                .contains("frame-ancestors 'none'"), response.headers().toString());
        assertEquals("DENY", response.headers().firstValue("X-Frame-Options").orElse(""));
        assertFalse(response.body().contains("__ATMO_CSP_NONCE__"), response.body());
    }

    @Test
    void anotherSpellingOfTheShellIsNotFound() throws Exception {
        assertEquals(404, get("/app/atmosphere/console/%69ndex.html").statusCode());
        assertEquals(404, get("/app/%61tmosphere/console/index.html").statusCode());
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
