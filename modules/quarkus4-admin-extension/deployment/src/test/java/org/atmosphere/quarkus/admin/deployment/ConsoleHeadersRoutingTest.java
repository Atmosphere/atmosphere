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

import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Console shell is served with its headers, over HTTP on a started
 * application, and no spelling of its path gets it without them: the
 * application also serves {@code META-INF/resources} as static files, and must
 * not answer with the raw page for a path the Console servlet does not take.
 */
public class ConsoleHeadersRoutingTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClass(ConsoleHeadersRoutingTest.class))
            .overrideConfigKey("quarkus.http.test-port", "0");

    @TestHTTPResource("/")
    URL base;

    @Test
    public void theShellIsServedWithItsHeaders() throws Exception {
        for (var path : new String[] {"/atmosphere/console/", "/atmosphere/console/index.html"}) {
            var response = get(path);
            assertEquals(200, response.statusCode(), path);
            assertTrue(response.body().contains("Atmosphere AI Console"), path);
            assertHardened(path, response);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/atmosphere/console/%69ndex.html", "/atmosphere/console//index.html",
            "/atmosphere/console/./index.html", "/atmosphere/console/index.html;x",
            "/atmosphere/console/index.html/", "/atmosphere/console;x/index.html",
            "/atmosphere/%63onsole/index.html", "/atmosphere;x/console/index.html",
            "/atmosphere//console/index.html", "//atmosphere/console/index.html"})
    public void noSpellingOfTheShellIsServedWithoutThem(String path) throws Exception {
        var response = get(path);
        if (response.body().contains("Atmosphere AI Console")) {
            assertHardened(path, response);
        } else {
            assertFalse(response.statusCode() < 400, path + " -> " + response.statusCode());
        }
    }

    private static void assertHardened(String path, HttpResponse<String> response) {
        var headers = response.headers();
        assertTrue(headers.firstValue("Content-Security-Policy").orElse("").contains("frame-ancestors 'none'"),
                path + " -> " + headers);
        assertEquals("DENY", headers.firstValue("X-Frame-Options").orElse(""), path);
        assertEquals("nosniff", headers.firstValue("X-Content-Type-Options").orElse(""), path);
    }

    private HttpResponse<String> get(String path) throws Exception {
        var root = base.toString();
        var uri = URI.create(root.substring(0, root.length() - 1) + path);
        return HttpClient.newHttpClient()
                .send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
