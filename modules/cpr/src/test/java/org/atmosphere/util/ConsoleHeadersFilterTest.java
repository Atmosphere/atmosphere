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

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConsoleHeadersFilterTest {

    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final HttpServletResponse response = mock(HttpServletResponse.class);
    private final FilterChain chain = mock(FilterChain.class);

    @Test
    void theConsolePageIsServedWithItsPolicy() throws Exception {
        when(request.getServletPath()).thenReturn("/atmosphere/console/");
        new ConsoleHeadersFilter().doFilter(request, response, chain);

        verify(response).setHeader(eq("Content-Security-Policy"), contains("script-src 'self'"));
        verify(response).setHeader(eq("Content-Security-Policy"), contains("frame-ancestors 'none'"));
        verify(response).setHeader("X-Frame-Options", "DENY");
        verify(response).setHeader("X-Content-Type-Options", "nosniff");
        verify(chain).doFilter(request, response);
    }

    /** Mapped to {@code /*}, a static file servlet has the whole path in its path info. */
    @Test
    void theSandboxProxyStaysFrameable() throws Exception {
        when(request.getServletPath()).thenReturn("");
        when(request.getPathInfo()).thenReturn("/atmosphere/console/sandbox.html");
        new ConsoleHeadersFilter().doFilter(request, response, chain);

        verify(response, never()).setHeader(eq("Content-Security-Policy"), anyString());
        verify(response, never()).setHeader(eq("X-Frame-Options"), anyString());
        verify(response).setHeader("X-Content-Type-Options", "nosniff");
        verify(chain).doFilter(request, response);
    }
}
