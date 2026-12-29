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
package org.atmosphere.spring.boot;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import org.atmosphere.auth.TokenValidator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.security.Principal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression for the opt-in admin-read auth gate
 * ({@code atmosphere.admin.http-read-auth-required}). Closes the P1
 * finding that admin read endpoints (overview, journal, flow) were
 * unauthenticated by default — operators of multi-tenant or
 * untrusted-network deployments flip the flag and reads require the
 * same token chain writes do.
 */
class AdminApiAuthFilterReadGateTest {

    @Test
    void readAuthDisabledByDefault_anonymousGetPassesThrough() throws Exception {
        var env = new MockEnvironment();
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), env);
        var req = new MockHttpServletRequest("GET", "/api/admin/overview");
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(),
                "default posture unchanged — anonymous GET must pass to the "
                + "endpoint so existing demo consoles keep working");
        verify(chain, times(1)).doFilter(any(), any());
    }

    @Test
    void readAuthEnabled_anonymousGetReturns401() throws Exception {
        var env = new MockEnvironment()
                .withProperty("atmosphere.admin.http-read-auth-required", "true");
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), env);
        var req = new MockHttpServletRequest("GET", "/api/admin/overview");
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        assertEquals(401, res.getStatus(),
                "anonymous GET on admin plane must be rejected when the "
                + "read-auth flag is enabled — no leak of operational data");
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void readAuthEnabled_authenticatedGetPassesThrough() throws Exception {
        var env = new MockEnvironment()
                .withProperty("atmosphere.admin.http-read-auth-required", "true");
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorAccepting("demo-token", "demo-user"), env);
        var req = new MockHttpServletRequest("GET", "/api/admin/overview");
        req.addHeader("X-Atmosphere-Auth", "demo-token");
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(),
                "GET with a valid token must pass and carry the resolved "
                + "principal for downstream authorizer checks");
        var captor = ArgumentCaptor.forClass(HttpServletRequest.class);
        verify(chain).doFilter(captor.capture(), any());
        var forwarded = captor.getValue();
        assertEquals("demo-user",
                forwarded.getUserPrincipal() == null ? null : forwarded.getUserPrincipal().getName(),
                "AuthenticatedHttpRequest must surface the resolved principal");
    }

    @Test
    void workspaceContentSurfacesAreDenyByDefaultEvenWithTheReadGateOff() throws Exception {
        // The plan, file-listing and file-content surfaces hold model-written
        // workspace internals — default-DENY regardless of the general read
        // plane (Invariant #6). Regression for the review finding that the
        // Workspace endpoints shipped riding the default-open read plane.
        var env = new MockEnvironment();
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), env);
        for (var path : new String[]{
                "/api/admin/agents/coding-agent/plan",
                "/api/admin/agents/coding-agent/files",
                "/api/admin/agents/coding-agent/files/content"}) {
            var res = new MockHttpServletResponse();
            var chain = Mockito.mock(FilterChain.class);
            filter.doFilter(new MockHttpServletRequest("GET", path), res, chain);
            assertEquals(401, res.getStatus(),
                    "anonymous workspace content read must be denied by default: " + path);
            verify(chain, never()).doFilter(any(), any());
        }
    }

    @Test
    void workspaceOwnersDiscoveryStaysOpenSoTheConsoleProbeDoesNotError() throws Exception {
        // The owners endpoint returns only agent names + plan/fs booleans —
        // the same existence info /api/admin/agents already exposes — and the
        // console probes it on load for EVERY app. Gating it emitted a
        // spurious 401 resource error on consoles that never open the
        // Workspace tab (broke orchestration-primitives' no-JS-errors e2e).
        var env = new MockEnvironment();
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), env);
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(new MockHttpServletRequest(
                "GET", "/api/admin/workspace/owners"), res, chain);

        assertEquals(200, res.getStatus(),
                "the workspace owners discovery probe must stay open by default");
        verify(chain, times(1)).doFilter(any(), any());
    }

    @Test
    void workspaceOptOutFlagReopensTheWorkspaceReads() throws Exception {
        var env = new MockEnvironment()
                .withProperty("atmosphere.admin.workspace-read-auth-required", "false");
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), env);
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(new MockHttpServletRequest(
                "GET", "/api/admin/agents/coding-agent/files/content"), res, chain);

        assertEquals(200, res.getStatus(),
                "the explicit demo opt-out must reopen the workspace reads");
        verify(chain, times(1)).doFilter(any(), any());
    }

    @Test
    void workspaceGateDoesNotTouchTheGeneralReadPlane() throws Exception {
        var env = new MockEnvironment();
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), env);
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(new MockHttpServletRequest("GET", "/api/admin/overview"), res, chain);

        assertEquals(200, res.getStatus(),
                "non-workspace admin reads keep the pre-existing default-open posture");
        verify(chain, times(1)).doFilter(any(), any());
    }

    @Test
    void workspaceReadWithAValidTokenPassesUnderTheDefaultGate() throws Exception {
        var env = new MockEnvironment();
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorAccepting("demo-token", "demo-user"), env);
        var req = new MockHttpServletRequest("GET", "/api/admin/agents/coding-agent/plan");
        req.addHeader("X-Atmosphere-Auth", "demo-token");
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(),
                "an authenticated workspace read must pass the default gate");
        verify(chain, times(1)).doFilter(any(), any());
    }

    @Test
    void readAuthEnabled_writeAnonymousStillPassesToEndpointGuard() throws Exception {
        // Writes have their own guardWrite gate on the endpoint; the filter
        // only gates reads when the flag is on. An anonymous POST must
        // reach the endpoint so the endpoint returns the canonical 401
        // with audit log entry (not the filter's bare 401). Single source
        // of truth for the write decision.
        var env = new MockEnvironment()
                .withProperty("atmosphere.admin.http-read-auth-required", "true");
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), env);
        var req = new MockHttpServletRequest("POST", "/api/admin/broadcasters/broadcast");
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(),
                "anonymous POST must reach the endpoint — guardWrite handles "
                + "the 401 there and records the audit entry; the filter stays "
                + "out of write-side decisions");
        verify(chain, times(1)).doFilter(any(), any());
    }

    @Test
    void readAuthEnabled_noValidatorBean_anonymousGetStillDenied() throws Exception {
        // The filter is now registered unconditionally, so when no
        // TokenValidator bean exists the validator is null. With the read-auth
        // flag on, reads must fail closed (no principal can ever be resolved)
        // rather than the flag being silently ignored — the bug was that
        // @ConditionalOnBean skipped the whole filter without a validator.
        var env = new MockEnvironment()
                .withProperty("atmosphere.admin.http-read-auth-required", "true");
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(null, env);
        var req = new MockHttpServletRequest("GET", "/api/admin/overview");
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        assertEquals(401, res.getStatus(),
                "with the flag on and no validator, admin reads must be denied "
                + "(fail closed), not silently allowed");
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void noValidatorBean_flagOff_anonymousGetPassesThrough() throws Exception {
        // Default posture with no auth stack: filter present but inert.
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                null, new MockEnvironment());
        var req = new MockHttpServletRequest("GET", "/api/admin/overview");
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(),
                "no validator and flag off must remain an open read plane");
        verify(chain, times(1)).doFilter(any(), any());
    }

    @Test
    void contentSurfacesAreDenyByDefaultEvenWithTheReadGateOff() throws Exception {
        // governance/decisions embeds a 200-char preview of the request message
        // AND response plus user/session ids (GovernanceDecisionLog#snapshot);
        // the audit log carries broadcast/unicast message bodies + principals;
        // the coordination journal carries agent-to-agent content; the session
        // tape holds the full pre-redaction prompt + response step stream; the
        // dev inspector retains a 2000-char prompt AND response preview per
        // turn (DevInspectorEntry#PREVIEW_CAP). All hold arbitrary user/model
        // content, so — like the workspace surfaces — they are default-DENY
        // regardless of the general read plane (Inv #6).
        var env = new MockEnvironment();
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), env);
        for (var path : new String[]{
                "/api/admin/governance/decisions",
                "/api/admin/audit",
                "/api/admin/journal",
                "/api/admin/journal/coord-123",
                "/api/admin/journal/coord-123/log",
                "/api/admin/tape/runs",
                "/api/admin/tape/runs/run-abc123/steps",
                "/api/admin/tape/runs/run-abc123/replay",
                "/api/admin/ai/dev/inspector",
                "/api/admin/journal/coord-123/tree",
                "/api/admin/agents/shop/rules",
                "/api/admin/agents/shop/facts",
                "/api/admin/agents/shop/conversation/s1",
                "/api/admin/workflow/approvals",
                "/api/admin/workflow",
                "/api/admin/workflow/wf-1",
                "/api/admin/workflow/plans-2",
                "/api/admin/workflow/{id}",
                "/api/admin/evals/runs",
                "/api/admin/evals/runs/r1",
                "/api/admin/evals/dataset",
                "/api/admin/evals/dataset/d1",
                "/api/admin/tasks",
                "/api/admin/tasks/t1",
                "/api/admin/ai/lineage"}) {
            var res = new MockHttpServletResponse();
            var chain = Mockito.mock(FilterChain.class);
            filter.doFilter(new MockHttpServletRequest("GET", path), res, chain);
            assertEquals(401, res.getStatus(),
                    "anonymous recorded-content read must be denied by default: " + path);
            verify(chain, never()).doFilter(any(), any());
        }
    }

    @Test
    void governanceMetadataSurfacesStayOpenSoTheConsoleAndSiemKeepWorking() throws Exception {
        // Policy metadata and the Ed25519-signed commitment stream carry no
        // user/model content — they must stay on the open read plane so the
        // console governance summary renders and external SIEMs can pull the
        // verifiable commitment records without a token.
        var env = new MockEnvironment();
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), env);
        for (var path : new String[]{
                "/api/admin/flow",
                "/api/admin/flow/c1",
                "/api/admin/evals/baselines",
                "/api/admin/workflow/plans",
                "/api/admin/workflow/plans/ops/onboarding/verify",
                "/api/admin/governance/summary",
                "/api/admin/governance/health",
                "/api/admin/governance/policies",
                "/api/admin/governance/commitments",
                "/api/admin/ai/lineage/status"}) {
            var res = new MockHttpServletResponse();
            var chain = Mockito.mock(FilterChain.class);
            filter.doFilter(new MockHttpServletRequest("GET", path), res, chain);
            assertEquals(200, res.getStatus(),
                    "governance metadata must stay open by default: " + path);
            verify(chain, times(1)).doFilter(any(), any());
        }
    }

    @Test
    void theRefusalHintNamesTheGateThatRefused() throws Exception {
        // The hint named http-read-auth-required on every 401, so an operator
        // refused by the content or workspace gate (with the general gate
        // already off) was told to flip a flag that changed nothing.
        var contentRes = new MockHttpServletResponse();
        new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), new MockEnvironment())
                .doFilter(new MockHttpServletRequest("GET", "/api/admin/ai/lineage"),
                        contentRes, Mockito.mock(FilterChain.class));
        assertEquals(401, contentRes.getStatus());
        assertTrue(contentRes.getContentAsString()
                        .contains("atmosphere.admin.content-read-auth-required=false"),
                contentRes.getContentAsString());

        var workspaceRes = new MockHttpServletResponse();
        new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), new MockEnvironment())
                .doFilter(new MockHttpServletRequest("GET", "/api/admin/agents/coding-agent/plan"),
                        workspaceRes, Mockito.mock(FilterChain.class));
        assertTrue(workspaceRes.getContentAsString()
                        .contains("atmosphere.admin.workspace-read-auth-required=false"),
                workspaceRes.getContentAsString());

        var generalRes = new MockHttpServletResponse();
        new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(),
                new MockEnvironment().withProperty("atmosphere.admin.http-read-auth-required", "true"))
                .doFilter(new MockHttpServletRequest("GET", "/api/admin/broadcasters"),
                        generalRes, Mockito.mock(FilterChain.class));
        assertTrue(generalRes.getContentAsString()
                        .contains("atmosphere.admin.http-read-auth-required=false"),
                generalRes.getContentAsString());
    }

    @Test
    void contentOptOutFlagReopensTheContentReads() throws Exception {
        var env = new MockEnvironment()
                .withProperty("atmosphere.admin.content-read-auth-required", "false");
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), env);
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(new MockHttpServletRequest(
                "GET", "/api/admin/governance/decisions"), res, chain);

        assertEquals(200, res.getStatus(),
                "the explicit demo opt-out must reopen the recorded-content reads");
        verify(chain, times(1)).doFilter(any(), any());
    }

    @Test
    void contentReadWithAValidTokenPassesUnderTheDefaultGate() throws Exception {
        var env = new MockEnvironment();
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorAccepting("demo-token", "demo-user"), env);
        var req = new MockHttpServletRequest("GET", "/api/admin/governance/decisions");
        req.addHeader("X-Atmosphere-Auth", "demo-token");
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus(),
                "an authenticated recorded-content read must pass the default gate");
        verify(chain, times(1)).doFilter(any(), any());
    }

    @Test
    void anonymousContentRead_isRefusedHoweverThePathIsSpelled() throws Exception {
        for (var uri : java.util.List.of("/api/admin/audit;x", "/api/admin/audi%74",
                "/api/admin;x/audit", "/api/admin/audit/", "/api/admin//audit",
                "/api/admin/journal;a=b/c1;x/log", "/api/admin/tape/run%73")) {
            var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                    tokenValidatorRejectingEverything(), new MockEnvironment());
            var req = new MockHttpServletRequest("GET", uri);
            var res = new MockHttpServletResponse();
            var chain = Mockito.mock(FilterChain.class);

            filter.doFilter(req, res, chain);

            assertEquals(401, res.getStatus(), "anonymous read of " + uri);
            verify(chain, never()).doFilter(any(), any());
        }
    }

    /** A slash a segment encoded is part of an id, not a separator: the read stays the gated one. */
    @Test
    void anEncodedSlashInAnId_isStillTheGatedRead() throws Exception {
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), new MockEnvironment());
        var req = new MockHttpServletRequest("GET", "/api/admin/journal/a%2Fb/log");
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        assertEquals(401, res.getStatus());
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void aPathThatCannotBeDecoded_isABadRequest() throws Exception {
        var filter = new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                tokenValidatorRejectingEverything(), new MockEnvironment());
        var req = new MockHttpServletRequest("GET", "/api/admin/audi%zz");
        var res = new MockHttpServletResponse();
        var chain = Mockito.mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        assertEquals(400, res.getStatus());
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void interceptor_refusesAnAnonymousReadOfAGatedHandler() throws Exception {
        var interceptor = interceptor(new MockEnvironment());
        // The last two as an application serving its controllers under a prefix has them.
        for (var pattern : java.util.List.of("/api/admin/audit", "/api/admin/journal/{coordinationId}/log",
                "/api/admin/tape/runs/{runId}/steps", "/v1/api/admin/audit",
                "/api/admin-v2/api/admin/audit",
                // The same routes, reported with a trailing or a repeated slash.
                "/v1/api/admin/audit/", "/api/admin/journal/{coordinationId}/log/",
                "/v1/api/admin//audit")) {
            // The path is one the filter does not read as gated: only the
            // matched handler's pattern says what is being read.
            var req = new MockHttpServletRequest("GET", "/api/admin/overview");
            req.setAttribute(HANDLER_PATTERN, pattern);
            var res = new MockHttpServletResponse();

            assertEquals(false, interceptor.preHandle(req, res, handlerOf(AtmosphereAdminEndpoint.class)), pattern);
            assertEquals(401, res.getStatus(), pattern);
            assertTrue(res.getContentAsString()
                    .contains("atmosphere.admin.content-read-auth-required"), pattern);
        }
    }

    /** A reader the container or Spring Security authenticated is not anonymous, with no Atmosphere token. */
    @Test
    void aReaderTheContainerAuthenticatedPassesEveryReadGate() throws Exception {
        var env = new MockEnvironment();
        for (var general : java.util.List.of("false", "true")) {
            env.setProperty("atmosphere.admin.http-read-auth-required", general);
            for (var path : java.util.List.of("/api/admin/tasks", "/api/admin/audit",
                    "/api/admin/agents/coding-agent/plan")) {
                var req = new MockHttpServletRequest("GET", path);
                req.setUserPrincipal(() -> "operator");
                var chain = new org.springframework.mock.web.MockFilterChain();
                new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(null, env)
                        .doFilter(req, new MockHttpServletResponse(), chain);
                assertTrue(chain.getRequest() != null, path + " reaches its handler");

                req.setAttribute(HANDLER_PATTERN, path);
                assertTrue(interceptor(env).preHandle(req, new MockHttpServletResponse(),
                        handlerOf(AtmosphereAdminEndpoint.class)), path);
                assertEquals(null, req.getAttribute("org.atmosphere.auth.principal"));
            }
        }
        var blank = new MockHttpServletRequest("GET", "/api/admin/tasks");
        blank.setUserPrincipal(() -> " ");
        var refused = new MockHttpServletResponse();
        new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(null, new MockEnvironment())
                .doFilter(blank, refused, new org.springframework.mock.web.MockFilterChain());
        assertEquals(401, refused.getStatus());
    }

    /** The role an admin write asks of a container-authenticated caller is asked for a gated read too. */
    @Test
    void aGatedReadNeedsTheRequiredRoleOfAContainerPrincipal() throws Exception {
        var env = new MockEnvironment().withProperty("atmosphere.admin.required-role", "ops");
        for (var expected : java.util.Map.of("customer", 403, "ops", 200).entrySet()) {
            var req = new MockHttpServletRequest("GET", "/api/admin/audit");
            req.setUserPrincipal(() -> "someone");
            req.addUserRole(expected.getKey());
            var res = new MockHttpServletResponse();
            var chain = new org.springframework.mock.web.MockFilterChain();
            new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(null, env).doFilter(req, res, chain);
            assertEquals(expected.getValue(), res.getStatus(), "filter, role " + expected.getKey());
            assertEquals(expected.getValue() == 200, chain.getRequest() != null);

            req.setAttribute(HANDLER_PATTERN, "/api/admin/audit");
            res = new MockHttpServletResponse();
            assertEquals(expected.getValue() == 200, interceptor(env).preHandle(req, res,
                    handlerOf(AtmosphereAdminEndpoint.class)), "interceptor, role " + expected.getKey());
            assertEquals(expected.getValue(), res.getStatus());
        }
        // An open read asks for no role.
        var open = new MockHttpServletRequest("GET", "/api/admin/overview");
        open.setUserPrincipal(() -> "someone");
        var chain = new org.springframework.mock.web.MockFilterChain();
        new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(null, env)
                .doFilter(open, new MockHttpServletResponse(), chain);
        assertTrue(chain.getRequest() != null);
    }

    @Test
    void interceptor_gatesASubclassOfAnAdminControllerInAnotherPackage() throws Exception {
        var interceptor = interceptor(new MockEnvironment());
        var req = new MockHttpServletRequest("GET", "/v1/api/admin/overview");
        req.setAttribute(HANDLER_PATTERN, "/v1/api/admin/audit");
        var res = new MockHttpServletResponse();

        assertEquals(false, interceptor.preHandle(req, res,
                handlerOf(org.atmosphere.adminreadgateprefix.TenantAdminEndpoint.class)));
        assertEquals(401, res.getStatus());
    }

    /**
     * With suffix pattern matching and a prefix, the pattern Spring MVC
     * reports for {@code GET /v1/api/admin/audit.json} is
     * {@code /v1/api/admin/audit.*}, which names no gated path: the path the
     * handler declares does.
     */
    @Test
    void interceptor_gatesAHandlerByThePathItDeclares() throws Exception {
        var interceptor = interceptor(new MockEnvironment());
        java.lang.reflect.Method audit = null;
        for (var method : AtmosphereAdminEndpoint.class.getDeclaredMethods()) {
            var mapping = method.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class);
            if (mapping != null && java.util.List.of(mapping.value()).contains("/audit")) {
                audit = method;
            }
        }
        var handler = new org.springframework.web.method.HandlerMethod(new AtmosphereAdminEndpoint(null, null, null), audit);
        assertEquals(java.util.List.of("/api/admin/audit"),
                AtmosphereAdminAutoConfiguration.declaredPaths(handler));

        for (var pattern : java.util.List.of("/v1/api/admin/audit.*", "/v1/api/admin/{*rest}")) {
            var req = new MockHttpServletRequest("GET", "/v1/api/admin/audit.json");
            req.setAttribute(HANDLER_PATTERN, pattern);
            var res = new MockHttpServletResponse();

            assertEquals(false, interceptor.preHandle(req, res, handler), pattern);
            assertEquals(401, res.getStatus(), pattern);
        }
    }

    @Test
    void interceptor_servesAnAuthenticatedReaderAndTheOpenReadPlane() throws Exception {
        var interceptor = interceptor(new MockEnvironment());
        var adminHandler = handlerOf(AtmosphereAdminEndpoint.class);

        var authenticated = new MockHttpServletRequest("GET", "/api/admin/audit");
        authenticated.setAttribute(HANDLER_PATTERN, "/api/admin/audit");
        Principal alice = () -> "alice";
        authenticated.setAttribute("org.atmosphere.auth.principal", alice);
        assertTrue(interceptor.preHandle(authenticated, new MockHttpServletResponse(), adminHandler));

        var open = new MockHttpServletRequest("GET", "/api/admin/overview");
        open.setAttribute(HANDLER_PATTERN, "/api/admin/overview");
        assertTrue(interceptor.preHandle(open, new MockHttpServletResponse(), adminHandler));

        var write = new MockHttpServletRequest("POST", "/api/admin/audit");
        write.setAttribute(HANDLER_PATTERN, "/api/admin/audit");
        assertTrue(interceptor.preHandle(write, new MockHttpServletResponse(), adminHandler),
                "writes are gated by the endpoint, not by the read gate");
    }

    @Test
    void interceptor_readsTheTokenTheFilterDidNotSeeUnderAPrefix() throws Exception {
        // Under a controller prefix the filter, mapped to /api/admin/*, never ran.
        var interceptor = new AtmosphereAdminAutoConfiguration.AdminReadGateInterceptor(
                new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                        tokenValidatorAccepting("good", "alice"), new MockEnvironment()));

        var withToken = new MockHttpServletRequest("GET", "/v1/api/admin/audit");
        withToken.setAttribute(HANDLER_PATTERN, "/v1/api/admin/audit");
        withToken.addHeader("X-Atmosphere-Auth", "good");
        assertTrue(interceptor.preHandle(withToken, new MockHttpServletResponse(),
                handlerOf(AtmosphereAdminEndpoint.class)));
        assertEquals("alice",
                ((Principal) withToken.getAttribute("org.atmosphere.auth.principal")).getName());

        var badToken = new MockHttpServletRequest("GET", "/v1/api/admin/audit");
        badToken.setAttribute(HANDLER_PATTERN, "/v1/api/admin/audit");
        badToken.addHeader("X-Atmosphere-Auth", "bad");
        var res = new MockHttpServletResponse();
        assertEquals(false, interceptor.preHandle(badToken, res, handlerOf(AtmosphereAdminEndpoint.class)));
        assertEquals(401, res.getStatus());
    }

    @Test
    void interceptor_carriesTheTokenPrincipalToAWriteUnderAPrefix() throws Exception {
        var interceptor = new AtmosphereAdminAutoConfiguration.AdminReadGateInterceptor(
                new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                        tokenValidatorAccepting("good", "alice"), new MockEnvironment()));
        var handler = handlerOf(AtmosphereAdminEndpoint.class);

        var withToken = new MockHttpServletRequest("POST", "/v1/api/admin/broadcasters/broadcast");
        withToken.setAttribute(HANDLER_PATTERN, "/v1/api/admin/broadcasters/broadcast");
        withToken.addHeader("X-Atmosphere-Auth", "good");
        assertTrue(interceptor.preHandle(withToken, new MockHttpServletResponse(), handler));
        assertEquals("alice", ((Principal) withToken.getAttribute("org.atmosphere.auth.principal")).getName());

        // A bad token passes no principal on: the write gate refuses it.
        var badToken = new MockHttpServletRequest("POST", "/v1/api/admin/broadcasters/broadcast");
        badToken.setAttribute(HANDLER_PATTERN, "/v1/api/admin/broadcasters/broadcast");
        badToken.addHeader("X-Atmosphere-Auth", "bad");
        assertTrue(interceptor.preHandle(badToken, new MockHttpServletResponse(), handler));
        assertEquals(null, badToken.getAttribute("org.atmosphere.auth.principal"));
    }

    @Test
    void interceptor_leavesHandlersOutsideTheAdminApiAlone() throws Exception {
        var interceptor = interceptor(new MockEnvironment()
                .withProperty("atmosphere.admin.http-read-auth-required", "true"));

        // The application's own controllers, whatever their paths look like.
        for (var pattern : java.util.List.of("/orders/audit", "/tenants/{tenant}/api/admin/audit",
                "/partner/api/admin/journal/{id}", "/api/admin/audit")) {
            var other = new MockHttpServletRequest("GET", "/orders/audit");
            other.setAttribute(HANDLER_PATTERN, pattern);
            assertTrue(interceptor.preHandle(other, new MockHttpServletResponse(), handlerOf(Object.class)),
                    pattern);
            assertTrue(interceptor.preHandle(other, new MockHttpServletResponse(), new Object()), pattern);
        }

        // A controller of the starter that is not the admin API.
        for (var pattern : java.util.List.of("/api/console/info", "/api/admin-v2/api/console/info")) {
            var console = new MockHttpServletRequest("GET", "/api/console/info");
            console.setAttribute(HANDLER_PATTERN, pattern);
            assertTrue(interceptor.preHandle(console, new MockHttpServletResponse(),
                    handlerOf(AtmosphereConsoleInfoEndpoint.class)), pattern);
        }

        var admin = new MockHttpServletRequest("GET", "/api/admin/overview");
        admin.setAttribute(HANDLER_PATTERN, "/api/admin/overview");
        var res = new MockHttpServletResponse();
        assertEquals(false, interceptor.preHandle(admin, res, handlerOf(AtmosphereAdminEndpoint.class)));
        assertEquals(401, res.getStatus());
    }

    @Test
    void interceptor_gatesEveryControllerOfTheAdminApi() throws Exception {
        var interceptor = interceptor(new MockEnvironment());
        // Not the admin endpoint's own handler: any controller this starter serves the admin API from.
        var req = new MockHttpServletRequest("GET", "/v1/api/admin/agents/shop/files/content");
        req.setAttribute(HANDLER_PATTERN, "/v1/api/admin/agents/{name}/files/content");
        var res = new MockHttpServletResponse();

        assertEquals(false, interceptor.preHandle(req, res, handlerOf(AtmosphereConsoleInfoEndpoint.class)));
        assertEquals(401, res.getStatus());
        assertTrue(res.getContentAsString().contains("atmosphere.admin.workspace-read-auth-required"));
    }

    /** A handler method of a controller of type {@code controller}, as Spring MVC hands it to an interceptor. */
    private static Object handlerOf(Class<?> controller) {
        var handler = Mockito.mock(org.springframework.web.method.HandlerMethod.class);
        Mockito.doReturn(controller).when(handler).getBeanType();
        return handler;
    }

    private static final String HANDLER_PATTERN =
            org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE;

    private static AtmosphereAdminAutoConfiguration.AdminReadGateInterceptor interceptor(
            MockEnvironment env) {
        return new AtmosphereAdminAutoConfiguration.AdminReadGateInterceptor(
                new AtmosphereAdminAutoConfiguration.AdminApiAuthFilter(
                        tokenValidatorRejectingEverything(), env));
    }

    private static TokenValidator tokenValidatorRejectingEverything() {
        var v = Mockito.mock(TokenValidator.class);
        when(v.validate(Mockito.anyString()))
                .thenReturn(new TokenValidator.Invalid("rejected"));
        return v;
    }

    private static TokenValidator tokenValidatorAccepting(String token, String principalName) {
        var v = Mockito.mock(TokenValidator.class);
        Principal p = () -> principalName;
        when(v.validate(token)).thenReturn(new TokenValidator.Valid(p, java.util.Map.of()));
        when(v.validate(Mockito.argThat(t -> t != null && !t.equals(token))))
                .thenReturn(new TokenValidator.Invalid("mismatch"));
        return v;
    }
}
