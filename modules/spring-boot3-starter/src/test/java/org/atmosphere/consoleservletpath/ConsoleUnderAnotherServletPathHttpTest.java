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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Console of an application that moved the Atmosphere servlet off
 * {@code /atmosphere/*}. Nothing of Atmosphere's is behind the Console filter
 * then: Spring's static resource handler is, and it decodes a path before it
 * looks the file up, so a request the filter passes on is answered with the
 * raw shell, without its headers and with the nonce placeholder in it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = ConsoleUnderAnotherServletPathHttpTest.TestApp.class,
        properties = {"atmosphere.packages=org.atmosphere.consoleservletpath",
                "atmosphere.servlet-path=/realtime/*"})
class ConsoleUnderAnotherServletPathHttpTest {

    @LocalServerPort
    private int port;

    @ParameterizedTest
    @ValueSource(strings = {"/atmosphere/console/", "/atmosphere/console/index.html"})
    void theShellIsServedWithItsHeadersAndAFreshNonce(String path) throws Exception {
        var response = get(path);

        assertEquals(200, response.statusCode());
        var headers = response.headers();
        var csp = headers.firstValue("Content-Security-Policy").orElse("");
        var nonce = Pattern.compile("script-src 'nonce-([^']+)'").matcher(csp);
        assertTrue(nonce.find(), "a nonce-based policy, was: " + csp);
        assertTrue(response.body().contains("nonce=\"" + nonce.group(1) + "\""), response.body());
        assertFalse(response.body().contains("__ATMO_CSP_NONCE__"), response.body());
        assertEquals("DENY", headers.firstValue("X-Frame-Options").orElse(""));
        assertEquals("nosniff", headers.firstValue("X-Content-Type-Options").orElse(""));
        assertTrue(headers.firstValue("Cache-Control").orElse("").contains("no-store"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/atmosphere/console/%69ndex.html",
            "/atmosphere/console//index.html",
            "/atmosphere/console/./index.html",
            "/atmosphere/console/index.html;x",
            "/atmosphere/console/index.html/",
            "/atmosphere/console;x/index.html",
            "/atmosphere/%63onsole/index.html",
            "/atmosphere;x/console/index.html",
            "/atmosphere//console/index.html",
            "//atmosphere/console/index.html"})
    void anotherSpellingOfTheShellIsNotFound(String path) throws Exception {
        assertEquals(404, get(path).statusCode(), path);
    }

    @Test
    void aFileTheBundleDoesNotHaveIsNotFound() throws Exception {
        assertEquals(404, get("/atmosphere/console/no-such-file.js").statusCode());
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    @SpringBootApplication
    static class TestApp {
    }
}
