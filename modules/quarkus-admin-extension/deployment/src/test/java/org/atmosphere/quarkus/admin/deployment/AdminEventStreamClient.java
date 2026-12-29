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
package org.atmosphere.quarkus.admin.deployment;

import io.quarkus.maven.dependency.ArtifactDependency;
import io.quarkus.maven.dependency.Dependency;
import org.atmosphere.admin.AdminEventHandler;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Opens the admin event stream of a started application, and says what comes of it. */
final class AdminEventStreamClient {

    static final String TOKEN = "X-Atmosphere-Auth";
    private static final String PATH = "/atmosphere/admin/events";

    private final HttpClient http = HttpClient.newHttpClient();
    private final String root;

    AdminEventStreamClient(URL base) throws Exception {
        root = base.toString().replaceFirst("/$", "");
        // The admin beans, and the stream with them, are built when first used.
        var overview = http.send(HttpRequest.newBuilder(URI.create(root + "/api/admin/overview"))
                .header(TOKEN, "admin-token").build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(200, overview.statusCode());
    }

    /** The WebSocket server, as an application on the servlet container declares it, and a user store. */
    static List<Dependency> serverDependencies() {
        return List.of(deployment("quarkus-websockets-deployment"), userStore().get(0));
    }

    static List<Dependency> userStore() {
        return List.of(deployment("quarkus-elytron-security-properties-file-deployment"));
    }

    private static Dependency deployment(String artifactId) {
        return new ArtifactDependency("io.quarkus", artifactId, null, "jar",
                System.getProperty("quarkus.version", "3.39.5"));
    }

    static Map<String, String> basic(String user) {
        return Map.of("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8)));
    }

    void assertServed(Map<String, String> headers, String query) throws Exception {
        var before = subscribers();
        var client = new Client();
        var socket = connect(client, headers, query);
        await(() -> subscribers() == before + 1);
        cause("/app/served");
        await(() -> client.received.toString()
                .contains("\"type\":\"MessageBroadcast\",\"broadcasterId\":\"/app/served\""));
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        await(() -> subscribers() == before);
    }

    void assertRefused(Map<String, String> headers, String query) throws Exception {
        var client = new Client();
        connect(client, headers, query);
        assertEquals(WebSocket.NORMAL_CLOSURE, client.closed.get(10, TimeUnit.SECONDS));
        assertEquals(0, subscribers());
        assertTrue(framework().getBroadcasterFactory().lookup(PATH, true).getAtmosphereResources().isEmpty());
        cause("/app/refused");
        assertFalse(client.received.toString().contains("MessageBroadcast"));
    }

    int status(String transport, Map<String, String> headers) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(root + PATH))
                .timeout(Duration.ofSeconds(10)).header("X-Atmosphere-Transport", transport);
        headers.forEach(builder::header);
        return http.send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    /** Not a close: that waits for a connection a failure left open. */
    void stop() {
        http.shutdownNow();
    }

    private WebSocket connect(Client client, Map<String, String> headers, String query) throws Exception {
        var builder = http.newWebSocketBuilder();
        headers.forEach(builder::header);
        return builder.buildAsync(URI.create(root.replaceFirst("^http", "ws") + PATH + query), client)
                .get(10, TimeUnit.SECONDS);
    }

    private static AtmosphereFramework framework() {
        return LazyAtmosphereConfigurator.getFramework();
    }

    private static int subscribers() {
        var channel = framework().getBroadcasterFactory().lookup(AdminEventHandler.CHANNEL, false);
        return channel == null ? 0 : channel.getAtmosphereResources().size();
    }

    /** Has the framework send an event. */
    private static void cause(String id) throws Exception {
        framework().getBroadcasterFactory().lookup(id, true).broadcast("hello").get(5, TimeUnit.SECONDS);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "waited too long");
            Thread.sleep(10);
        }
    }

    private static final class Client implements WebSocket.Listener {
        private final StringBuffer received = new StringBuffer();
        private final CompletableFuture<Integer> closed = new CompletableFuture<>();

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            received.append(data);
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closed.complete(statusCode);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closed.completeExceptionally(error);
        }
    }
}
