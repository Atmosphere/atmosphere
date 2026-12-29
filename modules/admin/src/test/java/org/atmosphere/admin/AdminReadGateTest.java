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
package org.atmosphere.admin;

import org.atmosphere.admin.AdminReadGate.Decision;
import org.atmosphere.auth.TokenValidator;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HeaderConfig;
import org.junit.jupiter.api.Test;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Whom {@link AdminReadGate} admits. */
class AdminReadGateTest {

    /** The validator the HTTP admin API uses. An application can have another of its class. */
    private static final TokenValidator ADMINS = new Issuer("good");

    private record Issuer(String accepted) implements TokenValidator {
        @Override
        public Result validate(String token) {
            return accepted.equals(token) ? new Valid(token) : new Invalid("unknown");
        }
    }

    private boolean required = true;
    private String role;
    private RuntimeException failure;

    private final AdminReadGate gate = new AdminReadGate(new AdminReadGate.Settings() {
        @Override
        public boolean authRequired() {
            return required;
        }

        @Override
        public boolean acceptsToken(String token) {
            if (failure != null) {
                throw failure;
            }
            return "good".equals(token);
        }

        @Override
        public boolean acceptsTokensOf(TokenValidator validator) {
            return validator == ADMINS;
        }

        @Override
        public String requiredRole() {
            if (failure != null) {
                throw failure;
            }
            return role;
        }
    });

    private Decision decide(Consumer<AtmosphereRequestImpl.Builder> with) {
        var builder = new AtmosphereRequestImpl.Builder().pathInfo(AdminEventHandler.ADMIN_BROADCASTER_ID);
        with.accept(builder);
        return gate.decide(builder.build());
    }

    private Decision anonymous() {
        return decide(b -> { });
    }

    private Decision header(String token) {
        return decide(b -> b.headers(Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, token)));
    }

    private Decision container(String name, String... roles) {
        return decide(b -> b.userInRole(List.of(roles)::contains).userPrincipal(() -> name));
    }

    private Decision signedInBy(TokenValidator validator) {
        var request = new AtmosphereRequestImpl.Builder().build();
        request.setAttribute(FrameworkConfig.AUTH_PRINCIPAL, (Principal) () -> "somebody");
        if (validator != null) {
            request.setAttribute(FrameworkConfig.AUTH_VALIDATOR, validator);
        }
        return gate.decide(request);
    }

    @Test
    void everybodyIsAdmittedWhileNobodyMustBeAuthenticated() {
        required = false;
        role = "operator";
        failure = new IllegalStateException("not to be asked");
        assertEquals(Decision.ADMITTED, anonymous());
        assertEquals(Decision.ADMITTED, container("bob"));
        assertEquals(List.of(), gate.handshakeRoles());

        required = true;
        failure = null;
        assertEquals(Decision.UNAUTHENTICATED, anonymous(), "read on each request");
        assertEquals(List.of("operator"), gate.handshakeRoles());
    }

    @Test
    void aTokenIsReadFromTheHeaderOrTheQueryAndNeedsNoRole() {
        role = "operator";
        assertEquals(Decision.ADMITTED, header("good"));
        assertEquals(Decision.UNAUTHENTICATED, header("bad"));
        assertEquals(Decision.UNAUTHENTICATED, header(" "));
        assertEquals(Decision.ADMITTED,
                decide(b -> b.queryStrings(Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, new String[]{"good"}))));
        assertEquals(Decision.UNAUTHENTICATED,
                decide(b -> b.queryStrings(Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, new String[]{"bad"}))));
    }

    @Test
    void aContainerCallerNeedsANameAndTheRole() {
        assertEquals(Decision.ADMITTED, container("bob"));
        assertEquals(Decision.UNAUTHENTICATED, container(""), "an anonymous WebSocket on Quarkus");
        assertEquals(Decision.UNAUTHENTICATED, container(null));

        role = "operator";
        assertEquals(Decision.FORBIDDEN, container("bob", "user"));
        assertEquals(Decision.ADMITTED, container("olga", "operator"));
        assertEquals(Decision.UNAUTHENTICATED, container("", "operator"));
    }

    @Test
    void aPrincipalAnotherValidatorVouchesForIsAnEndUsers() {
        assertEquals(Decision.ADMITTED, signedInBy(ADMINS));
        assertEquals(Decision.UNAUTHENTICATED, signedInBy(new Issuer("user")));
        assertEquals(Decision.UNAUTHENTICATED, signedInBy(null), "nor when nobody is said to vouch for it");
    }

    @Test
    void whatCannotBeLookedUpRefuses() {
        failure = new IllegalStateException("simulated");
        assertEquals(Decision.UNAUTHENTICATED, header("good"));
        assertEquals(Decision.FORBIDDEN, container("olga", "operator"));
    }
}
