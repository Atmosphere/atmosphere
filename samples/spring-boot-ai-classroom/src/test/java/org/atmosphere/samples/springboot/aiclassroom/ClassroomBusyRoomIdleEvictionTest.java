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
package org.atmosphere.samples.springboot.aiclassroom;

import org.atmosphere.ai.RoomMemberIds;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.RawMessage;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A member whose connection goes half-open (a laptop lid, a network that drops
 * packets) must leave its room even when the room keeps broadcasting more
 * often than the idle timeout: a broadcast written to a WebSocket does not
 * count as hearing from it, only the frames the client sends do. A WebSocket
 * client that sends its heartbeats stays, and an SSE client, whose heartbeat
 * travels on separate requests, stays as long as the room writes to it.
 *
 * <p>Runs on the sample's real container with a three-second idle timeout
 * and nothing backdated: the clock moves only through the writes and the
 * frames of the clients.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "atmosphere.admin.enabled=false",
                "atmosphere.web-transport.enabled=false",
                "atmosphere.init-params[org.atmosphere.cpr.CometSupport.maxInactiveActivity]="
                        + ClassroomBusyRoomIdleEvictionTest.MAX_INACTIVE_MILLIS
        })
class ClassroomBusyRoomIdleEvictionTest {

    static final long MAX_INACTIVE_MILLIS = 3_000;

    /** The room broadcasts six times per idle timeout. */
    private static final long BROADCAST_EVERY_MILLIS = 500;

    /** The idle sweep runs every two seconds: three timeouts leave it room to run. */
    private static final long BUSY_FOR_MILLIS = 3 * MAX_INACTIVE_MILLIS + 2_000;

    private static final String ROOM = "/atmosphere/classroom/math";

    @Autowired
    private AtmosphereFramework framework;

    @LocalServerPort
    private int port;

    @Test
    void aSilentWebSocketLeavesABusyRoomWhileHeartbeatingAndSseMembersStay() throws Exception {
        var heartbeating = UUID.randomUUID().toString();
        var silent = UUID.randomUUID().toString();
        var sse = UUID.randomUUID().toString();

        var heartbeatingFrames = new CopyOnWriteArrayList<String>();
        var silentFrames = new CopyOnWriteArrayList<String>();
        var sseLines = new CopyOnWriteArrayList<String>();

        var heartbeatFailures = new CopyOnWriteArrayList<Throwable>();
        ScheduledExecutorService clock = Executors.newScheduledThreadPool(2);
        WebSocket heartbeatingSocket = null;
        WebSocket silentSocket = null;
        CompletableFuture<Void> sseStream = null;
        try {
            // A write no longer refreshes a WebSocket's idle clock, so the
            // heartbeats and the room's ticks start before anyone else connects:
            // a slow setup must not evict the heartbeating member before its
            // first heartbeat, nor the silent one before the room writes to it.
            var hb = connectWebSocket(heartbeating, heartbeatingFrames);
            heartbeatingSocket = hb;
            // What atmosphere.js does on its own over WebSocket: send the
            // heartbeat padding the handshake announced (X), well within the timeout.
            clock.scheduleAtFixedRate(() -> {
                try {
                    hb.sendText("X", true).get(1, TimeUnit.SECONDS);
                } catch (Exception e) {
                    heartbeatFailures.add(e);
                }
            }, 0, 1_000, TimeUnit.MILLISECONDS);
            awaitResource(heartbeating);
            awaitCount(heartbeatingFrames, f -> f.contains("\"action\":\"join\""), 1, 15);
            Broadcaster room = framework.getBroadcasterFactory().lookup(ROOM, false);
            assertThat(room).as("the math room's broadcaster").isNotNull();
            clock.scheduleAtFixedRate(() -> room.broadcast(new RawMessage(tick())),
                    0, BROADCAST_EVERY_MILLIS, TimeUnit.MILLISECONDS);

            silentSocket = connectWebSocket(silent, silentFrames);
            awaitResource(silent);
            sseStream = connectSse(sse, sseLines);
            awaitResource(sse);

            String silentLeave = leaveOf(silent);
            awaitCount(heartbeatingFrames, f -> f.contains(silentLeave), 1, BUSY_FOR_MILLIS / 1_000 + 5);
            assertThat(silentFrames).as("the room was writing to the silent member before it left")
                    .anyMatch(f -> f.contains("idle-test-tick"));
            assertThat(framework.atmosphereFactory().findResource(silent))
                    .as("the silent member's connection is closed")
                    .isEmpty();

            // Keep the room busy for three idle timeouts in all.
            Thread.sleep(BUSY_FOR_MILLIS);

            String last = tick();
            room.broadcast(new RawMessage(last)).get(5, TimeUnit.SECONDS);
            awaitCount(heartbeatingFrames, f -> f.contains(last), 1, 5);
            awaitCount(sseLines, l -> l.contains(last), 1, 5);
            assertThat(framework.atmosphereFactory().findResource(heartbeating))
                    .as("the WebSocket member that sends heartbeats is still connected")
                    .isPresent();
            assertThat(framework.atmosphereFactory().findResource(sse))
                    .as("the SSE member the room keeps writing to is still connected")
                    .isPresent();
            assertThat(heartbeatingFrames)
                    .as("only the silent member left the room")
                    .noneMatch(f -> f.contains(leaveOf(heartbeating)) || f.contains(leaveOf(sse)));
            assertThat(heartbeatFailures).as("every heartbeat was sent").isEmpty();
        } finally {
            clock.shutdownNow();
            if (heartbeatingSocket != null) {
                heartbeatingSocket.abort();
            }
            if (silentSocket != null) {
                silentSocket.abort();
            }
            if (sseStream != null) {
                sseStream.cancel(true);
            }
        }
    }

    private static String tick() {
        return "{\"type\":\"idle-test-tick\",\"id\":\"" + UUID.randomUUID() + "\"}";
    }

    private static String leaveOf(String uuid) {
        return "\"action\":\"leave\",\"memberId\":\"" + RoomMemberIds.of(uuid) + "\"";
    }

    private String query(String transport, String uuid) {
        return "?X-Atmosphere-Transport=" + transport + "&X-Atmosphere-tracking-id=" + uuid
                + "&X-Atmosphere-Framework=5.0.0&X-atmo-protocol=true";
    }

    private WebSocket connectWebSocket(String uuid, List<String> frames) throws Exception {
        return HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI.create("ws://localhost:" + port + ROOM + query("websocket", uuid)),
                        new WebSocket.Listener() {
                            private final StringBuilder buffer = new StringBuilder();

                            @Override
                            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                                buffer.append(data);
                                if (last) {
                                    frames.add(buffer.toString());
                                    buffer.setLength(0);
                                }
                                ws.request(1);
                                return CompletableFuture.completedFuture(null);
                            }
                        })
                .get(10, TimeUnit.SECONDS);
    }

    private CompletableFuture<Void> connectSse(String uuid, List<String> lines) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + ROOM + query("sse", uuid)))
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        return HttpClient.newHttpClient()
                .sendAsync(request, HttpResponse.BodyHandlers.ofLines())
                .thenAccept(response -> response.body().forEach(lines::add));
    }

    private AtmosphereResource awaitResource(String uuid) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var found = framework.atmosphereFactory().findResource(uuid);
            if (found.isPresent()) {
                return found.get();
            }
            Thread.sleep(20);
        }
        throw new AssertionError("no resource for " + uuid);
    }

    private static void awaitCount(List<String> received, Predicate<String> match, int count, long seconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (received.stream().filter(match).count() >= count) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError(count + " matching frame(s) expected within " + seconds + " s, got " + received);
    }
}
