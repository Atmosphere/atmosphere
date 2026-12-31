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
package org.atmosphere.wasync.transport;

import org.atmosphere.wasync.Client;
import org.atmosphere.wasync.Request;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the gRPC transport puts on the wire. */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class GrpcTransportWireTest {

    private static final int TLS_HANDSHAKE = 0x16;

    @Test
    void aSecureAddressIsReachedOverTls() throws Exception {
        for (var scheme : new String[]{"https", "wss", "grpcs", "HTTPS"}) {
            var sent = firstBytes(scheme);
            assertTrue(sent.length > 0, scheme + " connects");
            assertEquals(TLS_HANDSHAKE, sent[0], scheme + " starts with a TLS handshake");
            assertFalse(new String(sent, StandardCharsets.ISO_8859_1).contains("secret-token"), scheme);
        }
    }

    @Test
    void anotherAddressIsReachedWithoutTls() throws Exception {
        assertTrue(new String(firstBytes("http"), StandardCharsets.ISO_8859_1).startsWith("PRI * HTTP/2.0"));
    }

    @Test
    void aHeaderGrpcCannotCarryDoesNotPreventTheConnection() throws Exception {
        assertTrue(firstBytes("http", "x~y", "value").length > 0, "an invalid name");
        assertTrue(firstBytes("http", "X-Name", "\u00e9t\u00e9").length > 0, "a value that is not ASCII");
        assertTrue(firstBytes("http", "Transfer-Encoding", "chunked").length > 0, "a header of HTTP/1.1");
    }

    private static byte[] firstBytes(String scheme, String... header) throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(10_000);
            var request = Client.newClient().newRequestBuilder()
                    .uri(scheme + "://localhost:" + server.getLocalPort() + "/chat")
                    .transport(Request.TRANSPORT.GRPC)
                    .header("X-Atmosphere-Auth", "secret-token");
            if (header.length > 0) {
                request.header(header[0], header[1]);
            }
            var built = request.build();
            var transport = new GrpcTransport(Client.newClient().newOptionsBuilder().build());
            transport.connect(java.net.URI.create(built.uri()), built);
            try (var socket = server.accept()) {
                return read(socket);
            } finally {
                transport.close();
            }
        }
    }

    /** What the client sends before it needs an answer. */
    private static byte[] read(java.net.Socket socket) throws IOException {
        socket.setSoTimeout(500);
        var received = new java.io.ByteArrayOutputStream();
        var buffer = new byte[8192];
        try {
            for (int n = socket.getInputStream().read(buffer); n > 0; n = socket.getInputStream().read(buffer)) {
                received.write(buffer, 0, n);
            }
        } catch (SocketTimeoutException e) {
            assertTrue(received.size() > 0, "the client sent nothing");
        }
        return received.toByteArray();
    }
}
