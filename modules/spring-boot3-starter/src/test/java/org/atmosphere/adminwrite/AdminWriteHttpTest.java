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
package org.atmosphere.adminwrite;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.atmosphere.admin.ControlAuthorizer;
import org.atmosphere.auth.TokenValidator;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.Principal;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The admin writes of a running Spring Boot 3 application whose operator
 * turned {@code atmosphere.admin.http-write-enabled} on: the flag alone opens
 * nothing. A caller without a principal gets 401, one the
 * {@link ControlAuthorizer} or the required role denies gets 403, and one the
 * container or an {@code X-Atmosphere-Auth} token authenticated is served and
 * named in the audit log.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = AdminWriteHttpTest.TestApp.class,
        properties = {"atmosphere.packages=org.atmosphere.adminwrite",
                "atmosphere.admin.http-write-enabled=true",
                "atmosphere.admin.required-role=operator"})
class AdminWriteHttpTest {

    @LocalServerPort
    private int port;

    @Autowired
    private AtmosphereFramework framework;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Test
    void anAnonymousWriteIsRefusedAndDoesNothing() throws Exception {
        framework.getBroadcasterFactory().lookup("/anonymous", true);

        assertEquals(401, destroy("/anonymous").statusCode());
        assertEquals(401, destroy("/anonymous", "X-Atmosphere-Auth", "bad").statusCode());

        assertNotNull(framework.getBroadcasterFactory().lookup("/anonymous", false),
                "the broadcaster must survive a refused destroy");
        assertTrue(audit().contains("destroy_broadcaster.denied.anonymous"), audit());
    }

    /** A new write route cannot be left open by not thinking about it. */
    @Test
    void everyAdminWriteRefusesAnAnonymousCaller() throws Exception {
        var open = new TreeSet<String>();
        var writes = 0;
        for (var mapping : handlerMapping.getHandlerMethods().keySet()) {
            for (var pattern : mapping.getPatternValues()) {
                for (var method : mapping.getMethodsCondition().getMethods()) {
                    if (!pattern.startsWith("/api/admin") || method == RequestMethod.GET) {
                        continue;
                    }
                    writes++;
                    var status = send(method.name(), pattern.replaceAll("\\{[^}]+\\}", "x") + "?id=x")
                            .statusCode();
                    if (status != 401) {
                        open.add(method + " " + pattern + " -> " + status);
                    }
                }
            }
        }
        assertTrue(writes > 0, "the admin API has writes");
        assertEquals(new TreeSet<String>(), open);
    }

    @Test
    void aWriteWithAValidTokenIsServedAndNamesItsCaller() throws Exception {
        framework.getBroadcasterFactory().lookup("/token", true);

        assertEquals(200, destroy("/token", "X-Atmosphere-Auth", "good").statusCode());

        assertNull(framework.getBroadcasterFactory().lookup("/token", false));
        assertTrue(audit().contains("\"principal\":\"alice\""), audit());
    }

    @Test
    void aContainerPrincipalWritesWithTheRequiredRoleOnly() throws Exception {
        framework.getBroadcasterFactory().lookup("/container", true);

        assertEquals(403, destroy("/container", "X-Test-User", "bob").statusCode());
        assertNotNull(framework.getBroadcasterFactory().lookup("/container", false));

        assertEquals(200, destroy("/container", "X-Test-User", "carol", "X-Test-Role", "operator").statusCode());
        assertTrue(audit().contains("\"principal\":\"carol\""), audit());
    }

    @Test
    void theApplicationsAuthorizerDecides() throws Exception {
        framework.getBroadcasterFactory().lookup("/protected", true);

        assertEquals(403, destroy("/protected", "X-Atmosphere-Auth", "good").statusCode());

        assertNotNull(framework.getBroadcasterFactory().lookup("/protected", false));
        assertFalse(audit().isEmpty());
        assertTrue(audit().contains("destroy_broadcaster.denied.authz"), audit());
    }

    private HttpResponse<String> destroy(String broadcaster, String... headers) throws Exception {
        return send("DELETE", "/api/admin/broadcasters/destroy?id=" + broadcaster, headers);
    }

    private String audit() throws Exception {
        return send("GET", "/api/admin/audit", "X-Atmosphere-Auth", "good").body();
    }

    private HttpResponse<String> send(String method, String path, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, "GET".equals(method) ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString("{}"));
        if (headers.length > 0) {
            request.headers(headers);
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
        ControlAuthorizer controlAuthorizer() {
            return (action, target, principal) -> principal != null && !"/protected".equals(target);
        }

        /** Stands in for the container's or Spring Security's authentication. */
        @Bean
        FilterRegistrationBean<Filter> containerAuthentication() {
            var registration = new FilterRegistrationBean<Filter>((request, response, chain) -> {
                var http = (HttpServletRequest) request;
                var user = http.getHeader("X-Test-User");
                chain.doFilter(user == null ? request : new HttpServletRequestWrapper(http) {
                    @Override
                    public Principal getUserPrincipal() {
                        return () -> user;
                    }

                    @Override
                    public boolean isUserInRole(String role) {
                        return role.equals(http.getHeader("X-Test-Role"));
                    }
                }, response);
            });
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return registration;
        }
    }
}
