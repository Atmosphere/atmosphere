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
import io.vertx.core.buffer.Buffer;
import io.vertx.ext.web.Router;
import jakarta.enterprise.event.Observes;
import org.atmosphere.config.service.AtmosphereHandlerService;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An upgrade pipelined behind an answer its client has not read yet, with
 * {@code quarkus.atmosphere.container=servlet}. It is negotiated at once and its
 * endpoint is created when the client reads, or when it is gone. Each connection
 * must answer from its own handshake whatever was negotiated on the same event
 * loop meanwhile, and the ones after it must open.
 */
abstract class PendingHandshakeTests {

    /** More than the sockets buffer. */
    private static final int LARGE = 16 * 1024 * 1024;

    static QuarkusExtensionTest application(Class<?> test) {
        return new QuarkusExtensionTest()
                .setForcedDependencies(List.of(
                        // The WebSocket server, as an application on this container declares it.
                        new ArtifactDependency("io.quarkus", "quarkus-websockets-deployment", null, "jar",
                                System.getProperty("quarkus.version", "3.39.5")),
                        new ArtifactDependency("io.quarkus", "quarkus-elytron-security-properties-file-deployment",
                                null, "jar", System.getProperty("quarkus.version", "3.39.5"))))
                .withApplicationRoot(jar -> jar.addClasses(
                        test, PendingHandshakeTests.class, Who.class, Routes.class))
                .overrideConfigKey("quarkus.atmosphere.packages", "org.atmosphere.quarkus.deployment")
                .overrideConfigKey("quarkus.http.test-port", "0")
                // One event loop, where all the handshakes meet.
                .overrideConfigKey("quarkus.vertx.event-loops-pool-size", "1")
                .overrideConfigKey("quarkus.http.io-threads", "1")
                .overrideConfigKey("quarkus.http.auth.basic", "true")
                .overrideConfigKey("quarkus.security.users.embedded.enabled", "true")
                .overrideConfigKey("quarkus.security.users.embedded.plain-text", "true")
                .overrideConfigKey("quarkus.security.users.embedded.users.alice", "secret")
                .overrideConfigKey("quarkus.security.users.embedded.roles.alice", "user")
                .overrideConfigKey("quarkus.security.users.embedded.users.bob", "secret")
                .overrideConfigKey("quarkus.security.users.embedded.roles.bob", "user");
    }

    /** Answers a WebSocket message with the caller and a header of its connection's request. */
    @AtmosphereHandlerService(path = "/atmosphere/who")
    public static class Who implements AtmosphereHandler {
        static final LinkedBlockingQueue<String> OPENED = new LinkedBlockingQueue<>();

        @Override
        public void onRequest(AtmosphereResource r) throws IOException {
            var request = r.getRequest();
            if ("GET".equals(request.getMethod())) {
                OPENED.add(String.valueOf(request.getHeader("X-Sent-By")));
                return;
            }
            var caller = request.getUserPrincipal();
            r.getResponse().write("caller=" + (caller == null ? null : caller.getName())
                    + " sent=" + request.getHeader("X-Sent-By") + ";");
        }

        @Override
        public void onStateChange(AtmosphereResourceEvent event) {
        }

        @Override
        public void destroy() {
        }
    }

    public static class Routes {
        /** Who sent the upgrades whose answer is on its way: they are negotiated. */
        static final LinkedBlockingQueue<String> NEGOTIATED = new LinkedBlockingQueue<>();

        void route(@Observes Router router) {
            router.get("/atmosphere/who").order(Integer.MIN_VALUE).handler(rc -> {
                rc.addHeadersEndHandler(v -> NEGOTIATED.add(rc.request().getHeader("X-Sent-By")));
                rc.next();
            });
            router.get("/large").handler(rc -> rc.response().end(Buffer.buffer(new byte[LARGE])));
        }
    }

    @TestHTTPResource("/atmosphere/who")
    URL whoUrl;

