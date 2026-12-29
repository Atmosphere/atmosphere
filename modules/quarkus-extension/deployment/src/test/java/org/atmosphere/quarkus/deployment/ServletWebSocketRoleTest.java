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
package org.atmosphere.quarkus.deployment;

import io.quarkus.maven.dependency.ArtifactDependency;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import org.atmosphere.config.service.AtmosphereHandlerService;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code isUserInRole} on a WebSocket of {@code quarkus.atmosphere.container=servlet},
 * the default: it answers from the {@code SecurityIdentity} of the handshake, for
 * the roles the application registered, and answered no to everybody before.
 */
public class ServletWebSocketRoleTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .setForcedDependencies(List.of(
                    // The WebSocket server, as an application on this container declares it.
                    new ArtifactDependency("io.quarkus", "quarkus-websockets-deployment", null, "jar",
                            System.getProperty("quarkus.version", "3.39.5")),
                    new ArtifactDependency("io.quarkus", "quarkus-elytron-security-properties-file-deployment",
                            null, "jar", System.getProperty("quarkus.version", "3.39.5"))))
            .withApplicationRoot(jar -> jar.addClasses(ServletWebSocketRoleTest.class, Role.class))
            .overrideConfigKey("quarkus.atmosphere.packages", "org.atmosphere.quarkus.deployment")
            .overrideConfigKey("quarkus.http.test-port", "0")
            .overrideConfigKey("quarkus.http.auth.basic", "true")
            .overrideConfigKey("quarkus.security.users.embedded.enabled", "true")
            .overrideConfigKey("quarkus.security.users.embedded.plain-text", "true")
            .overrideConfigKey("quarkus.security.users.embedded.users.alice", "secret")
            .overrideConfigKey("quarkus.security.users.embedded.roles.alice", "operator,unregistered")
            .overrideConfigKey("quarkus.security.users.embedded.users.bob", "secret")
            .overrideConfigKey("quarkus.security.users.embedded.roles.bob", "user");

    /** Answers a WebSocket message with its caller and whether the caller has the roles. */
    @AtmosphereHandlerService(path = "/atmosphere/role")
    public static class Role implements AtmosphereHandler {
        @Override
        public void onRequest(AtmosphereResource r) throws IOException {
            var request = r.getRequest();
            if ("POST".equals(request.getMethod())) {
                var caller = request.getUserPrincipal();
                r.getResponse().write("caller=" + (caller == null ? null : caller.getName())
                        + " operator=" + request.isUserInRole("operator")
                        + " unregistered=" + request.isUserInRole("unregistered") + ";");
            }
        }

        @Override
        public void onStateChange(AtmosphereResourceEvent event) {
        }

        @Override
        public void destroy() {
        }
    }

    @TestHTTPResource("/atmosphere/role")
    URL roleUrl;

    @Test
    public void aConnectionHasTheRolesOfItsOwnCaller() throws Exception {
        var roles = LazyAtmosphereConfigurator.getFramework().getAtmosphereConfig().handshakeRoles();
        var registration = roles.register(() -> List.of("operator"));
        // Not closed: that waits for a connection a failure left open.
        var http = HttpClient.newHttpClient();
        try {
            // More than once: the event loops serve them all in turn.
            for (var round = 0; round < 5; round++) {
                assertAnswer(http, "alice", true);
                assertAnswer(http, "bob", false);
                assertAnswer(http, null, false);
            }
        } finally {
            http.shutdownNow();
            registration.close();
        }
    }

    private void assertAnswer(HttpClient http, String user, boolean operator) throws Exception {
        var received = new LinkedBlockingQueue<String>();
        var builder = http.newWebSocketBuilder();
        if (user != null) {
            builder.header("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8)));
        }
        var ws = builder.buildAsync(URI.create(roleUrl.toString().replaceFirst("^http", "ws")),
                new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        received.add(data.toString());
                        webSocket.request(1);
                        return null;
                    }
                }).get(10, TimeUnit.SECONDS);
        // Twice: a message must not use up what the handshake was granted.
        for (var i = 0; i < 2; i++) {
            ws.sendText("anything", true).get(5, TimeUnit.SECONDS);
            String frame;
            do {
                frame = received.poll(10, TimeUnit.SECONDS);
            } while (frame != null && !frame.contains("caller="));
            assertNotNull(frame, "no answer to the message of " + user);
            assertTrue(user == null || frame.contains("caller=" + user + " "), user + " was answered " + frame);
            assertTrue(frame.contains(" operator=" + operator + " unregistered=false;"),
                    user + " was answered " + frame);
        }
        ws.abort();
    }
}
