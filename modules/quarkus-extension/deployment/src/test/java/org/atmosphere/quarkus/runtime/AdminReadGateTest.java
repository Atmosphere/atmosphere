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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.security.Principal;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The checkpoint list asks a container-authenticated caller for the role an admin write asks for. */
class AdminReadGateTest {

    @AfterEach
    void clearProperties() {
        System.clearProperty("atmosphere.admin.http-read-auth-required");
        System.clearProperty("atmosphere.admin.required-role");
    }

    @Test
    void aGatedReadNeedsTheRequiredRoleOfAContainerPrincipal() throws Exception {
        System.setProperty("atmosphere.admin.http-read-auth-required", "true");
        assertEquals(0, refusal("customer"), "no role is configured");

        System.setProperty("atmosphere.admin.required-role", "ops");
        assertEquals(0, refusal("ops"));
        assertEquals(HttpServletResponse.SC_FORBIDDEN, refusal("customer"));
    }

    /** The status a caller of {@code role} is refused with; 0 when the read is served. */
    private static int refusal(String role) throws Exception {
        var status = new AtomicInteger();
        Principal alice = () -> "alice";
        var request = stub(HttpServletRequest.class, (method, args) -> switch (method) {
            case "getUserPrincipal" -> alice;
            case "isUserInRole" -> role.equals(args[0]);
            default -> null;
        });
        var body = new PrintWriter(new StringWriter());
        var response = stub(HttpServletResponse.class, (method, args) -> {
            if (method.equals("setStatus")) {
                status.set((Integer) args[0]);
            }
            return method.equals("getWriter") ? body : null;
        });
        var refused = AdminReadGate.refuse(request, response);
        assertEquals(refused, status.get() != 0);
        return status.get();
    }

    private interface Answer {
        Object to(String method, Object[] args);
    }

    private static <T> T stub(Class<T> type, Answer answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> answer.to(method.getName(), args)));
    }
}