    @BeforeEach
    public void forget() {
        Who.OPENED.clear();
        Routes.NEGOTIATED.clear();
    }

    @Test
    public void connectionsLeftPendingAnswerFromTheirOwnHandshakes() throws Exception {
        try (var alice = connect("alice", true); var bob = connect("bob", true)) {
            assertNull(Who.OPENED.poll(), "both upgrades must be pending");
            assertServed("bob");

            alice.readLargeAnswer();
            alice.assertAnswersItsCaller();
            assertServed("bob");

            bob.readLargeAnswer();
            bob.assertAnswersItsCaller();
            assertServed("alice");
        }
    }

    @Test
    public void aConnectionLostWhilePendingLeavesNothingToTheNextOnes() throws Exception {
        for (var i = 0; i < 3; i++) {
            var alice = connect("alice", true);
            assertNull(Who.OPENED.poll(), "the upgrade must be pending");
            // Reset: what the server still had to write is lost.
            alice.socket.setSoLinger(true, 0);
            alice.close();
            assertServed("bob");
            assertServed("alice");
        }
    }

    private void assertServed(String user) throws Exception {
        try (var connection = connect(user, false)) {
            connection.assertAnswersItsCaller();
            assertEquals(user, Who.OPENED.poll(10, TimeUnit.SECONDS));
        }
    }

    /** Send an upgrade, behind a large answer left unread when {@code pending}, and wait for its negotiation. */
    private Connection connect(String user, boolean pending) throws Exception {
        var socket = new Socket();
        socket.setReceiveBufferSize(4096);
        socket.connect(new InetSocketAddress(whoUrl.getHost(), whoUrl.getPort()));
        socket.setSoTimeout(20_000);
        var host = "Host: " + whoUrl.getHost() + ":" + whoUrl.getPort() + "\r\n";
        var credentials = Base64.getEncoder().encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().write(((pending ? "GET /large HTTP/1.1\r\n" + host + "\r\n" : "")
                + "GET " + whoUrl.getPath() + " HTTP/1.1\r\n" + host
                + "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nX-Sent-By: " + user + "\r\n"
                + "Authorization: Basic " + credentials + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        assertEquals(user, Routes.NEGOTIATED.poll(10, TimeUnit.SECONDS), "the upgrade was not negotiated");
        var connection = new Connection(user, socket,
                new DataInputStream(new BufferedInputStream(socket.getInputStream())));
        if (!pending) {
            connection.readHead("101");
        }
        return connection;
    }

    private record Connection(String user, Socket socket, DataInputStream in) implements AutoCloseable {

        void readLargeAnswer() throws Exception {
            readHead("200");
            in.skipNBytes(LARGE);
            readHead("101");
            assertEquals(user, Who.OPENED.poll(10, TimeUnit.SECONDS), "whose connection opened");
        }

        void readHead(String status) throws IOException {
            var head = new StringBuilder();
            while (head.indexOf("\r\n\r\n") < 0) {
                head.append((char) in.readUnsignedByte());
            }
            assertTrue(head.toString().startsWith("HTTP/1.1 " + status), head.toString());
        }

        void assertAnswersItsCaller() throws IOException {
            // A text frame of one byte, masked with zeros.
            socket.getOutputStream().write(new byte[] {(byte) 0x81, (byte) 0x81, 0, 0, 0, 0, 'x'});
            var received = new ByteArrayOutputStream();
            while (!received.toString(StandardCharsets.UTF_8).contains(";")) {
                var opcode = in.readUnsignedByte() & 0x0f;
                var length = in.readUnsignedByte();
                assertTrue(opcode != 8, "the server closed the connection of " + user);
                received.write(in.readNBytes(length == 126 ? in.readUnsignedShort() : length));
            }
            var answer = received.toString(StandardCharsets.UTF_8);
            assertTrue(answer.contains("caller=" + user + " sent=" + user + ";"), user + " was answered " + answer);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
