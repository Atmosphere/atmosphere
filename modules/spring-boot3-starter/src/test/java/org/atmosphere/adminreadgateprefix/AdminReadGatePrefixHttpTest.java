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
package org.atmosphere.adminreadgateprefix;

import org.atmosphere.auth.TokenValidator;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerTypePredicate;
import org.springframework.web.servlet.config.annotation.PathMatchConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.Principal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The default-deny admin reads of an application that serves its controllers
 * under a path prefix, requested over HTTP from a running server. The servlet
 * filter is mapped to {@code /api/admin/*} and never sees these requests: the
 * gate after routing refuses the anonymous read, serves the reader with a
 * valid token, and leaves the application's own controllers alone.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = AdminReadGatePrefixHttpTest.TestApp.class,
        properties = {"atmosphere.packages=org.atmosphere.adminreadgateprefix",
                "atmosphere.admin.http-write-enabled=true"})
class AdminReadGatePrefixHttpTest {

    @LocalServerPort
    private int port;

    @Test
    void anAnonymousReadUnderThePrefixIsRefused() throws Exception {
        assertEquals(401, get("/v1/api/admin/audit", null).statusCode());
        assertEquals(401, get("/v1/api/admin/audit;x", null).statusCode());
        assertEquals(401, get("/v1/api/admin/journal", "bad").statusCode());
    }

    @Test
    void aReaderWithAValidTokenIsServedUnderThePrefix() throws Exception {
        assertEquals(200, get("/v1/api/admin/audit", "good").statusCode());
    }

    @Test
    void theOpenReadPlaneStaysOpenUnderThePrefix() throws Exception {
        assertEquals(200, get("/v1/api/admin/overview", null).statusCode());
    }

    @Test
    void theApplicationsOwnControllerIsNotGated() throws Exception {
        var response = get("/v1/tenants/acme/api/admin/audit", null);

        assertEquals(200, response.statusCode());
        assertEquals("audit of acme", response.body());
    }

    @Test
    void aWriteUnderThePrefixIsDecidedForTheTokensPrincipal() throws Exception {
        var path = "/v1/api/admin/broadcasters/broadcast";
        assertEquals(401, post(path, null).statusCode());
        assertEquals(401, post(path, "bad").statusCode());
        // The caller is known, so the write gate lets the request through to
        // the handler, which finds no such broadcaster.
        assertEquals(404, post(path, "good").statusCode());
        // The audit rows say who the write gate decided for.
        var audit = get("/v1/api/admin/audit", "good").body();
        assertTrue(audit.contains("\"principal\":\"alice\"") && audit.contains("\"action\":\"broadcast\""), audit);
        assertTrue(audit.contains("broadcast.denied.anonymous"), audit);
    }

    private HttpResponse<String> post(String path, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"broadcasterId\":\"/none\",\"message\":\"m\"}"));
        if (token != null) {
            request.header("X-Atmosphere-Auth", token);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        if (token != null) {
            request.header("X-Atmosphere-Auth", token);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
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

        // Declared here: component scanning skips the classes nested in a test class.
        @Bean
        TenantAuditController tenantAuditController() {
            return new TenantAuditController();
        }

        @Bean
        WebMvcConfigurer controllersUnderAPrefix() {
            return new WebMvcConfigurer() {
                @Override
                public void configurePathMatch(PathMatchConfigurer configurer) {
                    configurer.addPathPrefix("/v1", HandlerTypePredicate.forAnnotation(RestController.class));
                }
            };
        }
    }

    /** A controller of the application whose path happens to contain the admin API's. */
    @RestController
    static class TenantAuditController {

        @GetMapping("/tenants/{tenant}/api/admin/audit")
        String audit(@PathVariable("tenant") String tenant) {
            return "audit of " + tenant;
        }
    }
}
