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
package org.atmosphere.integrationtests.ai;

import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.AtmosphereInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereResource;

import java.util.regex.Pattern;

/**
 * Test-only authentication for {@link ParkedHumanInputTestEndpoint}: the
 * connection's {@code X-Test-Principal} header names its principal
 * ({@code ai.userId}), as an application's own authentication would. A run
 * parks only for a resolved, non-anonymous principal, and a reattach or an
 * answer is accepted from the run's principal only. It trusts the header, so
 * it serves the parked endpoint's path alone, on the e2e test server.
 */
final class TestPrincipalInterceptor extends AtmosphereInterceptorAdapter {

    /** The header naming the connection's principal. */
    static final String HEADER = "X-Test-Principal";

    private static final Pattern PRINCIPAL = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final String path;

    TestPrincipalInterceptor(String path) {
        this.path = path;
    }

    @Override
    public Action inspect(AtmosphereResource r) {
        var request = r.getRequest();
        var uri = request.getRequestURI();
        if (uri != null && (uri.equals(path) || uri.startsWith(path + "/"))) {
            var principal = request.getHeader(HEADER);
            if (principal != null && PRINCIPAL.matcher(principal).matches()) {
                request.setAttribute("ai.userId", principal);
            }
        }
        return super.inspect(r);
    }
}
