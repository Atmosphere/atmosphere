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
package org.atmosphere.adminspelling;

import org.atmosphere.auth.TokenValidator;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.web.filter.UrlHandlerFilter;
import org.springframework.web.servlet.config.annotation.PathMatchConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.util.pattern.PathPatternParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The admin API of an application whose routing ignores case and a trailing
 * slash, requested over HTTP from a running server. The servlet filter is
 * mapped to {@code /api/admin/*}, which the container compares with case, so
 * {@code /API/ADMIN/audit} reaches the handler without it: whatever spelling
 * the routing accepts, the caller has to be known.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = AdminPathSpellingHttpTest.TestApp.class,
        properties = {"atmosphere.packages=org.atmosphere.adminspelling",
                "atmosphere.admin.http-write-enabled=true"})
class AdminPathSpellingHttpTest {

    /** Reads refused to an anonymous caller out of the box. */
    private static final List<String> GATED = List.of("audit", "journal", "journal/c1", "journal/c1/log",
            "tape/runs", "tape/runs/r1/steps", "tape/runs/r1/replay", "ai/dev/inspector", "ai/lineage",
            "governance/decisions",
            "agents/shop/plan", "agents/shop/files", "agents/shop/files/content", "journal/c1/tree",
            "agents/shop/rules", "agents/shop/facts", "agents/shop/conversation/s1", "workflow", "workflow/wf-1",
            "workflow/approvals", "evals/runs", "evals/runs/r1", "evals/dataset", "evals/dataset/d1",
            "tasks", "tasks/t1");

    @LocalServerPort
    private int port;

    @Autowired
    private AtmosphereFramework framework;

    /** Spellings of {@code path} that this application routes to its handler. */
    private static List<String> routed(String path) {
        var upper = path.toUpperCase(Locale.ROOT);
        var last = upper.length() - 1;
        return List.of(
                "/api/admin/" + path + "/",
                "/api/admin/" + upper,
                "/api/admin/" + upper + "/",
                "/api/admin/" + upper + ";x=y",
                "/api/admin/" + upper.substring(0, last) + "%" + Integer.toHexString(upper.charAt(last)),
                "/API/ADMIN/" + path,
                "/API/ADMIN/" + path + "/",
                "/Api;x/%41dmin;y/" + upper);
    }

    static List<String> gatedReads() {
        var all = new ArrayList<String>();
        GATED.forEach(path -> all.addAll(routed(path)));
        return all;
    }

    @ParameterizedTest
    @MethodSource("gatedReads")
    void anAnonymousReadIsRefused(String path) throws Exception {
        assertEquals(401, send("GET", path, null).statusCode(), path);
        assertEquals(401, send("GET", path, "bad").statusCode(), path);
    }

    /** The spellings above do reach the handler: a caller with a token is served. */
    @Test
    void aReaderWithAValidTokenIsServed() throws Exception {
        for (var path : routed("audit")) {
            assertEquals(200, send("GET", path, "good").statusCode(), path);
        }
    }

    /** Spellings that only some containers and matchers resolve: answered by no admin handler, or refused. */
    @ParameterizedTest
    @ValueSource(strings = {"//api/admin/audit", "/api//admin/audit", "/API//ADMIN/audit", "/API/ADMIN//audit",
            "/api/admin/./audit", "/api/admin/x/../audit", "/API/ADMIN/x/../audit", "/x/../API/ADMIN/audit",
            "/api/admin/%2e/audit", "/api/admin/x/%2e%2e/audit", "/api/admin/..;/admin/audit",
            "/api%2fadmin/audit", "/api/admin%2faudit", "/api/admin/%61udi%74%2f", "/api/admin/audit%00",
            "/api/admin/audit%3bx", "/api/admin/%2561udit"})
    void aSpellingTheServerRewritesIsNotServed(String path) throws Exception {
        var status = send("GET", path, null).statusCode();
        assertTrue(status == 400 || status == 401 || status == 404, path + " -> " + status);
    }

    @Test
    void anAnonymousWriteDoesNothing() throws Exception {
        framework.getBroadcasterFactory().lookup("/kept", true);
        for (var path : routed("broadcasters/destroy")) {
            assertEquals(401, send("DELETE", path + "?id=/kept", null).statusCode(), path);
            assertEquals(401, send("DELETE", path + "?id=/kept", "bad").statusCode(), path);
        }
        assertNotNull(framework.getBroadcasterFactory().lookup("/kept", false));
    }

    @Test
    void aWriteWithAValidTokenIsServed() throws Exception {
        for (var path : routed("broadcasters/destroy")) {
            framework.getBroadcasterFactory().lookup("/removed", true);
            assertEquals(200, send("DELETE", path + "?id=/removed", "good").statusCode(), path);
            assertNull(framework.getBroadcasterFactory().lookup("/removed", false), path);
        }
    }

    /** With every read gated, one that is open by default is refused too. */
    @Test
    void theGeneralReadGateCoversEverySpelling() throws Exception {
        try (var context = SpringApplication.run(TestApp.class, "--server.port=0",
                "--atmosphere.packages=org.atmosphere.adminspelling",
                "--atmosphere.admin.http-read-auth-required=true")) {
            var gated = Integer.parseInt(context.getEnvironment().getProperty("local.server.port"));
            for (var path : routed("overview")) {
                assertEquals(200, send("GET", path, null).statusCode(), path);
                assertEquals(401, send(gated, "GET", path, null).statusCode(), path);
                assertEquals(200, send(gated, "GET", path, "good").statusCode(), path);
            }
        }
    }

    private HttpResponse<String> send(String method, String path, String token) throws Exception {
        return send(port, method, path, token);
    }

    private static HttpResponse<String> send(int port, String method, String path, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            request.header("X-Atmosphere-Auth", token);
        }
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @SpringBootApplication
    static class TestApp {

        @Bean
        TokenValidator tokenValidator() {
            Principal alice = () -> "alice";
            return token -> "good".equals(token)
                    ? new TokenValidator.Valid(alice, Map.of())
                    : new TokenValidator.Invalid("bad token");
        }

        @Bean
        WebMvcConfigurer routingThatIgnoresCase() {
            return new WebMvcConfigurer() {
                @Override
                public void configurePathMatch(PathMatchConfigurer configurer) {
                    var parser = new PathPatternParser();
                    parser.setCaseSensitive(false);
                    configurer.setPatternParser(parser);
                }
            };
        }

        /** Behind the admin filter, which still sees the slash. */
        @Bean
        FilterRegistrationBean<UrlHandlerFilter> routingThatIgnoresATrailingSlash() {
            return new FilterRegistrationBean<>(
                    UrlHandlerFilter.trailingSlashHandler("/**").wrapRequest().build());
        }
    }
}
