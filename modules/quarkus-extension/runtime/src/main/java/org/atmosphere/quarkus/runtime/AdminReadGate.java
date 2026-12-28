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
package org.atmosphere.quarkus.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.eclipse.microprofile.config.ConfigProvider;

/**
 * The admin read gate for an admin read this extension serves from a servlet
 * of its own, which the admin extension's JAX-RS filter never sees. It reads
 * the same keys as that filter: with
 * {@code atmosphere.admin.http-read-auth-required=true} a read needs a
 * principal, from the container or from an {@code X-Atmosphere-Auth} header
 * equal to {@code atmosphere.admin.auth.token}. These are the sources the
 * admin extension's {@code AdminReadAuthFilter} accepts: the two
 * change together.
 */
final class AdminReadGate {

    private AdminReadGate() {
    }

    /**
     * Refuse an anonymous read when the read gate is on, and one by a caller
     * the container authenticated without the configured
     * {@code atmosphere.admin.required-role}.
     *
     * @return {@code true} when the response was written (401 or 403) and the caller
     *         must not serve the read
     */
    static boolean refuse(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!readAuthRequired() || hasToken(req)) {
            return false;
        }
        if (hasContainerPrincipal(req)) {
            var role = requiredRole();
            if (role == null || req.isUserInRole(role)) {
                return false;
            }
            resp.setStatus(HttpServletResponse.SC_FORBIDDEN);
            resp.setContentType("application/json");
            resp.setCharacterEncoding("UTF-8");
            resp.getWriter().write("{\"error\":\"Forbidden: caller lacks required role\"}");
            return true;
        }
        resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        resp.setContentType("application/json");
        resp.setCharacterEncoding("UTF-8");
        resp.getWriter().write("{\"error\":\"Admin read operations require authentication\","
                + "\"hint\":\"Send X-Atmosphere-Auth header or disable "
                + "atmosphere.admin.http-read-auth-required\"}");
        return true;
    }

    private static boolean readAuthRequired() {
        try {
            return Boolean.parseBoolean(ConfigProvider.getConfig()
                    .getOptionalValue("atmosphere.admin.http-read-auth-required", String.class)
                    .orElse("false"));
        } catch (RuntimeException e) {
            // No config backend: the gate is opt-in, so it is off, as in the
            // admin extension's filter.
            return false;
        }
    }

    private static String requiredRole() {
        try {
            return ConfigProvider.getConfig()
                    .getOptionalValue("atmosphere.admin.required-role", String.class)
                    .map(String::trim).filter(role -> !role.isEmpty()).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean hasContainerPrincipal(HttpServletRequest req) {
        var principal = req.getUserPrincipal();
        return principal != null && principal.getName() != null && !principal.getName().isBlank();
    }

    private static boolean hasToken(HttpServletRequest req) {
        var header = req.getHeader("X-Atmosphere-Auth");
        if (header == null || header.isBlank()) {
            return false;
        }
        String configured;
        try {
            configured = ConfigProvider.getConfig()
                    .getOptionalValue("atmosphere.admin.auth.token", String.class).orElse(null);
        } catch (RuntimeException e) {
            return false;
        }
        return configured != null && !configured.isBlank()
                && MessageDigest.isEqual(header.getBytes(StandardCharsets.UTF_8),
                        configured.getBytes(StandardCharsets.UTF_8));
    }
}
