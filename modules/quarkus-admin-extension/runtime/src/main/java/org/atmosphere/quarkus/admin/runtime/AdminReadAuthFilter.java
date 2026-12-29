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

import jakarta.annotation.Priority;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.atmosphere.admin.AdminReadGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * Opt-in read-side auth gate for the Quarkus admin plane. Enabled by
 * setting {@code atmosphere.admin.http-read-auth-required=true} — off
 * by default so existing dashboards and demo deployments continue to
 * work. When enabled, any GET / HEAD / OPTIONS on {@code /api/admin/*}
 * without a resolvable principal is rejected with 401.
 *
 * <p>Mirrors the Spring Boot starter's {@code AdminApiAuthFilter} so
 * the admin posture is identical across both runtimes (Correctness
 * Invariant #7 — mode parity). The principal resolution chain —
 * Jakarta REST SecurityContext, Atmosphere {@code AuthInterceptor}
 * request attribute, {@code ai.userId} attribute, and finally
 * {@code X-Atmosphere-Auth} validated against
 * {@code atmosphere.admin.auth.token} — is the same chain
 * {@link AdminResource#resolvePrincipalName} applies on the write side,
 * so a token that works for writes also works for reads.</p>
 *
 * <p>Registered as a JAX-RS {@code @Provider} so Quarkus picks it up
 * automatically. It runs after matching on purpose: it reads the path
 * template of the resource method the router matched, and the path check
 * covers a request with no matched template and keeps the filter scoped
 * to the admin URI space.</p>
 */
@Provider
@Priority(100)
public class AdminReadAuthFilter implements ContainerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(AdminReadAuthFilter.class);
    private static final String ADMIN_PREFIX = "/api/admin";

    /** The resource method the router matched for the request; not set outside a container. */
    @jakarta.ws.rs.core.Context
    jakarta.ws.rs.container.ResourceInfo resourceInfo;

    @Override
    public void filter(ContainerRequestContext requestContext) {
        var method = requestContext.getMethod();
        if (!"GET".equalsIgnoreCase(method)
                && !"HEAD".equalsIgnoreCase(method)
                && !"OPTIONS".equalsIgnoreCase(method)) {
            // Writes are already gated by AdminResource.guardWrite;
            // don't double-charge.
            return;
        }
        // As the router reads it: it serves a path whatever its spelling.
        var path = routedPath(requestContext.getUriInfo().getPath());
        // The filter is per-request and this deployment may host other
        // resources; only intervene for admin URIs.
        if (!path.startsWith("api/admin") && !path.startsWith("/api/admin")
                && !path.startsWith(ADMIN_PREFIX.substring(1))) {
            return;
        }
        // The general read gate is opt-in (http-read-auth-required), but the
        // recorded-content surfaces — governance/decisions (200-char request +
        // response previews and user/session ids), the audit log (broadcast
        // message bodies + principals) and the coordination journal
        // (agent-to-agent content) — hold arbitrary user/model content and are
        // default-DENY regardless, mirroring the Spring starter's
        // AdminApiAuthFilter (Correctness Invariant #6 + #7 mode parity). A demo
        // reopens them with content-read-auth-required=false.
        if (!isReadAuthRequired() && !isSensitiveContentRead(path)
                && !isSensitiveContentRead(matchedTemplate())) {
            return;
        }
        if (hasToken(requestContext)) {
            return;
        }
        if (hasContainerPrincipal(requestContext)) {
            // The role an admin write asks of such a caller, when one is configured.
            var role = AdminResource.resolveRequiredRole();
            if (role != null && !requestContext.getSecurityContext().isUserInRole(role)) {
                requestContext.abortWith(Response.status(403)
                        .type("application/json")
                        .entity(Map.of("error", "Forbidden: caller lacks required role"))
                        .build());
            }
            return;
        }
        // The gate that refused: turning another one off would change nothing.
        var gate = isReadAuthRequired() ? "atmosphere.admin.http-read-auth-required"
                : "atmosphere.admin.content-read-auth-required";
        logger.debug("Rejected anonymous admin read: {} {}", method, path);
        requestContext.abortWith(Response.status(401)
                .type("application/json")
                .entity(Map.of(
                        "error", "Admin read operations require authentication",
                        "hint", "Send X-Atmosphere-Auth header or disable " + gate))
                .build());
    }

    /**
     * The request path as the router matches it: without the matrix
     * parameters ({@code ;x}) of its segments and without empty segments
     * (a repeated or trailing slash). {@code UriInfo.getPath()} has decoded it
     * already. The gates below match on a path, and the router serves
     * {@code /api/admin/audit/} and {@code /api/admin/audit;x} as
     * {@code /api/admin/audit}: matched as spelled, those would pass a gate
     * that names the latter.
     */
    static String routedPath(String path) {
        if (path == null) {
            return "";
        }
        var routed = new StringBuilder();
        for (var segment : path.split("/")) {
            var end = segment.indexOf(';');
            var name = end < 0 ? segment : segment.substring(0, end);
            if (!name.isEmpty()) {
                routed.append('/').append(name);
            }
        }
        return routed.toString();
    }

    /**
     * The path template of the resource method the router matched, such as
     * {@code /api/admin/journal/{coordinationId}/log}; {@code null} when it is
     * not known (no method matched, or the filter runs outside a container).
     * The template is what is served, however the request spelled its path.
     */
    private String matchedTemplate() {
        try {
            if (resourceInfo == null || resourceInfo.getResourceMethod() == null
                    || resourceInfo.getResourceClass() == null) {
                return null;
            }
            var onClass = resourceInfo.getResourceClass().getAnnotation(jakarta.ws.rs.Path.class);
            var onMethod = resourceInfo.getResourceMethod().getAnnotation(jakarta.ws.rs.Path.class);
            return routedPath((onClass != null ? onClass.value() : "") + "/"
                    + (onMethod != null ? onMethod.value() : ""));
        } catch (RuntimeException e) {
            logger.trace("Could not read the matched resource method", e);
            return null;
        }
    }

    private static boolean isReadAuthRequired() {
        try {
            return Boolean.parseBoolean(
                    org.eclipse.microprofile.config.ConfigProvider.getConfig()
                            .getOptionalValue("atmosphere.admin.http-read-auth-required",
                                    String.class)
                            .orElse("false"));
        } catch (RuntimeException e) {
            // No config backend available (embedded test); default deny
            // would be too strict for testcontainers, default allow is
            // safe — the flag is opt-in, so missing config means off.
            return false;
        }
    }

    /**
     * Whether this admin read hits a recorded-content surface that carries
     * arbitrary user/model content — {@code /governance/decisions} (message +
     * response previews and session ids), {@code /audit} (message bodies +
     * principals), {@code /journal} (+ {@code /journal/{id}} and
     * {@code /journal/{id}/log}, coordination content), {@code /workflow}
     * (+ {@code /workflow/{id}} and {@code /workflow/approvals}: agent
     * arguments and approval messages) and {@code /ai/lineage}
     * (user and conversation ids per turn). Default-DENY (returns
     * true) unless a demo opts out with
     * {@code atmosphere.admin.content-read-auth-required=false}. Metadata
     * surfaces ({@code governance/summary|health|policies|commitments}) and
     * {@code workflow/plans}, the plans the application's code declares, are NOT
     * matched and stay on the open read plane.
     */
    private static boolean isSensitiveContentRead(String path) {
        try {
            var required = Boolean.parseBoolean(
                    org.eclipse.microprofile.config.ConfigProvider.getConfig()
                            .getOptionalValue("atmosphere.admin.content-read-auth-required",
                                    String.class)
                            .orElse("true"));
            if (!required) {
                return false;
            }
        } catch (RuntimeException e) {
            // No config backend (embedded test) — keep the secure default (on).
        }
        return path != null
                && path.matches(".*api/admin/(governance/decisions|audit|journal(/[^/]+(/(log|tree))?)?"
                        + "|tape/runs(/[^/]+/(steps|replay))?|ai/dev/inspector|ai/lineage"
                        + "|agents/[^/]+/(rules|facts|conversation/[^/]+)|workflow(/(?!plans$)[^/]+)?"
                        + "|evals/(runs|dataset)(/[^/]+)?|tasks(/[^/]+)?)$");
    }

    /**
     * With {@link #hasToken}, the sources {@link AdminResource#resolvePrincipalName}
     * evaluates on writes that this filter can see: the JAX-RS SecurityContext
     * and the admin token header.
     */
    private static boolean hasContainerPrincipal(ContainerRequestContext ctx) {
        var sec = ctx.getSecurityContext();
        return sec != null && sec.getUserPrincipal() != null
                && sec.getUserPrincipal().getName() != null
                && !sec.getUserPrincipal().getName().isBlank();
    }

    private static boolean hasToken(ContainerRequestContext ctx) {
        // Token-header path — works on Vert.x without servlet context.
        String header = ctx.getHeaderString("X-Atmosphere-Auth");
        if (header != null && !header.isBlank()) {
            return isAdminToken(header, resolveConfiguredToken());
        }
        return false;
    }

    private static boolean isAdminToken(String token, String configured) {
        return configured != null && !configured.isBlank() && constantTimeEquals(token, configured);
    }

    private static String resolveConfiguredToken() {
        try {
            return org.eclipse.microprofile.config.ConfigProvider.getConfig()
                    .getOptionalValue("atmosphere.admin.auth.token", String.class)
                    .orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) {
            return false;
        }
        int result = 0;
        for (int i = 0; i < a.length(); i++) {
            result |= a.charAt(i) ^ b.charAt(i);
        }
        return result == 0;
    }

    /**
     * What this filter asks a read for when the general read gate is on, for the
     * admin event stream. Configuration that cannot be read is not taken for
     * configuration that is not there: it throws, and the gate refuses.
     */
    static final class GateSettings implements AdminReadGate.Settings {

        @Override
        public boolean authRequired() {
            return Boolean.parseBoolean(property("atmosphere.admin.http-read-auth-required"));
        }

        @Override
        public boolean acceptsToken(String token) {
            return isAdminToken(token, property("atmosphere.admin.auth.token"));
        }

        @Override
        public String requiredRole() {
            var role = property("atmosphere.admin.required-role");
            return role == null || role.isBlank() ? null : role.trim();
        }

        private static String property(String name) {
            return org.eclipse.microprofile.config.ConfigProvider.getConfig()
                    .getOptionalValue(name, String.class).orElse(null);
        }
    }
}
