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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.atmosphere.integrationtests.trackingid.TrackingIdServer.PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Jetty throws when it is asked for a parameter of a query string, or of a
 * form, it cannot decode, which is where {@code AuthInterceptor} looks for a token last. Sent
 * over a plain socket: HTTP clients refuse to write such a request.
 */
@Tag("core")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class UndecodableRequestTest {

    private static final String TEXT = "Content-Type: text/plain\r\n";

    private TrackingIdServer server;

    @BeforeAll
    public void setUp() throws Exception {
        server = new TrackingIdServer(true, "org.atmosphere.integrationtests.ai.isolation", List.of());
    }

    @AfterAll
    public void tearDown() {
        server.close();
    }

    private int status(String method, String query, String headers, String body) throws IOException {
        try (var socket = new Socket("localhost", URI.create(server.server.getBaseUrl()).getPort())) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write((method + " " + PATH + "?" + query + " HTTP/1.1\r\nHost: localhost\r\n"
                    + "Connection: close\r\n" + headers
                    + "Content-Length: " + body.length() + "\r\n\r\n" + body).getBytes(StandardCharsets.US_ASCII));
            var line = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
                    .readLine();
            return Integer.parseInt(line.split(" ")[1]);
        }
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @ParameterizedTest
    @CsvSource({"a=%zz", "a=%ff%fe", "X-Atmosphere-Auth=%zz", "X-Atmosphere-Transport=long-polling&a=%zz"})
    public void aRequestWithoutATokenIsRejected(String query) throws Exception {
        var alice = new TrackingIdServer.Frames();
        var id = "alice-" + UUID.randomUUID();
        server.open(PATH, id, "alice", alice);
        server.awaitHolder(id, "alice");

        assertEquals(401, status("GET", query, "", ""));
        assertEquals(401, status("POST", query, TEXT, "from-nobody"));
        assertEquals(200, status("POST", query, TEXT + "X-Atmosphere-Auth: token-alice\r\n", "from-alice"),
                "a token in the header does not need the query string");

        TrackingIdServer.await(() -> alice.text().contains("from-alice"), "Alice must be sent her own message");
        assertFalse(alice.text().contains("from-nobody"), "what a rejected request carries is not broadcast");
    }

    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @ParameterizedTest
    @ValueSource(strings = {"application/x-www-form-urlencoded", "application/x-www-form-urlencoded; charset=nowhere"})
    public void aFormWithoutATokenIsRejected(String contentType) throws Exception {
        assertEquals(401, status("POST", "a=b", "Content-Type: " + contentType + "\r\n", "a=%zz&b=%ff%fe"));
    }
}
