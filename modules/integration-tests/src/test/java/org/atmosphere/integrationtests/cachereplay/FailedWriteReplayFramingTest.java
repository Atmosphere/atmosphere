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
package org.atmosphere.integrationtests.cachereplay;

import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A message whose asynchronous WebSocket send failed as the connection was lost
 * is replayed from the cache with one length prefix, as it was first sent, when
 * the client reconnects under its tracking id to a real container.
 */
@Tag("core")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FailedWriteReplayFramingTest {

    private static final int DROPS = 10;
    private static final Pattern FRAMED = Pattern.compile("(\\d+)\\|(frame-\\d+-\\d+|last-\\d+)");

    private EmbeddedAtmosphereServer server;

    @BeforeAll
    void setUp() throws Exception {
        server = new EmbeddedAtmosphereServer()
                .withAnnotationPackage("org.atmosphere.integrationtests.cachereplay");
        server.start();
    }

    @AfterAll
    void tearDown() throws Exception {
        server.close();
    }

    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    @Test
    void aMessageLostWithItsConnectionIsReplayedWithOneLengthPrefix() throws Exception {
        var replayed = 0;
        for (var drop = 0; drop < DROPS; drop++) {
            var member = UUID.randomUUID().toString();
            Thread stream;
            try (var socket = connect(member)) {
                var in = new DataInputStream(socket.getInputStream());
                var round = drop;
                var room = CacheReplayHandler.room;
                stream = Thread.ofVirtual().start(() -> {
                    for (var i = 0; i < 400; i++) {
                        room.broadcast("frame-" + round + "-" + i);
                    }
                });
                readUntil(in, "frame-" + drop + "-20");
                // Reset the connection: no close frame, as a network loss.
                socket.setSoLinger(true, 0);
            }
            stream.join();
            Thread.sleep(50);

            try (var socket = connect(member)) {
                CacheReplayHandler.room.broadcast("last-" + drop);
                var messages = readUntil(new DataInputStream(socket.getInputStream()), "last-" + drop);
                for (var message : messages) {
                    var framed = FRAMED.matcher(message);
                    assertTrue(framed.matches(), "drop " + drop + ": one length prefix, then the message: " + message);
                    assertEquals(framed.group(2).length(), Integer.parseInt(framed.group(1)), message);
                }
                replayed += messages.size() - 1;
            }
        }
        assertTrue(replayed > 0, "the cache must replay messages for the check to mean anything");
    }

    private Socket connect(String member) throws IOException, InterruptedException {
        var socket = new Socket("localhost", server.getPort());
        socket.setSoTimeout(10_000);
        var key = Base64.getEncoder().encodeToString(member.substring(0, 16).getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().write(("GET /cache-replay?X-Atmosphere-tracking-id=" + member
                + "&X-Atmosphere-Transport=websocket&X-Atmosphere-Framework=5.0.0"
                + "&X-Atmosphere-TrackMessageSize=true HTTP/1.1\r\n"
                + "Host: localhost\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        var head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            var b = socket.getInputStream().read();
            if (b < 0) {
                throw new IOException("closed during the handshake: " + head);
            }
            head.append((char) b);
        }
        assertTrue(head.toString().startsWith("HTTP/1.1 101"), head.toString());
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (CacheReplayHandler.room == null || CacheReplayHandler.room.getAtmosphereResources().stream()
                .noneMatch(r -> member.equals(r.uuid()))) {
            assertTrue(System.nanoTime() < deadline, "the member must join the room");
            Thread.sleep(5);
        }
        return socket;
    }

    /** The text messages up to and including the one that ends with {@code last}. */
    private static List<String> readUntil(DataInputStream in, String last) throws IOException {
        var messages = new ArrayList<String>();
        while (true) {
            var opcode = in.readUnsignedByte() & 0x0F;
            var length = in.readUnsignedByte() & 0x7F;
            if (length == 126) {
                length = in.readUnsignedShort();
            }
            var payload = in.readNBytes(length);
            var text = new String(payload, StandardCharsets.UTF_8);
            if (opcode == 1 && !text.isBlank()) {
                messages.add(text);
                if (text.endsWith(last)) {
                    return messages;
                }
            }
        }
    }
}
