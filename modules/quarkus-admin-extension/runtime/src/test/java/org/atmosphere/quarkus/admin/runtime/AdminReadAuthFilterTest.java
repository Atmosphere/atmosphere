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
package org.atmosphere.quarkus.admin.runtime;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.net.URI;
import java.security.Principal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression for the opt-in admin-read auth gate on Quarkus
 * ({@code atmosphere.admin.http-read-auth-required}). Mirrors the
 * Spring Boot starter's {@code AdminApiAuthFilterReadGateTest} so
 * the admin auth posture is provably identical across both runtimes
 * (Correctness Invariant #7 — mode parity).
 */
class AdminReadAuthFilterTest {

    @AfterEach
    void clearProps() {
        System.clearProperty("atmosphere.admin.http-read-auth-required");
        System.clearProperty("atmosphere.admin.content-read-auth-required");
        System.clearProperty("atmosphere.admin.auth.token");
        System.clearProperty("atmosphere.admin.required-role");
    }

    @Test
    void aGatedReadNeedsTheRequiredRoleOfAContainerPrincipal() throws Exception {
        System.setProperty("atmosphere.admin.required-role", "ops");
        System.setProperty("atmosphere.admin.auth.token", "good");
        Principal p = () -> "alice";

        var customer = mockReadRequest("/api/admin/audit", p, null);
        new AdminReadAuthFilter().filter(customer);
        verify(customer).abortWith(Mockito.argThat(response -> response.getStatus() == 403));

        var operator = mockReadRequest("/api/admin/audit", p, null);
        when(operator.getSecurityContext().isUserInRole("ops")).thenReturn(true);
        new AdminReadAuthFilter().filter(operator);
        verify(operator, never()).abortWith(Mockito.any());

        // The operator token carries no role and needs none; an open read asks for none.
        var token = mockReadRequest("/api/admin/audit", p, "good");
        new AdminReadAuthFilter().filter(token);
        verify(token, never()).abortWith(Mockito.any());
        var open = mockReadRequest("/api/admin/overview", p, null);
        new AdminReadAuthFilter().filter(open);
        verify(open, never()).abortWith(Mockito.any());
    }

    @Test
    void readAuthDisabledByDefault_anonymousGetPasses() throws Exception {
        var filter = new AdminReadAuthFilter();
        var ctx = mockReadRequest("/api/admin/overview", null, null);
        filter.filter(ctx);
        verify(ctx, never()).abortWith(Mockito.any());
    }

    @Test
    void readAuthEnabled_anonymousGetReturns401() throws Exception {
        System.setProperty("atmosphere.admin.http-read-auth-required", "true");
        var filter = new AdminReadAuthFilter();
        var ctx = mockReadRequest("/api/admin/overview", null, null);

        filter.filter(ctx);

        var captor = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(captor.capture());
        assertEquals(401, captor.getValue().getStatus(),
                "anonymous read must be rejected with 401 when the gate is on");
    }

    @Test
    void theRefusalHintNamesTheGateThatRefused() throws Exception {
        assertTrue(hintOfARefusedRead("/api/admin/tasks")
                .endsWith("atmosphere.admin.content-read-auth-required"));
        System.setProperty("atmosphere.admin.http-read-auth-required", "true");
        assertTrue(hintOfARefusedRead("/api/admin/overview")
                .endsWith("atmosphere.admin.http-read-auth-required"));
    }

    private static String hintOfARefusedRead(String path) throws Exception {
        var ctx = mockReadRequest(path, null, null);
        new AdminReadAuthFilter().filter(ctx);
        var refusal = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(refusal.capture());
        return String.valueOf(((java.util.Map<?, ?>) refusal.getValue().getEntity()).get("hint"));
    }

    @Test
    void readAuthEnabled_validTokenHeaderPasses() throws Exception {
        System.setProperty("atmosphere.admin.http-read-auth-required", "true");
        System.setProperty("atmosphere.admin.auth.token", "demo-token");
        var filter = new AdminReadAuthFilter();
        var ctx = mockReadRequest("/api/admin/overview", null, "demo-token");

        filter.filter(ctx);

        verify(ctx, never()).abortWith(Mockito.any());
    }

    @Test
    void readAuthEnabled_wrongTokenRejected() throws Exception {
        System.setProperty("atmosphere.admin.http-read-auth-required", "true");
        System.setProperty("atmosphere.admin.auth.token", "demo-token");
        var filter = new AdminReadAuthFilter();
        var ctx = mockReadRequest("/api/admin/overview", null, "wrong");

        filter.filter(ctx);

        verify(ctx).abortWith(Mockito.any());
    }

    @Test
    void readAuthEnabled_jakartaSecurityPrincipalPasses() throws Exception {
        System.setProperty("atmosphere.admin.http-read-auth-required", "true");
        var filter = new AdminReadAuthFilter();
        Principal p = () -> "alice";
        var ctx = mockReadRequest("/api/admin/overview", p, null);

        filter.filter(ctx);

        verify(ctx, never()).abortWith(Mockito.any());
    }

    @Test
    void readAuthEnabled_writeMethodPassesThrough() throws Exception {
        // Writes are gated by AdminResource.guardWrite; the filter should
        // not double-gate. The write-path 401 carries an audit entry; the
        // filter would only produce a bare 401 without one.
        System.setProperty("atmosphere.admin.http-read-auth-required", "true");
        var filter = new AdminReadAuthFilter();
        var ctx = Mockito.mock(ContainerRequestContext.class);
        when(ctx.getMethod()).thenReturn("POST");
        // Other getters unused on the write path.

        filter.filter(ctx);

        verify(ctx, never()).abortWith(Mockito.any());
    }

    @Test
    void nonAdminPathNotAffected() throws Exception {
        System.setProperty("atmosphere.admin.http-read-auth-required", "true");
        var filter = new AdminReadAuthFilter();
        var ctx = mockReadRequest("/public/agents", null, null);

        filter.filter(ctx);

        verify(ctx, never()).abortWith(Mockito.any());
    }

    @Test
    void contentSurfacesDenyByDefaultEvenWithReadGateOff() throws Exception {
        // Parity with Spring: governance/decisions (message + response previews
        // + session ids), audit (message bodies + principals) and the journal
        // (coordination content) carry user/model content and are default-DENY
        // even with the general read gate off (Invariant #6 + #7).
        var filter = new AdminReadAuthFilter();
        for (var path : new String[]{
                "/api/admin/governance/decisions",
                "/api/admin/audit",
                "/api/admin/journal",
                "/api/admin/journal/coord-123",
                "/api/admin/journal/coord-123/log",
                "/api/admin/journal/coord-123/tree",
                "/api/admin/agents/shop/rules",
                "/api/admin/agents/shop/facts",
                "/api/admin/agents/shop/conversation/s1",
                "/api/admin/workflow/approvals",
                "/api/admin/workflow",
                "/api/admin/workflow/wf-1",
                "/api/admin/workflow/plans-2",
                "/api/admin/evals/runs",
                "/api/admin/evals/runs/r1",
                "/api/admin/evals/dataset",
                "/api/admin/evals/dataset/d1",
                "/api/admin/tasks",
                "/api/admin/tasks/t1",
                "/api/admin/ai/lineage"}) {
            var ctx = mockReadRequest(path, null, null);
            filter.filter(ctx);
            var captor = ArgumentCaptor.forClass(Response.class);
            verify(ctx).abortWith(captor.capture());
            assertEquals(401, captor.getValue().getStatus(),
                    "anonymous recorded-content read must be denied by default: " + path);
        }
    }

    @Test
    void governanceMetadataStaysOpenByDefault() throws Exception {
        var filter = new AdminReadAuthFilter();
        for (var path : new String[]{
                "/api/admin/governance/summary",
                "/api/admin/governance/commitments",
                "/api/admin/workflow/plans",
                "/api/admin/workflow/plans/ops/onboarding/verify",
                "/api/admin/ai/lineage/status",
                "/api/admin/overview"}) {
            var ctx = mockReadRequest(path, null, null);
            filter.filter(ctx);
            verify(ctx, never()).abortWith(Mockito.any());
        }
    }

    @Test
    void contentOptOutFlagReopensTheContentReads() throws Exception {
        System.setProperty("atmosphere.admin.content-read-auth-required", "false");
        var filter = new AdminReadAuthFilter();
        var ctx = mockReadRequest("/api/admin/governance/decisions", null, null);

        filter.filter(ctx);

        verify(ctx, never()).abortWith(Mockito.any());
    }

    @Test
    void contentReadWithValidTokenPasses() throws Exception {
        System.setProperty("atmosphere.admin.auth.token", "demo-token");
        var filter = new AdminReadAuthFilter();
        var ctx = mockReadRequest("/api/admin/governance/decisions", null, "demo-token");

        filter.filter(ctx);

        verify(ctx, never()).abortWith(Mockito.any());
    }

    /**
     * The router serves a gated read however its path is spelled: with a
     * trailing or repeated slash, or matrix parameters on a segment. The gate
     * must refuse each spelling it refuses the plain path for.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "/api/admin/audit/", "/api/admin//audit", "/api/admin/audit;x", "/api/admin/audit;x=y/",
            "/api;a/admin;b/audit", "/api/admin/governance/decisions/", "/api/admin/journal/",
            "/api/admin/journal/c-1/log/", "/api/admin/journal;x/c-1;y/log", "/api/admin/ai/lineage/"})
    void aGatedContentReadIsRefusedHoweverItsPathIsSpelled(String path) throws Exception {
        var filter = new AdminReadAuthFilter();
        var ctx = mockReadRequest(path, null, null);

        filter.filter(ctx);

        var captor = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(captor.capture());
        assertEquals(401, captor.getValue().getStatus(), path + " must be refused like the plain path");
    }

    /** The template of the matched method decides, whatever path the request spelled. */
    @Test
    void aGatedContentReadIsRefusedByTheMethodTheRouterMatched() throws Exception {
        var filter = new AdminReadAuthFilter();
        var matched = Mockito.mock(jakarta.ws.rs.container.ResourceInfo.class);
        Mockito.doReturn(AdminResource.class).when(matched).getResourceClass();
        when(matched.getResourceMethod()).thenReturn(java.util.Arrays.stream(AdminResource.class.getMethods())
                .filter(m -> m.getAnnotation(jakarta.ws.rs.Path.class) != null
                        && "/audit".equals(m.getAnnotation(jakarta.ws.rs.Path.class).value()))
                .findFirst().orElseThrow());
        filter.resourceInfo = matched;
        // A spelling the path gate does not know, served by the audit method.
        var ctx = mockReadRequest("/api/admin/some-other-spelling", null, null);

        filter.filter(ctx);

        verify(ctx).abortWith(Mockito.any());
    }

    private static ContainerRequestContext mockReadRequest(
            String path, Principal principal, String authHeader) {
        var ctx = Mockito.mock(ContainerRequestContext.class);
        when(ctx.getMethod()).thenReturn("GET");
        var uri = Mockito.mock(UriInfo.class);
        // Strip leading slash — UriInfo.getPath() typically returns
        // the path without the leading slash in JAX-RS.
        when(uri.getPath()).thenReturn(path.startsWith("/") ? path.substring(1) : path);
        when(uri.getRequestUri()).thenReturn(URI.create("http://h:8080" + path));
        when(ctx.getUriInfo()).thenReturn(uri);
        var sec = Mockito.mock(SecurityContext.class);
        when(sec.getUserPrincipal()).thenReturn(principal);
        when(ctx.getSecurityContext()).thenReturn(sec);
        when(ctx.getHeaderString("X-Atmosphere-Auth")).thenReturn(authHeader);
        return ctx;
    }

    @Test
    void aSettingThatCannotBeReadKeepsAnonymousReadsOut() throws Exception {
        var ctx = mockReadRequest("/api/admin/overview", null, null);

        try (var provider = Mockito.mockStatic(org.eclipse.microprofile.config.ConfigProvider.class)) {
            provider.when(org.eclipse.microprofile.config.ConfigProvider::getConfig)
                    .thenThrow(new IllegalStateException("no configuration"));
            new AdminReadAuthFilter().filter(ctx);
        }

        verify(ctx).abortWith(Mockito.argThat(response -> response.getStatus() == 401));
    }
}
