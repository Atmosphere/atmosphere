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
package org.atmosphere.integrationtests.ai.voice;

import org.atmosphere.ai.voice.VoiceEndpointHandler;
import org.atmosphere.ai.voice.VoiceSessionConfig;
import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The voice endpoint's provider sessions follow their WebSocket over a live server. */
@Tag("core")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class VoiceEndpointIntegrationTest {

    private EmbeddedAtmosphereServer server;
    private HttpClient httpClient;

    @BeforeEach
    public void setUp() throws Exception {
        RecordingVoiceProvider.SESSIONS.clear();
        RecordingVoiceProvider.available = true;
        server = new EmbeddedAtmosphereServer()
                .withAnnotationPackage("org.atmosphere.integrationtests.ai.voice")
                .withInitOnStart();
        server.getFramework().addAtmosphereHandler("/voice", new VoiceEndpointHandler(VoiceSessionConfig.of("", "")));
        server.start();
        httpClient = HttpClient.newHttpClient();
    }

    @AfterEach
    public void tearDown() throws Exception {
        RecordingVoiceProvider.available = false;
        httpClient.shutdownNow();
        server.close();
    }

    @Test
    public void aClosedSocketClosesItsProviderSession() throws Exception {
        var socket = open(UUID.randomUUID().toString());
        socket.sendText("hello", true).get(5, TimeUnit.SECONDS);
        awaitTrue(() -> List.of("hello").equals(session(0).texts), "the frame reaches the provider");

        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);

        awaitTrue(() -> session(0).closed, "the provider session ends with its socket");
    }

    @Test
    public void aReconnectionUnderOneTrackingIdTakesOverAndClosesTheOlderSession() throws Exception {
        var id = UUID.randomUUID().toString();
        open(id);
        var again = open(id);

        awaitTrue(() -> session(0).closed, "the replaced socket's provider session is closed");
        again.sendText("back", true).get(5, TimeUnit.SECONDS);
        awaitTrue(() -> List.of("back").equals(session(1).texts), "the frame reaches the new session");
        assertFalse(session(1).closed);
        assertEquals(2, RecordingVoiceProvider.SESSIONS.size());
    }

    private static RecordingVoiceProvider.Session session(int index) {
        return RecordingVoiceProvider.SESSIONS.get(index);
    }

    private WebSocket open(String id) throws InterruptedException {
        var opened = RecordingVoiceProvider.SESSIONS.size();
        var socket = httpClient.newWebSocketBuilder().buildAsync(URI.create(server.getWebSocketUrl()
                + "/voice?X-Atmosphere-tracking-id=" + id
                + "&X-Atmosphere-Transport=websocket&X-Atmosphere-Framework=5.0.0"), new WebSocket.Listener() {
                }).join();
        awaitTrue(() -> RecordingVoiceProvider.SESSIONS.size() > opened, "a provider session is opened");
        return socket;
    }

    private static void awaitTrue(BooleanSupplier condition, String message) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), message);
    }
}
