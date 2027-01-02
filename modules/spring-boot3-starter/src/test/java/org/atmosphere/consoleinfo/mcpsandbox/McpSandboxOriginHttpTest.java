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
package org.atmosphere.consoleinfo.mcpsandbox;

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
 * The Console of an application that serves MCP Apps from an origin of their
 * own, read over HTTP from a running server. The Console loads the sandbox
 * from the origin {@code /api/console/info} names, and the browser lets it
 * only when the page's policy names the same one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = McpSandboxOriginHttpTest.TestApp.class,
        properties = {
                "atmosphere.packages=org.atmosphere.consoleinfo.mcpsandbox",
                "atmosphere.mcp-sandbox-origin= https://mcp-sandbox.example.com "
        })
class McpSandboxOriginHttpTest {

    private static final String ORIGIN = "https://mcp-sandbox.example.com";

    @Autowired
    private TestRestTemplate rest;

    @Test
    void theConsoleIsToldTheOriginAndAllowedToFrameIt() {
        var info = rest.exchange("/api/console/info", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() { }).getBody();
        assertThat(info).containsKey("mcpEndpoint").containsEntry("mcpSandboxOrigin", ORIGIN);

        var page = rest.getForEntity("/atmosphere/console/", String.class);
        assertThat(page.getStatusCode().value()).isEqualTo(200);
        var policy = page.getHeaders().getFirst("Content-Security-Policy");
        assertThat(policy).containsPattern("frame-src 'self' [^;]*" + ORIGIN.replace(".", "\\.") + ";");
    }

    /** The configured origin serves this page for the Console to frame, so nothing may forbid framing it. */
    @Test
    void theSandboxPageCanBeFramed() {
        var sandbox = rest.getForEntity("/atmosphere/console/sandbox.html", String.class);

        assertThat(sandbox.getStatusCode().value()).isEqualTo(200);
        assertThat(sandbox.getHeaders().containsKey("X-Frame-Options")).isFalse();
        assertThat(sandbox.getHeaders().containsKey("Content-Security-Policy")).isFalse();
    }

    @SpringBootApplication
    static class TestApp {
    }
}
