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
package org.atmosphere.adminreadgate;

import org.atmosphere.auth.TokenValidator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The default-deny admin reads, requested over HTTP from a running server
 * under every spelling Spring MVC routes to the same handler. The gate has to
 * refuse the handler, however its path is written: a {@code ;} parameter, a
 * percent-encoded character, a repeated or trailing slash.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = AdminReadGateRoutingHttpTest.TestApp.class,
        properties = "atmosphere.packages=org.atmosphere.adminreadgate")
class AdminReadGateRoutingHttpTest {

    /** Reads refused to an anonymous caller out of the box. */
    private static final List<String> GATED = List.of("audit", "journal", "journal/c1", "journal/c1/log", "tape/runs", "tape/runs/r1/steps",
            "tape/runs/r1/replay", "ai/dev/inspector", "ai/lineage", "governance/decisions",
            "agents/shop/plan", "agents/shop/files", "agents/shop/files/content",
            "journal/c1/tree", "agents/shop/rules", "agents/shop/facts", "agents/shop/conversation/s1",
            "workflow", "workflow/wf-1", "workflow/approvals", "evals/runs", "evals/runs/r1", "evals/dataset", "evals/dataset/d1",
            "tasks", "tasks/t1");

    @LocalServerPort
    private int port;

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
    private org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping handlerMapping;

    /**
     * The gate after routing is in the chain of the admin handlers: it is what
     * refuses a read whose path the filter did not recognise, by the pattern
     * Spring MVC matched.
     */
    @org.junit.jupiter.api.Test
    void theGateAfterRoutingIsInTheChainOfAnAdminRead() throws Exception {
        var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/admin/audit");
        var chain = handlerMapping.getHandler(request);

        org.junit.jupiter.api.Assertions.assertNotNull(chain, "the audit read is routed");
        org.junit.jupiter.api.Assertions.assertTrue(chain.getInterceptorList().stream()
                        .anyMatch(i -> i.getClass().getSimpleName().equals("AdminReadGateInterceptor")),
                "the admin read gate must intercept it: " + chain.getInterceptorList());
    }

    static List<String> spellings() {
        var all = new ArrayList<String>();
        for (var path : GATED) {
            var last = path.length() - 1;
            var slash = path.indexOf('/');
            all.add(path);
            all.add(path + ";x");
            all.add(path + ";x=y;z");
            // The last character, percent-encoded.
            all.add(path.substring(0, last) + "%" + Integer.toHexString(path.charAt(last)));
            // The first character, percent-encoded.
            all.add("%" + Integer.toHexString(path.charAt(0)) + path.substring(1));
            all.add(path + "/");
            all.add("/" + path);
            if (slash > 0) {
                all.add(path.substring(0, slash) + ";x" + path.substring(slash));
                all.add(path.substring(0, slash) + "/" + path.substring(slash));
            }
        }
        return all;
    }

    @ParameterizedTest
    @MethodSource("spellings")
    void anonymousReadIsRefusedUnderEverySpelling(String path) throws Exception {
        assertEquals(401, get("/api/admin/" + path, null).statusCode(),
                "an anonymous read of /api/admin/" + path + " must be refused");
    }

    @ParameterizedTest
    @MethodSource("spellings")
    void anonymousReadIsRefusedWithAParameterOnThePrefix(String path) throws Exception {
        assertEquals(401, get("/api;x/admin;y/" + path, null).statusCode(),
                "an anonymous read of /api;x/admin;y/" + path + " must be refused");
        assertEquals(401, get("/api/%61dmin/" + path, null).statusCode(),
                "an anonymous read of /api/%61dmin/" + path + " must be refused");
    }

    /**
     * Every read the admin API serves is either refused to an anonymous
     * caller or named in {@link #OPEN}: a new route that returns recorded
     * content cannot be left open by not thinking about it.
     */
    @org.junit.jupiter.api.Test
    void everyAdminReadIsGatedOrKnownToBeOpen() throws Exception {
        var unclassified = new java.util.TreeSet<String>();
        var stale = new java.util.TreeSet<>(OPEN);
        for (var mapping : handlerMapping.getHandlerMethods().keySet()) {
            var methods = mapping.getMethodsCondition().getMethods();
            if (!methods.isEmpty() && !methods.contains(org.springframework.web.bind.annotation.RequestMethod.GET)) {
                continue;
            }
            for (var pattern : mapping.getPatternValues()) {
                if (!pattern.startsWith("/api/admin")) {
                    continue;
                }
                stale.remove(pattern);
                var status = get(pattern.replaceAll("\\{[^}]+\\}", "x"), null).statusCode();
                if (status == 401 == OPEN.contains(pattern)) {
                    unclassified.add(pattern + " -> " + status);
                }
            }
        }
        assertEquals(java.util.Set.of(), unclassified,
                "an admin read is neither refused to an anonymous caller nor listed as open, or is listed and refused");
        assertEquals(java.util.Set.of(), stale, "listed as open, but no such route");
    }

    /** The reads an anonymous caller is served out of the box: metadata, no recorded content. */
    private static final java.util.Set<String> OPEN = java.util.Set.of(
            "/api/admin/agents", "/api/admin/agents/{agentId}/workspace", "/api/admin/agents/{name}",
            "/api/admin/agents/{name}/sessions", "/api/admin/ai/lineage/status", "/api/admin/broadcasters",
            "/api/admin/broadcasters/detail", "/api/admin/checkpoints", "/api/admin/coordinators",
            "/api/admin/coordinators/{name}/fleet", "/api/admin/coordinators/{name}/health", "/api/admin/evals/baselines",
            "/api/admin/flow", "/api/admin/flow/{coordinationId}", "/api/admin/governance/agt-verify",
            "/api/admin/governance/commitments", "/api/admin/governance/compliance", "/api/admin/governance/health",
            "/api/admin/governance/owasp", "/api/admin/governance/policies", "/api/admin/governance/summary",
            "/api/admin/handlers", "/api/admin/interceptors", "/api/admin/mcp/prompts",
            "/api/admin/mcp/resources", "/api/admin/mcp/tools", "/api/admin/metrics",
            "/api/admin/metrics/all", "/api/admin/overview", "/api/admin/protocols",
            "/api/admin/resources", "/api/admin/rooms", "/api/admin/runtimes",
            "/api/admin/runtimes/active", "/api/admin/verifier/examples", "/api/admin/verifier/summary",
            "/api/admin/workflow/plans", "/api/admin/workflow/plans/{coordinator}/{name}/verify",
            "/api/admin/workspace/owners");

    @org.junit.jupiter.api.Test
    void theOpenReadPlaneStaysOpen() throws Exception {
        assertEquals(200, get("/api/admin/overview", null).statusCode());
        assertEquals(200, get("/api/admin/overview;x", null).statusCode());
        // Beside the gated /workflow/{id}, and spelled like it.
        for (var plans : List.of("workflow/plans", "workflow/plans;x", "workflow/plan%73", "workflow/plans/ops/p1/verify")) {
            org.junit.jupiter.api.Assertions.assertNotEquals(401, get("/api/admin/" + plans, null).statusCode(), plans);
        }
    }

    @org.junit.jupiter.api.Test
    void anAuthenticatedReaderIsServedUnderEverySpelling() throws Exception {
        assertEquals(200, get("/api/admin/audit", "good").statusCode());
        assertEquals(200, get("/api/admin/audit;x", "good").statusCode());
        assertEquals(200, get("/api/admin/audi%74", "good").statusCode());
        assertEquals(401, get("/api/admin/audit;x", "bad").statusCode());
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
    }
}
