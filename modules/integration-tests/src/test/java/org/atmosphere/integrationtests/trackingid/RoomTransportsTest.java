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

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.inject.Inject;
import org.atmosphere.client.TrackMessageSizeInterceptor;
import org.atmosphere.config.service.ManagedService;
import org.atmosphere.config.service.Message;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.RawMessage;
import org.atmosphere.integrationtests.trackingid.TrackingIdServer.Frames;
import org.atmosphere.metrics.AtmosphereMetrics;
import org.atmosphere.room.Room;
import org.atmosphere.room.RoomManager;
import org.atmosphere.room.RoomProtocolInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.atmosphere.integrationtests.trackingid.TrackingIdServer.PATH;
import static org.atmosphere.integrationtests.trackingid.TrackingIdServer.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A member of a room stays one, whatever the transport its frames and the room's messages travel on. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class RoomTransportsTest {

    /** Unlike the plain handler, it comes with the interceptors a {@code @ManagedService} gets by default. */
    @ManagedService(path = MANAGED)
    public static final class ManagedLobby {

        @Inject
        private AtmosphereConfig config;

        @Message
        public String onMessage(String message) throws Exception {
            if (message.startsWith("tell ")) {
                // Runs while the message is delivered to the client, which is in that room as well.
                RoomManager.getOrCreate(config.framework()).room(message.substring("tell ".length()))
                        .broadcast("{\"type\":\"told\"}").get();
                return "{\"type\":\"answered\"}";
            }
            return message;
        }
    }

    private static final String MANAGED = "/atmosphere/managed-lobby";
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private TrackingIdServer server;
    private Frames watcher;
    private WebSocket watcherSocket;

    @BeforeEach
    void start() throws Exception {
        start(false);
    }

    private void start(boolean authenticated) throws Exception {
        start(authenticated, Map.of());
    }

    private void start(boolean authenticated, Map<String, String> more) throws Exception {
        var params = new HashMap<>(Map.of(
                ApplicationConfig.UUIDBROADCASTERCACHE_CLIENT_IDLETIME, "3",
                ApplicationConfig.UUIDBROADCASTERCACHE_MAX_PER_CLIENT, "1000"));
        params.putAll(more);
        server = new TrackingIdServer(authenticated, "org.atmosphere.integrationtests.trackingid",
                List.of(RoomProtocolInterceptor.class, TrackMessageSizeInterceptor.class), params);
        watcher = new Frames();
        var id = "watcher-" + UUID.randomUUID();
        watcherSocket = server.open(PATH, id, authenticated ? "alice" : null, watcher);
        server.awaitHolder(id, authenticated ? "alice" : "nobody");
        watcherSocket.sendText(frame("join", "\"memberId\":\"watcher\""), true).get(5, TimeUnit.SECONDS);
        await(() -> lobby().memberInfo().containsKey(id), "the watcher joins");
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"websocket", "sse", "streaming", "long-polling"})
    void aMemberReceivesEveryMessageUntilItLeaves(String transport) throws Exception {
        try (var member = new Client(transport)) {
            member.send(frame("join", "\"memberId\":\"bob\""));
            await(() -> member.text().contains("join_ack"), "the join is acknowledged where it listens: " + member.text());
            await(() -> count(watcher.text(), "\"join\"") >= 1 && watcher.text().contains("bob"), "the others hear of it");

            for (var i = 1; i <= 4; i++) {
                var text = "message-" + i;
                watcherSocket.sendText(frame("broadcast", "\"data\":\"" + text + "\""), true).get(5, TimeUnit.SECONDS);
                await(() -> member.text().contains(text), text + " reaches the member: " + member.text());
            }
            for (var i = 1; i <= 4; i++) {
                assertEquals(1, count(member.text(), "message-" + i), "once: " + member.text());
            }
            member.send(frame("broadcast", "\"data\":\"from-bob\""));
            await(() -> watcher.text().contains("from-bob"), "it can speak: " + watcher.text());
            assertEquals("bob", lobby().memberInfo().get(member.id).id());
            assertFalse(watcher.text().contains("\"leave\""), "it never left: " + watcher.text());

            member.send(frame("leave", null));
            await(() -> watcher.text().contains("\"leave\""), "its leave is announced: " + watcher.text());
            assertFalse(lobby().memberInfo().containsKey(member.id));
        }
        Thread.sleep(1000);
        assertEquals(1, count(watcher.text(), "\"leave\""), "once: " + watcher.text());
    }

    @ParameterizedTest
    @ValueSource(strings = {"websocket", "sse", "streaming", "long-polling"})
    void aMemberWhoseClientClosesLeavesOnce(String transport) throws Exception {
        String id;
        try (var member = new Client(transport)) {
            id = member.id;
            member.send(frame("join", "\"memberId\":\"bob\""));
            await(() -> member.text().contains("join_ack"), "the join is acknowledged: " + member.text());
            watcherSocket.sendText(frame("broadcast", "\"data\":\"one\""), true).get(5, TimeUnit.SECONDS);
            await(() -> member.text().contains("one"), "it receives: " + member.text());
        }
        await(() -> watcher.text().contains("\"leave\""), "its leave is announced: " + watcher.text());
        assertFalse(lobby().memberInfo().containsKey(id), "and it is no member any more");
        Thread.sleep(1000);
        assertEquals(1, count(watcher.text(), "\"leave\""), "once: " + watcher.text());
    }

    @ParameterizedTest
    @ValueSource(strings = {"websocket", "sse", "streaming", "long-polling"})
    void aMemberIsOneConnectionInTheMetrics(String transport) throws Exception {
        // The watcher connected before the install: it is in none of the figures.
        var registry = new SimpleMeterRegistry();
        AtmosphereMetrics.install(server.framework(), registry);
        var active = registry.find("atmosphere.connections.active").gauge();
        var disconnects = registry.find("atmosphere.connections.disconnects").counter();
        try (var member = new Client(transport)) {
            member.send(frame("join", "\"memberId\":\"bob\""));
            await(() -> member.text().contains("join_ack"), "the join is acknowledged: " + member.text());
            for (var i = 1; i <= 4; i++) {
                var text = "message-" + i;
                watcherSocket.sendText(frame("broadcast", "\"data\":\"" + text + "\""), true).get(5, TimeUnit.SECONDS);
                await(() -> member.text().contains(text), text + " reaches the member: " + member.text());
                assertEquals(1.0, active.value(), "after " + text);
            }
            assertEquals(0.0, disconnects.count(), "it is still there");
        }
        await(() -> active.value() == 0, "it is gone: " + active.value());
        await(() -> disconnects.count() == 1, "its end is counted: " + disconnects.count());
        Thread.sleep(500);
        assertEquals(1.0, disconnects.count(), "once");
        assertEquals(0.0, active.value());
    }

    @Test
    void aLongPollingMemberThatStopsPollingLeavesOnce() throws Exception {
        var id = "bob-" + UUID.randomUUID();
        assertEquals(200, server.post(PATH, id, null, frame("join", "\"memberId\":\"bob\"")));
        await(() -> lobby().memberInfo().containsKey(id), "it joins");
        await(() -> watcher.text().contains("\"leave\""), "its leave is announced: " + watcher.text());
        assertFalse(lobby().memberInfo().containsKey(id));
        Thread.sleep(1000);
        assertEquals(1, count(watcher.text(), "\"leave\""), "once: " + watcher.text());
    }

    @Test
    void whatIsSentBetweenTwoPollsComesUpToTheBound() throws Exception {
        server.close();
        start(false, Map.of(ApplicationConfig.UUIDBROADCASTERCACHE_MAX_PER_CLIENT, "5"));
        var id = "bob-" + UUID.randomUUID();
        assertEquals(200, server.post(PATH, id, null, frame("join", "\"memberId\":\"bob\"")));
        assertTrue(poll(id, null).contains("join_ack"));
        for (var i = 1; i <= 7; i++) {
            watcherSocket.sendText(frame("broadcast", "\"data\":\"m-" + i + "\""), true).get(5, TimeUnit.SECONDS);
        }
        Thread.sleep(500);
        // A client that cannot tell two messages in one answer apart gets one per poll.
        assertEquals("m-3", JSON.readTree(poll(id, null)).path("data").asString(), "the oldest are dropped");
        assertEquals("m-4", JSON.readTree(poll(id, null)).path("data").asString());
        var rest = server.http.send(HttpRequest.newBuilder(URI.create(server.server.getBaseUrl() + PATH
                        + "?X-Atmosphere-tracking-id=" + id + "&X-Atmosphere-Transport=long-polling"
                        + "&X-Atmosphere-Framework=5.0.0&X-Atmosphere-TrackMessageSize=true")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
        assertEquals(List.of("m-5", "m-6", "m-7"),
                split(rest).stream().map(m -> m.path("data").asString()).toList(), rest);
    }

    @Test
    void aLongPollingMemberIsSentTheHistory() throws Exception {
        lobby().enableHistory(10);
        watcherSocket.sendText(frame("broadcast", "\"data\":\"before\""), true).get(5, TimeUnit.SECONDS);
        Thread.sleep(300);
        try (var member = new Client("long-polling")) {
            member.send(frame("join", "\"memberId\":\"bob\""));
            await(() -> member.text().contains("before"), "what was said before it joined: " + member.text());
            watcherSocket.sendText(frame("broadcast", "\"data\":\"after\""), true).get(5, TimeUnit.SECONDS);
            await(() -> member.text().contains("after"), "and after: " + member.text());
            assertEquals(1, count(member.text(), "before"), "once: " + member.text());
            assertEquals(1, count(member.text(), "after"), "once: " + member.text());
        }
    }

    @Test
    void aLongPollingMemberThatComesBackOverAWebSocketIsOneMember() throws Exception {
        var id = "bob-" + UUID.randomUUID();
        assertEquals(200, server.post(PATH, id, null, frame("join", "\"memberId\":\"bob\"")));
        await(() -> lobby().memberInfo().containsKey(id), "it joins");
        var frames = new Frames();
        var socket = server.open(PATH, id, null, frames);
        server.awaitHolder(id, "nobody");
        socket.sendText(frame("join", "\"memberId\":\"bob\""), true).get(5, TimeUnit.SECONDS);
        await(() -> frames.text().contains("join_ack"), "it joins again");
        Thread.sleep(4500);
        watcherSocket.sendText(frame("broadcast", "\"data\":\"still-here\""), true).get(5, TimeUnit.SECONDS);
        await(() -> frames.text().contains("still-here"), "it receives: " + frames.text());
        assertEquals(1, count(frames.text(), "still-here"));
        assertEquals("bob", lobby().memberInfo().get(id).id());
        assertEquals(2, lobby().size());
    }

    @Test
    void theMessagesOfALongPollingMemberAreForItsUserOnly() throws Exception {
        server.close();
        start(true);
        var id = "bob-" + UUID.randomUUID();
        assertEquals(200, server.post(PATH, id, "bob", frame("join", "\"memberId\":\"bob\"")));
        await(() -> lobby().memberInfo().containsKey(id), "it joins");

        var stolen = server.get(PATH, id, "long-polling", "carol").get(5, TimeUnit.SECONDS);
        assertEquals(403, stolen.statusCode());
        assertFalse(stolen.body().contains("join_ack"), stolen.body());
        assertEquals(403, server.post(PATH, id, "carol", frame("broadcast", "\"data\":\"as-bob\"")));
        assertEquals(403, server.post(PATH, id, "carol", frame("leave", null)));
        assertEquals(403, server.get(PATH, id, "close", "carol").get(5, TimeUnit.SECONDS).statusCode());

        assertTrue(lobby().memberInfo().containsKey(id), "it is still a member");
        assertTrue(poll(id, "bob").contains("join_ack"));
        assertFalse(watcher.text().contains("as-bob"), watcher.text());
    }

    @ParameterizedTest
    @CsvSource({"sse,plain", "streaming,plain", "long-polling,plain",
            "sse,managed-lobby", "streaming,managed-lobby", "long-polling,managed-lobby"})
    void everyMessageCanBeParsedAndComesOnceInOrder(String transport, String endpoint) throws Exception {
        try (var member = new Client(transport, "/atmosphere/" + endpoint)) {
            member.send(frame("join", "\"memberId\":\"bob\""));
            for (var i = 1; i <= 20; i++) {
                watcherSocket.sendText(frame("broadcast", "\"data\":\"<m> & é 日本 " + i + "\""), true).get(5, TimeUnit.SECONDS);
            }
            await(() -> member.text().contains("日本 20"), "the last one arrives: " + member.text());
            var frames = member.messages();
            assertEquals("join_ack", frames.getFirst().path("type").asString(), member.text());
            var received = frames.stream().filter(m -> "message".equals(m.path("type").asString()))
                    .map(m -> m.path("data").asString()).toList();
            assertEquals(IntStream.rangeClosed(1, 20).mapToObj(i -> "<m> & é 日本 " + i).toList(), received, member.text());
        }
    }

    /** Each room, and the endpoint, writes to the connection from its own threads. */
    @ParameterizedTest
    @ValueSource(strings = {"sse", "streaming", "long-polling"})
    void aConnectionInSeveralBusyRoomsLosesNothing(String transport) throws Exception {
        var rooms = List.of("lobby", "red", "green", "blue");
        var perRoom = 100;
        try (var member = new Client(transport)) {
            for (var room : rooms) {
                member.send(frame("join", "\"memberId\":\"bob\"").replace("lobby", room));
            }
            for (var room : rooms) {
                await(() -> room(room).memberInfo().containsKey(member.id), "it is in " + room);
            }
            await(() -> count(member.text(), "join_ack") == rooms.size(), "it is told: " + member.text());
            var speakers = new ArrayList<Thread>();
            for (var room : rooms) {
                speakers.add(Thread.ofVirtual().start(() -> {
                    for (var i = 0; i < perRoom; i++) {
                        room(room).broadcast("{\"type\":\"said\",\"room\":\"" + room + "\",\"n\":" + i + "}");
                    }
                }));
            }
            var endpoint = server.framework().getBroadcasterFactory().lookup(PATH, true);
            speakers.add(Thread.ofVirtual().start(() -> {
                for (var i = 0; i < perRoom; i++) {
                    endpoint.broadcast(new RawMessage("{\"type\":\"said\",\"room\":\"endpoint\",\"n\":" + i + "}"));
                }
            }));
            for (var speaker : speakers) {
                speaker.join();
            }
            await(() -> count(member.text(), "\"said\"") >= (rooms.size() + 1) * perRoom,
                    "all arrive, not " + count(member.text(), "\"said\""));
            for (var room : Stream.concat(rooms.stream(), Stream.of("endpoint")).toList()) {
                assertEquals(IntStream.range(0, perRoom).boxed().toList(), member.messages().stream()
                        .filter(m -> "said".equals(m.path("type").asString()) && room.equals(m.path("room").asString()))
                        .map(m -> m.path("n").asInt()).toList(), "each once and in order in " + room);
            }
            for (var room : rooms) {
                assertTrue(room(room).memberInfo().containsKey(member.id), "it is still in " + room);
            }
        }
    }

    /** A handler may wait, during a delivery to a client, for a broadcast that reaches the same client. */
    @ParameterizedTest
    @ValueSource(strings = {"websocket", "sse", "streaming"})
    void aHandlerCanWaitForAnotherBroadcastToTheClientItIsDeliveredTo(String transport) throws Exception {
        try (var member = new Client(transport, MANAGED)) {
            member.send(frame("join", "\"memberId\":\"bob\""));
            await(() -> member.text().contains("join_ack"), "it joins: " + member.text());
            server.framework().getBroadcasterFactory().lookup(MANAGED, true).broadcast("tell lobby");
            await(() -> member.text().contains("answered"), "the handler ends: " + member.text());
            assertTrue(member.text().contains("told"), member.text());
            lobby().broadcast("{\"type\":\"later\"}");
            await(() -> member.text().contains("later"), "and the client still receives: " + member.text());
        }
    }

    /** What the room kept for a client that lost its connection comes first, and does not end its membership. */
    @ParameterizedTest
    @ValueSource(strings = {"sse", "websocket"})
    void aClientThatFallsBackToLongPollingGetsWhatItMissedAndStaysIn(String transport) throws Exception {
        String id;
        try (var member = new Client(transport, MANAGED)) {
            id = member.id;
            member.send(frame("join", "\"memberId\":\"bob\""));
            await(() -> member.text().contains("join_ack"), "it joins: " + member.text());
        }
        await(() -> !lobby().memberInfo().containsKey(id), "it is gone");
        lobby().broadcast("{\"type\":\"missed\"}");
        Thread.sleep(200);
        try (var member = new Client("long-polling", MANAGED, id)) {
            member.send(frame("join", "\"memberId\":\"bob\""));
            await(() -> member.text().contains("missed"), "what it missed: " + member.text());
            lobby().broadcast("{\"type\":\"after\"}");
            await(() -> member.text().contains("after"), "it is in the room: " + member.text());
        }
    }

    @Test
    void aQuietRoomKeepsItsLongPollingMember() throws Exception {
        server.close();
        start(false, Map.of(ApplicationConfig.MAX_INACTIVE, "1000"));
        try (var member = new Client("long-polling")) {
            member.send(frame("join", "\"memberId\":\"bob\""));
            await(() -> member.text().contains("join_ack"), "it joins: " + member.text());
            var polls = member.polls.get();
            await(() -> member.polls.get() >= polls + 2, "the server ends its idle polls");
            assertTrue(lobby().memberInfo().containsKey(member.id), "it is still a member");
            // The watcher's idle WebSocket ends in the same sweep as a poll.
            await(() -> member.text().contains("\"leave\""), "it hears who left: " + member.text());
            lobby().broadcast("{\"type\":\"after\"}");
            await(() -> member.text().contains("after"), "it receives: " + member.text());
        }
    }

    /** What a client does whose connection was cut without the server noticing. */
    @Test
    void aLongPollingMemberThatPollsAgainWhileItsPollWaitsStaysIn() throws Exception {
        try (var member = new Client("long-polling")) {
            member.send(frame("join", "\"memberId\":\"bob\""));
            await(() -> member.text().contains("join_ack"), "it joins: " + member.text());
            server.awaitHolder(member.id, "nobody");
            member.closed = true;
            var first = server.framework().atmosphereFactory().findResource(member.id).orElseThrow();
            var second = server.get(PATH, member.id, "long-polling", null);
            await(() -> server.framework().atmosphereFactory().findResource(member.id)
                    .filter(r -> r != first && r.isSuspended()).isPresent(), "the second poll waits");
            assertTrue(lobby().memberInfo().containsKey(member.id), "it is still a member");
            lobby().broadcast("{\"type\":\"after\"}");
            assertTrue(second.get(5, TimeUnit.SECONDS).body().contains("after"), "it receives: " + second.get().body());
            assertFalse(watcher.text().contains("\"leave\""), "nobody is told it left: " + watcher.text());
        }
    }

    /** Each of the broadcasters of a long-polling request ends it: not while another one writes to it. */
    @Test
    void aPollSharedByBroadcastersIsAnsweredWhole() throws Exception {
        var extra = server.framework().getBroadcasterFactory().lookup("/extra", true);
        for (var i = 0; i < 150; i++) {
            var id = "shared-" + i;
            var answer = server.get(PATH, id, "long-polling", null);
            await(() -> server.framework().atmosphereFactory().findResource(id)
                    .filter(AtmosphereResource::isSuspended).isPresent(), "it polls");
            var poll = server.framework().atmosphereFactory().findResource(id).orElseThrow();
            extra.addAtmosphereResource(poll);
            var both = new CyclicBarrier(2);
            for (var broadcaster : List.of(server.plainBroadcaster(), extra)) {
                Thread.ofPlatform().start(() -> {
                    try {
                        both.await();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    broadcaster.broadcast(new RawMessage("{\"said\":\"" + "x".repeat(20_000) + "\"}"), poll);
                });
            }
            var body = answer.get(5, TimeUnit.SECONDS).body();
            assertTrue(body.strip().endsWith("x\"}"), "answer " + i + " is whole: " + body.length());
        }
    }

    @Test
    void aClientThatClosesWhileItJoinsIsNoMember() throws Exception {
        try (var pool = Executors.newFixedThreadPool(8)) {
            for (var i = 0; i < 300; i++) {
                var id = "racer-" + i;
                var pause = i % 5 * 100_000L;
                pool.submit(() -> server.post(PATH, id, null, frame("join", "\"memberId\":\"bob\"")));
                pool.submit(() -> {
                    LockSupport.parkNanos(pause);
                    return server.get(PATH, id, "close", null).get(5, TimeUnit.SECONDS);
                });
            }
        }
        // Who joined after its close message leaves as one that does not poll.
        await(() -> lobby().members().stream().noneMatch(m -> m.uuid().startsWith("racer-")), "none stays");
    }

    /** Older atmosphere.js clients name the member and the target otherwise. */
    @Test
    void aDirectMessageOfAnOlderClientReachesItsTargetOnly() throws Exception {
        try (var bob = new Client("websocket"); var carol = new Client("websocket")) {
            bob.send(frame("join", "\"member\":{\"id\":\"bob\",\"info\":{\"name\":\"Bob\"}}"));
            carol.send(frame("join", "\"member\":{\"id\":\"carol\"}"));
            await(() -> lobby().memberInfo().containsKey(carol.id), "they join");
            assertEquals("Bob", lobby().memberInfo().get(bob.id).metadata().get("name"));
            carol.send(frame("direct", "\"target\":\"bob\",\"data\":\"psst\""));
            await(() -> bob.text().contains("psst"), "bob hears: " + bob.text());
            Thread.sleep(300);
            assertFalse(carol.text().contains("psst"), carol.text());
            assertFalse(watcher.text().contains("psst"), watcher.text());
        }
    }

    /** A page reloaded without a close message leaves its previous connection in the room for a while. */
    @Test
    void aDirectMessageReachesEveryConnectionOfItsTarget() throws Exception {
        var clients = new ArrayList<Client>();
        try (var carol = new Client("websocket")) {
            for (var i = 0; i < 6; i++) {
                var bob = new Client("long-polling");
                clients.add(bob);
                bob.send(frame("join", "\"memberId\":\"bob\""));
                await(() -> bob.text().contains("join_ack"), "it joins: " + bob.text());
            }
            carol.send(frame("join", "\"memberId\":\"carol\""));
            await(() -> lobby().memberInfo().containsKey(carol.id), "carol joins");
            carol.send(frame("direct", "\"targetId\":\"bob\",\"data\":\"psst\""));
            for (var bob : clients) {
                await(() -> bob.text().contains("psst"), "each hears: " + bob.text());
                assertEquals(1, bob.text().split("psst", -1).length - 1, "once: " + bob.text());
            }
            assertFalse(watcher.text().contains("psst"), watcher.text());
        } finally {
            for (var bob : clients) {
                bob.close();
            }
        }
    }

    @Test
    void aLongPollingMemberJoinsAgainWithoutLosingItsPoll() throws Exception {
        try (var member = new Client("long-polling")) {
            for (var i = 1; i <= 3; i++) {
                var joins = i;
                member.send(frame("join", "\"memberId\":\"bob\""));
                await(() -> count(member.text(), "join_ack") == joins, "join " + joins + ": " + member.text());
            }
            watcherSocket.sendText(frame("broadcast", "\"data\":\"after\""), true).get(5, TimeUnit.SECONDS);
            await(() -> member.text().contains("after"), "it receives: " + member.text());
            assertEquals(1, count(member.text(), "after"), member.text());
            assertFalse(watcher.text().contains("\"leave\""), "it never left: " + watcher.text());
        }
    }

    @Test
    void aLongPollingMemberClosedByTheApplicationLeavesAndCanJoinAgain() throws Exception {
        try (var member = new Client("long-polling")) {
            member.send(frame("join", "\"memberId\":\"bob\""));
            await(() -> member.text().contains("join_ack"), "it joins: " + member.text());
            var joined = lobby().members().stream().filter(m -> m.uuid().equals(member.id)).findFirst().orElseThrow();
            assertEquals("127.0.0.1", joined.getRequest().getRemoteAddr());
            assertEquals(PATH, joined.getRequest().getRequestURI());
            assertEquals("lobby", joined.getBroadcaster().getID().replaceAll(".*/", ""));

            joined.close();
            await(() -> watcher.text().contains("\"leave\""), "its leave is announced: " + watcher.text());
            assertFalse(lobby().memberInfo().containsKey(member.id));

            member.send(frame("join", "\"memberId\":\"bob\""));
            await(() -> count(member.text(), "join_ack") == 2, "it joins again: " + member.text());
            watcherSocket.sendText(frame("broadcast", "\"data\":\"after\""), true).get(5, TimeUnit.SECONDS);
            await(() -> member.text().contains("after"), "it receives: " + member.text());
            assertEquals(1, count(watcher.text(), "\"leave\""), watcher.text());
        }
    }

    @Test
    void oneLongPollingMemberTooManyIsRefused() throws Exception {
        server.close();
        start(false, Map.of(RoomProtocolInterceptor.MAX_POLLERS_PARAM, "1"));
        assertEquals(200, server.post(PATH, "bob-1", null, frame("join", "\"memberId\":\"bob\"")));
        await(() -> lobby().memberInfo().containsKey("bob-1"), "the first joins");
        var refused = server.http.send(HttpRequest.newBuilder(URI.create(server.server.getBaseUrl() + PATH
                        + "?X-Atmosphere-tracking-id=bob-2&X-Atmosphere-Transport=long-polling&X-Atmosphere-Framework=5.0.0"))
                .POST(HttpRequest.BodyPublishers.ofString(frame("join", "\"memberId\":\"bob\""))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals("error", JSON.readTree(refused.body()).path("type").asString(), refused.body());
        assertFalse(lobby().memberInfo().containsKey("bob-2"));
        assertEquals(200, server.post(PATH, "bob-1", null, frame("join", "\"memberId\":\"bob\"")));
        assertTrue(lobby().memberInfo().containsKey("bob-1"), "who is in may join again");
    }

    private String poll(String id, String user) throws Exception {
        return server.get(PATH, id, "long-polling", user).get(5, TimeUnit.SECONDS).body();
    }

    private Room lobby() {
        return room("lobby");
    }

    private Room room(String name) {
        return RoomManager.getOrCreate(server.framework()).room(name);
    }

    /** What atmosphere.js does with {@code trackMessageLength}: each message comes after its length. */
    private static List<JsonNode> split(String text) {
        var messages = new ArrayList<JsonNode>();
        for (var at = 0; at < text.length(); ) {
            var bar = text.indexOf('|', at);
            var length = Integer.parseInt(text.substring(at, bar).trim());
            at = bar + 1 + length;
            messages.add(JSON.readTree(text.substring(bar + 1, at)));
        }
        return messages;
    }

    private static String frame(String type, String more) {
        return "{\"type\":\"" + type + "\",\"room\":\"lobby\"" + (more != null ? "," + more : "") + "}";
    }

    private static int count(String text, String what) {
        return text.split(java.util.regex.Pattern.quote(what), -1).length - 1;
    }

    /** What atmosphere.js does on each transport: it reads its connection only, never the reply to a POST. */
    private final class Client implements AutoCloseable {

        final String id;
        final AtomicInteger polls = new AtomicInteger();
        private final String transport;
        private final String path;
        private final ByteArrayOutputStream text = new ByteArrayOutputStream();
        private final Frames frames = new Frames();
        private WebSocket socket;
        private volatile boolean closed;

        Client(String transport) throws Exception {
            this(transport, PATH);
        }

        Client(String transport, String path) throws Exception {
            this(transport, path, "bob-" + UUID.randomUUID());
        }

        Client(String transport, String path, String id) throws Exception {
            this.id = id;
            this.transport = transport;
            this.path = path;
            if ("websocket".equals(transport)) {
                socket = server.open(path, id, null, frames);
            } else {
                Thread.ofVirtual().start(this::read);
            }
            server.awaitHolder(id, "nobody");
        }

        private void read() {
            do {
                polls.incrementAndGet();
                try {
                    var response = server.http.send(HttpRequest.newBuilder(uri(transport)).GET().build(),
                            HttpResponse.BodyHandlers.ofInputStream());
                    try (var body = response.body()) {
                        var buffer = new byte[8192];
                        for (int n; (n = body.read(buffer)) >= 0; ) {
                            text.write(buffer, 0, n);
                        }
                    }
                } catch (IOException e) {
                    return;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            } while (!closed && "long-polling".equals(transport));
        }

        private URI uri(String transport) {
            return URI.create(server.server.getBaseUrl() + path + "?X-Atmosphere-tracking-id=" + id
                    + "&X-Atmosphere-Transport=" + transport + "&X-Atmosphere-Framework=5.0.0"
                    + "&X-Atmosphere-TrackMessageSize=true");
        }

        /** What it was sent, each message parsed. */
        List<JsonNode> messages() {
            var received = text();
            if ("sse".equals(transport)) {
                received = received.lines().filter(line -> line.startsWith("data:"))
                        .map(line -> line.substring("data:".length())).collect(Collectors.joining());
            }
            return split(received.strip());
        }

        String text() {
            return socket != null ? frames.text() : text.toString(StandardCharsets.UTF_8);
        }

        void send(String frame) throws Exception {
            if (socket != null) {
                socket.sendText(frame, true).get(5, TimeUnit.SECONDS);
            } else {
                assertEquals(200, server.http.send(HttpRequest.newBuilder(uri(transport))
                        .header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString(frame)).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode());
            }
        }

        /** Tells the server, as a client that closes does. */
        @Override
        public void close() {
            closed = true;
            if (socket != null) {
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
                return;
            }
            server.http.sendAsync(HttpRequest.newBuilder(uri("close")).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).join();
        }
    }
}
