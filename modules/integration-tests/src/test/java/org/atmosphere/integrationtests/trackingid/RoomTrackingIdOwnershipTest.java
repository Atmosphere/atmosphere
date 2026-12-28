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

import org.atmosphere.integrationtests.trackingid.TrackingIdServer.Frames;
import org.atmosphere.room.Room;
import org.atmosphere.room.RoomManager;
import org.atmosphere.room.RoomProtocolInterceptor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.http.WebSocket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.atmosphere.integrationtests.trackingid.TrackingIdServer.PATH;
import static org.atmosphere.integrationtests.trackingid.TrackingIdServer.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A room frame posted over HTTP acts as the member of the tracking id it names:
 * only the user signed in on that member's connection may send one.
 */
@Tag("core")
public class RoomTrackingIdOwnershipTest {

    private static final String LOBBY = "lobby";

    private static String join(String member) {
        return "{\"type\":\"join\",\"room\":\"lobby\",\"memberId\":\"" + member + "\"}";
    }

    private static String broadcast(String text) {
        return "{\"type\":\"broadcast\",\"room\":\"lobby\",\"data\":\"" + text + "\"}";
    }

    private static final String LEAVE = "{\"type\":\"leave\",\"room\":\"lobby\"}";

    private static Room lobby(TrackingIdServer server) {
        return RoomManager.getOrCreate(server.framework()).room(LOBBY);
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void anotherUsersRoomFramesAreRefused() throws Exception {
        try (var server = new TrackingIdServer(true, "org.atmosphere.integrationtests.trackingid",
                List.of(RoomProtocolInterceptor.class))) {
            var aliceId = "alice-" + UUID.randomUUID();
            var alice = new Frames();
            var aliceSocket = server.open(PATH, aliceId, "alice", alice);
            server.awaitHolder(aliceId, "alice");
            aliceSocket.sendText(join("alice"), true).get(5, TimeUnit.SECONDS);
            await(() -> lobby(server).memberInfo().containsKey(aliceId), "Alice joins");
            var carolId = "carol-" + UUID.randomUUID();
            var carol = new Frames();
            var carolSocket = server.open(PATH, carolId, "carol", carol);
            server.awaitHolder(carolId, "carol");
            carolSocket.sendText(join("carol"), true).get(5, TimeUnit.SECONDS);
            await(() -> lobby(server).memberInfo().containsKey(carolId), "Carol joins");

            assertEquals(403, server.post(PATH, aliceId, "bob", broadcast("as-alice")));
            assertEquals(403, server.post(PATH, aliceId, "bob", join("mallory")));
            assertEquals(403, server.post(PATH, aliceId, "bob", LEAVE));

            assertEquals("alice", lobby(server).memberInfo().get(aliceId).id(), "Alice is still the member");
            aliceSocket.sendText(broadcast("from-alice"), true).get(5, TimeUnit.SECONDS);
            await(() -> carol.text().contains("from-alice"), "Carol hears Alice: " + carol.text());
            assertFalse(carol.text().contains("as-alice"), "and nothing sent as her: " + carol.text());
            assertFalse(carol.text().contains("mallory"), "no other member under her id: " + carol.text());
            assertFalse(carol.text().contains("leave"), "she never left: " + carol.text());
            carolSocket.sendText(broadcast("from-carol"), true).get(5, TimeUnit.SECONDS);
            await(() -> alice.text().contains("from-carol"), "Alice is still in the room: " + alice.text());
            aliceSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        }
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @Test
    public void withoutAuthenticationARoomFrameIsTakenForTheMemberItNames() throws Exception {
        try (var server = new TrackingIdServer(false, "org.atmosphere.integrationtests.trackingid",
                List.of(RoomProtocolInterceptor.class))) {
            var id = "client-" + UUID.randomUUID();
            var socket = server.open(PATH, id, null, new Frames());
            server.awaitHolder(id, "nobody");
            socket.sendText(join("client"), true).get(5, TimeUnit.SECONDS);
            await(() -> lobby(server).memberInfo().containsKey(id), "the client joins");

            assertEquals(200, server.post(PATH, id, null, LEAVE));

            assertTrue(lobby(server).memberInfo().isEmpty(), "its own leave over HTTP is taken");
        }
    }
}
