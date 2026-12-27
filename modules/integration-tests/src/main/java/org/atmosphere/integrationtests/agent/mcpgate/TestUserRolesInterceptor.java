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
package org.atmosphere.integrationtests.agent.mcpgate;

import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.AtmosphereInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereResource;

import java.util.Map;
import java.util.Set;

/**
 * Stands in for an application's authentication layer: it knows which roles
 * each test user holds and sets them on the request as {@code ai.userRoles},
 * as an application does once it has authenticated its caller. The roles come
 * from this table, never from what the client sent.
 */
public class TestUserRolesInterceptor extends AtmosphereInterceptorAdapter {

    /** The header naming the already-authenticated test user. */
    public static final String USER_HEADER = "X-Test-User";

    private static final Map<String, Set<String>> ROLES = Map.of(
            "alice", Set.of("admin"),
            "bob", Set.of("support"));

    @Override
    public Action inspect(AtmosphereResource r) {
        var user = r.getRequest().getHeader(USER_HEADER);
        var roles = user == null ? null : ROLES.get(user);
        if (roles != null) {
            r.getRequest().setAttribute("ai.userRoles", roles);
        }
        return Action.CONTINUE;
    }
}
