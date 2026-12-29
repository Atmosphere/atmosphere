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

import org.atmosphere.auth.TokenValidator;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.cpr.AtmosphereInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.interceptor.AuthInterceptor;
import org.atmosphere.interceptor.InvokationOrder;
import org.atmosphere.util.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.Principal;
import java.util.Collection;
import java.util.List;

/**
 * Decides who may open the {@linkplain AdminEventHandler admin event stream}.
 *
 * <p>While {@link Settings#authRequired()} says so, a caller needs what a read of
 * the integration's HTTP admin API needs under
 * {@code atmosphere.admin.http-read-auth-required=true}: a token that API
 * accepts, or an identity of the container's, which also needs
 * {@link Settings#requiredRole()} when there is one. The
 * {@code org.atmosphere.auth.principal} of a request counts only when the
 * validator that vouches for it is that API's: an {@link AuthInterceptor} with
 * another one signs in the application's users, who are not administrators.</p>
 *
 * <p>What cannot be looked up refuses.</p>
 *
 * @since 4.0.84
 */
public final class AdminReadGate {

    private static final Logger logger = LoggerFactory.getLogger(AdminReadGate.class);

    /** What the integration's HTTP admin API is configured with. Read on each request. */
    public interface Settings {

        /** Whether a caller must be authenticated; everybody is served otherwise. */
        boolean authRequired();

        /**
         * Whether the HTTP admin API accepts {@code token}, taken from the
         * {@code X-Atmosphere-Auth} header or, as a browser cannot set one on a
         * WebSocket or an {@code EventSource}, the query parameter of that name.
         *
         * @param token never blank
         */
        boolean acceptsToken(String token);

        /**
         * Whether {@code validator}, which accepted the token of a request that
         * an {@link AuthInterceptor} let through, is the very one the HTTP admin
         * API validates tokens with: another of its class may accept other users.
         * That token may be another than the request's: an expired one is refreshed.
         */
        default boolean acceptsTokensOf(TokenValidator validator) {
            return false;
        }

        /** The role a caller the container authenticated needs, or {@code null}. */
        String requiredRole();
    }

    enum Decision {
        ADMITTED, UNAUTHENTICATED, FORBIDDEN
    }

    private final Settings settings;

    public AdminReadGate(Settings settings) {
        this.settings = settings;
    }

    Decision decide(AtmosphereRequest request) {
        var otherwise = Decision.UNAUTHENTICATED;
        try {
            if (!settings.authRequired() || hasAdminToken(request)) {
                return Decision.ADMITTED;
            }
            // The Quarkus servlet container gives an anonymous WebSocket a principal without a name.
            var caller = request.getUserPrincipal();
            if (caller == null || caller.getName() == null || caller.getName().isBlank()) {
                return otherwise;
            }
            otherwise = Decision.FORBIDDEN;
            var role = settings.requiredRole();
            return role == null || request.isUserInRole(role) ? Decision.ADMITTED : otherwise;
        } catch (RuntimeException e) {
            logger.warn("Refusing a caller of the admin event stream whose credentials could not be checked", e);
            return otherwise;
        }
    }

    private boolean hasAdminToken(AtmosphereRequest request) {
        if (request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL) instanceof Principal
                && request.getAttribute(FrameworkConfig.AUTH_VALIDATOR) instanceof TokenValidator validator
                && settings.acceptsTokensOf(validator)) {
            return true;
        }
        var token = request.getHeader(HeaderConfig.X_ATMOSPHERE_AUTH);
        if (token == null || token.isBlank()) {
            token = request.getParameter(HeaderConfig.X_ATMOSPHERE_AUTH);
        }
        return token != null && !token.isBlank() && settings.acceptsToken(token);
    }

    /** What a WebSocket handshake is to ask the container for, so that its caller's role is known. */
    Collection<String> handshakeRoles() {
        var role = settings.authRequired() ? settings.requiredRole() : null;
        return role == null ? List.of() : List.of(role);
    }

    /** Refuses, before anything acts on them, the requests this gate does not admit. */
    AtmosphereInterceptor interceptor() {
        return new Gatekeeper(this);
    }

    /**
     * Runs with the {@link AuthInterceptor}, which precedes it for being the
     * framework's, and ahead of all that may suspend the request, subscribe it or
     * write what is cached for its uuid.
     */
    private static final class Gatekeeper extends AtmosphereInterceptorAdapter {

        /** Request attribute: the gatekeeper that let the request, or its WebSocket's handshake, through. */
        private static final String ADMITTED_BY = AdminReadGate.class.getName() + ".admittedBy";

        private final AdminReadGate gate;

        private Gatekeeper(AdminReadGate gate) {
            this.gate = gate;
        }

        @Override
        public Action inspect(AtmosphereResource r) {
            var request = r.getRequest();
            if (Utils.webSocketMessage(r) && request.getAttribute(ADMITTED_BY) == this) {
                // Its connection was let through, with a token that may have expired since.
                return Action.CONTINUE;
            }
            var decision = gate.decide(request);
            return switch (decision) {
                case ADMITTED -> {
                    request.setAttribute(ADMITTED_BY, this);
                    yield Action.CONTINUE;
                }
                case UNAUTHENTICATED -> AuthInterceptor.turnAway(this, r, 401, "Unauthorized");
                case FORBIDDEN -> AuthInterceptor.turnAway(this, r, 403, "Forbidden");
            };
        }

        @Override
        public PRIORITY priority() {
            return InvokationOrder.FIRST_BEFORE_DEFAULT;
        }

        @Override
        public String toString() {
            return "Admin event stream gate";
        }
    }
}
