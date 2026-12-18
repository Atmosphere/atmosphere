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
package org.atmosphere.integrationtests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.metrics.AtmosphereMetrics;
import org.atmosphere.room.RoomProtocolInterceptor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * On a real Jetty WebSocket, {@code atmosphere.messages.delivered} counts each frame a
 * broadcaster wrote to a client once, the way the chat samples use it: the connections
 * suspended on a {@code @ManagedService} endpoint also join a Room protocol room, so each
 * one is a member of two broadcasters.
 */
@Tag("core")
@SuppressWarnings("try") // EmbeddedAtmosphereServer.close() declares Exception
public class MetricsDeliveredWebSocketTest {

    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @Test
    public void eachBroadcastFrameAClientReceivesIsCountedOnce() throws Exception {
        // The server closes first: it ends the WebSockets a failed assertion left open,
        // which HttpClient.close() would otherwise wait for.
        try (var http = HttpClient.newHttpClient();
             var server = new EmbeddedAtmosphereServer().withInitOnStart()) {
            server.start();
            var framework = server.getFramework();
            var registry = new SimpleMeterRegistry();
            AtmosphereMetrics.install(framework, registry);
            var rooms = new RoomProtocolInterceptor();
            rooms.configure(framework.getAtmosphereConfig());
            framework.interceptor(rooms);

            var alice = new Frames();
            var bob = new Frames();
            var aliceWs = http.newWebSocketBuilder().buildAsync(uri(server), alice).join();
            var bobWs = http.newWebSocketBuilder().buildAsync(uri(server), bob).join();
            awaitTrue(() -> {
                Broadcaster echo = framework.getBroadcasterFactory().lookup("/echo", false);
                return echo != null && echo.getAtmosphereResources().size() == 2;
            }, "both clients suspended on /echo");

            // The endpoint broadcasts to both.
            aliceWs.sendText("hello-echo", true).join();
            awaitTrue(() -> alice.has("hello-echo") && bob.has("hello-echo"), "echo reached both");

            // Both join the room: bob's join is announced to alice; the join_ack is a
            // direct write, not a broadcast.
            aliceWs.sendText("{\"type\":\"join\",\"room\":\"lobby\",\"memberId\":\"alice\"}", true).join();
            awaitTrue(() -> alice.has("join_ack"), "alice joined");
            bobWs.sendText("{\"type\":\"join\",\"room\":\"lobby\",\"memberId\":\"bob\"}", true).join();
            awaitTrue(() -> bob.has("join_ack") && alice.has("\"presence\""), "bob joined");

            // A room message goes to everyone but its sender.
            aliceWs.sendText("{\"type\":\"broadcast\",\"room\":\"lobby\",\"data\":\"hello-room\"}", true).join();
            awaitTrue(() -> bob.has("hello-room"), "the room message reached bob");

            // Now members of two broadcasters, both still get the endpoint's broadcast.
            bobWs.sendText("hello-again", true).join();
            awaitTrue(() -> alice.has("hello-again") && bob.has("hello-again"), "second echo reached both");

            var broadcastFrames = alice.broadcastFrames() + bob.broadcastFrames();
            assertEquals(6, broadcastFrames, "alice " + alice.received + ", bob " + bob.received);
            awaitTrue(() -> delivered(registry) >= broadcastFrames, "the counter caught up");
            Thread.sleep(300);
            assertEquals(broadcastFrames, delivered(registry),
                    "one delivery per frame a broadcaster wrote; alice " + alice.received + ", bob " + bob.received);

            aliceWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
            bobWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    private static double delivered(SimpleMeterRegistry registry) {
        return registry.find("atmosphere.messages.delivered").counter().count();
    }

    private static void awaitTrue(BooleanSupplier condition, String what) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting: " + what);
            Thread.sleep(25);
        }
    }

    private static URI uri(EmbeddedAtmosphereServer server) {
        return URI.create(server.getWebSocketUrl() + "/echo?X-Atmosphere-tracking-id=" + UUID.randomUUID()
                + "&X-Atmosphere-Transport=websocket&X-Atmosphere-Framework=5.0.0");
    }

    /** The non-blank text frames a client received. */
    private static final class Frames implements WebSocket.Listener {
        final List<String> received = new CopyOnWriteArrayList<>();
        private final StringBuilder buffer = new StringBuilder();

        boolean has(String fragment) {
            return received.stream().anyMatch(frame -> frame.contains(fragment));
        }

        /** Everything but the join acknowledgement, which the room writes directly. */
        int broadcastFrames() {
            return (int) received.stream().filter(frame -> !frame.contains("join_ack")).count();
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                var frame = buffer.toString();
                buffer.setLength(0);
                if (!frame.isBlank()) {
                    received.add(frame);
                }
            }
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }
    }
}
