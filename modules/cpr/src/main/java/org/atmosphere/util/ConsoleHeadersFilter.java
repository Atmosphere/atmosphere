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
package org.atmosphere.util;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

/**
 * Sets the response headers of the Atmosphere Console in an application that
 * serves the Console bundle as plain static files: a WAR, an embedded Jetty.
 * The page relies on its {@code Content-Security-Policy} being a response
 * header, and a static file servlet sends none. Map it to
 * {@value #URL_PATTERN}. The Spring Boot starters and the Quarkus extension
 * serve the Console themselves, with these headers, and do not need it.
 *
 * <p>The policy carries no nonce, as on Quarkus, since the page is served as
 * it is on disk: the bundle has no inline script, so {@code script-src 'self'}
 * is enough. {@code sandbox.html} gets neither the policy nor
 * {@code X-Frame-Options}: it runs an inline bootstrap script and is meant to
 * be framed from a sibling origin.</p>
 */
public final class ConsoleHeadersFilter implements Filter {

    /** The mapping of this filter: where the Console is served. */
    public static final String URL_PATTERN = "/atmosphere/console/*";

    private static final String SANDBOX = "/atmosphere/console/sandbox.html";

    private static final String POLICY = "default-src 'self'; script-src 'self'; "
            + "style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; "
            + "connect-src 'self' ws: wss:; object-src 'none'; "
            + "base-uri 'none'; frame-ancestors 'none'; form-action 'self'";

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        var headers = (HttpServletResponse) response;
        headers.setHeader("X-Content-Type-Options", "nosniff");
        headers.setHeader("Referrer-Policy", "no-referrer");
        if (!SANDBOX.equals(decodedPath((HttpServletRequest) request))) {
            headers.setHeader("Content-Security-Policy", POLICY);
            headers.setHeader("X-Frame-Options", "DENY");
        }
        chain.doFilter(request, response);
    }

    /** The path the container routes and serves the file by, not the request's spelling of it. */
    private static String decodedPath(HttpServletRequest request) {
        var pathInfo = request.getPathInfo();
        return pathInfo == null ? request.getServletPath() : request.getServletPath() + pathInfo;
    }
}
