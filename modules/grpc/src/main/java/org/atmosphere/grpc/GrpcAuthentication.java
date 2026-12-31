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
package org.atmosphere.grpc;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import org.atmosphere.auth.TokenValidator;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.interceptor.AuthInterceptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Applies the {@link AuthInterceptor} of the application to its gRPC calls, which
 * do not go through the framework's interceptors: a call without a token it
 * accepts fails with {@code UNAUTHENTICATED}. The interceptor is looked up on
 * each call, since an application may install it after the server was built.
 */
final class GrpcAuthentication implements ServerInterceptor {

    private static final Logger logger = LoggerFactory.getLogger(GrpcAuthentication.class);

    static final Metadata.Key<String> TOKEN = ascii(HeaderConfig.X_ATMOSPHERE_AUTH);
    static final Metadata.Key<String> AUTHORIZATION = ascii("Authorization");
    static final Metadata.Key<String> REFRESHED = ascii(HeaderConfig.X_ATMOSPHERE_AUTH_REFRESH);

    private static final int COPY_ATTEMPTS = 10;
    private static final String BEARER = "bearer ";
    private static final Context.Key<Caller> CALLER = Context.key("org.atmosphere.grpc.caller");

    /** Who makes a call, and the interceptor's validator that vouches for them. */
    record Caller(TokenValidator.Valid identity, TokenValidator validator) {
        boolean is(Caller other) {
            if (other == null) {
                return false;
            }
            var principal = identity.principal();
            return principal.getName() != null ? principal.getName().equals(other.identity.principal().getName())
                    : principal.equals(other.identity.principal());
        }
    }

    private final AtmosphereFramework framework;
    /** Once an application authenticates its clients, it never serves one without: its interceptors go first when it stops. */
    private volatile boolean required;

    GrpcAuthentication(AtmosphereFramework framework) {
        this.framework = framework;
    }

    /** The authenticated caller of the current call; {@code null} when there is none. */
    static Caller caller() {
        return CALLER.get();
    }

    /** Whether the application authenticates its clients. */
    boolean required() {
        return required || !authenticators().isEmpty();
    }

    /** The interceptors that authenticate the application's requests. */
    private List<AuthInterceptor> authenticators() {
        var found = new ArrayList<AuthInterceptor>();
        for (var interceptor : interceptors()) {
            if (interceptor instanceof AuthInterceptor auth) {
                found.add(auth);
            }
        }
        if (!found.isEmpty()) {
            required = true;
        }
        return found;
    }

    /** A copy of the framework's list, which an application that is starting may be adding to. */
    private List<AtmosphereInterceptor> interceptors() {
        for (int attempt = 1; ; attempt++) {
            try {
                return new ArrayList<>(framework.interceptors());
            } catch (RuntimeException e) {
                // LinkedList promises nothing about what a concurrent change makes it throw.
                if (attempt == COPY_ATTEMPTS) {
                    throw e;
                }
                Thread.onSpinWait();
            }
        }
    }

    @Override
    public <Q, A> ServerCall.Listener<Q> interceptCall(ServerCall<Q, A> call, Metadata headers,
                                                       ServerCallHandler<Q, A> next) {
        if (framework.isDestroyed()) {
            // Its interceptors are gone, and with them what it asks of a client.
            call.close(Status.UNAVAILABLE.withDescription("The application is stopped"), new Metadata());
            return new ServerCall.Listener<>() { };
        }
        var refreshed = new String[1];
        Caller caller;
        try {
            caller = required() ? authenticate(headers, refreshed) : null;
            if (caller == null && required) {
                return refuse(call, refreshed[0]);
            }
        } catch (Exception | LinkageError | StackOverflowError e) {
            logger.warn("The credentials of a gRPC call could not be read; it is refused: {}", e.toString());
            logger.debug("gRPC authentication failure", e);
            return refuse(call, null);
        }
        if (caller == null) {
            return next.startCall(call, headers);
        }
        return Contexts.interceptCall(Context.current().withValue(CALLER, caller),
                refreshed[0] == null ? call : announcing(call, refreshed[0]), headers, next);
    }

    /** The caller whom every interceptor accepts, as each of them would an HTTP request; {@code null} when one does not. */
    private Caller authenticate(Metadata headers, String[] refreshed) {
        var token = token(headers);
        Caller caller = null;
        for (var auth : authenticators()) {
            if (!(auth.authenticate(token, renewed -> refreshed[0] = renewed) instanceof TokenValidator.Valid valid)) {
                return null;
            }
            caller = new Caller(valid, auth.tokenValidator());
        }
        return caller;
    }

    private static String token(Metadata headers) {
        var token = headers.get(TOKEN);
        if (token != null && !token.isBlank()) {
            return token;
        }
        var authorization = headers.get(AUTHORIZATION);
        return authorization != null && authorization.toLowerCase(Locale.ROOT).startsWith(BEARER)
                ? authorization.substring(BEARER.length()).trim() : null;
    }

    /** Sends the refreshed token with the response's headers, or with its status when it has none. */
    private static <Q, A> ServerCall<Q, A> announcing(ServerCall<Q, A> call, String token) {
        return new io.grpc.ForwardingServerCall.SimpleForwardingServerCall<>(call) {
            private boolean announced;

            @Override
            public void sendHeaders(Metadata headers) {
                headers.put(REFRESHED, token);
                announced = true;
                super.sendHeaders(headers);
            }

            @Override
            public void close(Status status, Metadata trailers) {
                if (!announced) {
                    trailers.put(REFRESHED, token);
                }
                super.close(status, trailers);
            }
        };
    }

    private static <Q, A> ServerCall.Listener<Q> refuse(ServerCall<Q, A> call, String refreshed) {
        var trailers = new Metadata();
        if (refreshed != null) {
            trailers.put(REFRESHED, refreshed);
        }
        call.close(Status.UNAUTHENTICATED.withDescription("Authentication required"), trailers);
        return new ServerCall.Listener<>() { };
    }

    private static Metadata.Key<String> ascii(String name) {
        return Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER);
    }
}
