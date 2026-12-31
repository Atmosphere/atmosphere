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
package org.atmosphere.integrationtests.trackingid;

import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.handler.AbstractReflectorAtmosphereHandler;
import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.atmosphere.integrationtests.ai.isolation.NamedTokenValidator;
import org.atmosphere.interceptor.AtmosphereResourceLifecycleInterceptor;
import org.atmosphere.interceptor.AuthInterceptor;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.security.Principal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * A booted server with a plain handler on {@link #PATH} that suspends its GET
 * requests and broadcasts what is posted, and the clients that connect to it,
 * each under the tracking id and as the user it chooses.
 */
final class TrackingIdServer implements AutoCloseable {

    static final String PATH = "/atmosphere/plain";

    final EmbeddedAtmosphereServer server;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /**
     * @param authenticated whether requests are signed in by {@link AuthInterceptor}
     * @param annotations   the package scanned for endpoints
     * @param interceptors  further framework interceptors
     */
    TrackingIdServer(boolean authenticated, String annotations,
                     List<Class<? extends AtmosphereInterceptor>> interceptors) throws Exception {
        this(authenticated, annotations, interceptors, Map.of());
    }

    /** @param initParams further init parameters */
    TrackingIdServer(boolean authenticated, String annotations,
                     List<Class<? extends AtmosphereInterceptor>> interceptors,
                     Map<String, String> initParams) throws Exception {
        var installed = new ArrayList<>(interceptors);
        if (authenticated) {
            installed.add(AuthInterceptor.class);
        }
        server = new EmbeddedAtmosphereServer()
                .withAnnotationPackage(annotations)
                .withInitParam("org.atmosphere.annotation.packages", "org.atmosphere.ai.processor")
                .withInitParam(ApplicationConfig.ATMOSPHERE_INTERCEPTORS,
                        installed.stream().map(Class::getName).collect(Collectors.joining(",")))
                .withInitParam(ApplicationConfig.AUTH_TOKEN_VALIDATOR, NamedTokenValidator.class.getName())
                .withInitOnStart();
        initParams.forEach(server::withInitParam);
        framework().addAtmosphereHandler(PATH, new AbstractReflectorAtmosphereHandler() {
            @Override
            public void onRequest(AtmosphereResource r) throws IOException {
                if ("POST".equals(r.getRequest().getMethod())) {
                    var body = r.getRequest().getReader().readLine();
                    if (body != null) {
                        r.getBroadcaster().broadcast(body);
                    }
                }
            }

            @Override
            public void destroy() {
            }
        }, List.of(new AtmosphereResourceLifecycleInterceptor()));
        server.start();
    }

    AtmosphereFramework framework() {
        return server.getFramework();
    }

    Broadcaster plainBroadcaster() {
        return framework().getBroadcasterFactory().findBroadcaster(PATH).orElseThrow();
    }

    /** @param user who the request is signed in as, {@code null} for no token */
    private static String query(String trackingId, String transport, String user) {
        return "?X-Atmosphere-tracking-id=" + trackingId
                + "&X-Atmosphere-Transport=" + transport
                + "&X-Atmosphere-Framework=5.0.0"
                + (user != null ? "&X-Atmosphere-Auth=token-" + user : "");
    }

    WebSocket open(String path, String trackingId, String user, Frames frames, String... headers) throws Exception {
        var builder = http.newWebSocketBuilder();
        for (int i = 0; i < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return builder.buildAsync(URI.create(server.getWebSocketUrl() + path + query(trackingId, "websocket", user)),
                frames).get(5, TimeUnit.SECONDS);
    }

    CompletableFuture<HttpResponse<String>> get(String path, String trackingId, String transport, String user) {
        return http.sendAsync(HttpRequest.newBuilder(
                        URI.create(server.getBaseUrl() + path + query(trackingId, transport, user))).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    int post(String path, String trackingId, String user, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(
                                URI.create(server.getBaseUrl() + path + query(trackingId, "long-polling", user)))
                        .header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    /** Who the connection registered under {@code trackingId} is signed in as, {@code null} for no connection. */
    String holder(String trackingId) {
        return framework().atmosphereFactory().findResource(trackingId)
                .map(r -> ((AtmosphereResourceImpl) r).getRequest(false).getAttribute(FrameworkConfig.AUTH_PRINCIPAL) instanceof Principal p
                        ? p.getName() : "nobody")
                .orElse(null);
    }

    void awaitHolder(String trackingId, String user) throws InterruptedException {
        await(() -> user.equals(holder(trackingId)), trackingId + " must be held by " + user);
    }

    static void await(BooleanSupplier condition, String message) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(message);
            }
            Thread.sleep(20);
        }
    }

    @Override
    public void close() {
        // Connections are still suspended by design; close() would wait for them.
        http.shutdownNow();
        try {
            server.close();
        } catch (Exception e) {
            throw new IllegalStateException("The server did not stop", e);
        }
    }

    /** Collects the text a socket is sent and tells when it was closed. */
    static final class Frames implements WebSocket.Listener {

        private final StringBuffer text = new StringBuffer();
        final CompletableFuture<Void> closed = new CompletableFuture<>();

        String text() {
            return text.toString();
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            text.append(data);
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closed.complete(null);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closed.complete(null);
        }
    }
}
