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
package org.atmosphere.auth;

import org.slf4j.LoggerFactory;

import java.security.Principal;
import java.util.Map;

/**
 * SPI for validating authentication tokens on Atmosphere connections. Returns a
 * {@link Result} that the {@link org.atmosphere.interceptor.AuthInterceptor} uses
 * to allow, deny, or trigger refresh flows.
 *
 * @since 4.0
 */
@FunctionalInterface
public interface TokenValidator {

    /**
     * Validate the given token string. Answer {@link Invalid} for a token that
     * cannot be read; one this method throws on, or answers {@code null} for, is
     * rejected too: see {@link #resultOf}.
     *
     * @param token the raw token extracted from the request (header or query param)
     * @return a {@link Result} indicating the outcome
     */
    Result validate(String token);

    /**
     * What {@code validator} says of {@code token}, for whoever decides on it. A
     * validator that throws, or that answers nothing or nobody, cannot vouch for
     * the token: it is {@link Invalid}.
     *
     * @param validator the validator to ask
     * @param token     the raw token
     * @return its result, never {@code null}; a {@link Valid} one has a principal
     * @since 4.0.84
     */
    static Result resultOf(TokenValidator validator, String token) {
        var logger = LoggerFactory.getLogger(TokenValidator.class);
        try {
            var result = validator.validate(token);
            if (result != null && !(result instanceof Valid valid && valid.principal() == null)) {
                return result;
            }
            logger.warn("{} answered no result or no principal; the token is rejected", validator.getClass().getName());
        } catch (Exception e) {
            logger.warn("{} failed; the token is rejected: {}", validator.getClass().getName(), e.toString());
            logger.debug("Token validation failure", e);
        }
        return new Invalid("Token could not be validated");
    }

    /**
     * The result of token validation.
     */
    sealed interface Result permits Valid, Invalid, Expired {
    }

    /**
     * The token is valid. Carries the authenticated principal and optional claims.
     *
     * @param principal the authenticated identity
     * @param claims    arbitrary key-value claims extracted from the token (may be empty)
     */
    record Valid(Principal principal, Map<String, Object> claims) implements Result {

        /**
         * Convenience constructor using a simple name string as the principal.
         *
         * @param name   the principal name
         * @param claims arbitrary claims
         */
        public Valid(String name, Map<String, Object> claims) {
            this(new SimplePrincipal(name), claims);
        }

        /**
         * Convenience constructor with just a name and no claims.
         *
         * @param name the principal name
         */
        public Valid(String name) {
            this(name, Map.of());
        }
    }

    /**
     * The token is invalid (bad signature, malformed, revoked, etc.).
     *
     * @param reason human-readable reason for rejection
     */
    record Invalid(String reason) implements Result {

        /**
         * Construct with a default reason.
         */
        public Invalid() {
            this("Invalid token");
        }
    }

    /**
     * The token has expired but was otherwise valid. This signals the
     * {@link org.atmosphere.interceptor.AuthInterceptor} to attempt a refresh
     * if a {@link TokenRefresher} is configured.
     *
     * @param reason human-readable reason (e.g. "Token expired at 2026-03-13T10:00:00Z")
     */
    record Expired(String reason) implements Result {

        /**
         * Construct with a default reason.
         */
        public Expired() {
            this("Token expired");
        }
    }
}
