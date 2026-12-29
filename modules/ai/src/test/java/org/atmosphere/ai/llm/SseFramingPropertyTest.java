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
package org.atmosphere.ai.llm;

import org.atmosphere.ai.CollectingSession;
import org.atmosphere.ai.GeneratedInputs;
import org.atmosphere.ai.RetryPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Generative coverage for the shared SSE line parser in
 * {@link AbstractSseLlmClient#runRound}.
 *
 * <p>{@code AbstractSseLlmClientTest} pins specific hand-written malformed
 * frames. These properties instead <em>generate</em> streams: a random
 * interleaving of well-formed {@code data:} events with SSE comments, bare
 * {@code event:} lines, blank lines, empty payloads, and truncated JSON, then
 * assert the two invariants the parser must hold for any such input —</p>
 *
 * <ol>
 *   <li>it never propagates an exception to the caller (a hostile or truncated
 *       provider stream must not blow up the streaming worker), and</li>
 *   <li>it reconstructs the well-formed events <em>exactly</em>: same payloads,
 *       same order, nothing dropped, nothing invented.</li>
 * </ol>
 *
 * <p>The transport is stubbed with a hand-written {@link HttpClient} rather
 * than a mock so a generated stream costs no mocking overhead across the
 * thousand-plus samples these properties draw.</p>
 */
class SseFramingPropertyTest {

    /** Concrete subclass exposing the protected {@code runRound} seam. */
    private static final class TestClient extends AbstractSseLlmClient {
        private TestClient(HttpClient httpClient) {
            super(new SseClientConfig("https://example.test", "test-key", httpClient,
                    Duration.ofSeconds(5), 256, Map.of(), RetryPolicy.NONE));
        }

        @Override
        protected String providerName() {
            return "TestProvider";
        }

        boolean callRunRound(HttpRequest request, org.atmosphere.ai.StreamingSession session,
                             AtomicBoolean cancelled, Consumer<JsonNode> onEvent) {
            return runRound(request, session, cancelled, onEvent);
        }
    }

    /**
     * One generated SSE stream: the raw wire bytes plus the payloads a correct
     * parser must recover from them, in order.
     */
    record GeneratedStream(String wire, List<String> expectedPayloads) {
    }

    /** A single generated line, tagged with the payload it should yield (if any). */
    private record Line(String text, String payloadOrNull) {
    }

    // ── Generators ────────────────────────────────────────────────────────

    private static final String ASCII = IntStream.range(0, 128)
            .mapToObj(Character::toString).collect(Collectors.joining());

    /** JSON object payloads a provider would legitimately send. */
    private static String wellFormedJson(GeneratedInputs inputs) {
        return "{\"" + inputs.string(GeneratedInputs.LETTERS, 1, 6) + "\":\""
                + inputs.string(GeneratedInputs.LETTERS_AND_DIGITS, 0, 12)
                + "\",\"n\":" + inputs.intBetween(-1000, 1000) + "}";
    }

    /**
     * Lines that must produce no event: SSE comments, bare field lines, blank
     * lines, whitespace-only {@code data:} payloads, and truncated JSON (which
     * the parser debug-skips rather than throwing).
     */
    private static Line noiseLine(GeneratedInputs inputs) {
        var text = switch (inputs.oneOf("comment", "field", "empty data", "truncated")) {
            case "comment" -> ": " + inputs.string(ASCII, 0, 20)
                    .replace('\n', ' ').replace('\r', ' ');
            case "field" -> inputs.oneOf("event: ping", "event: message",
                    "id: 42", "retry: 1000", "", "   ");
            case "empty data" -> inputs.oneOf("data:", "data: ", "data:    ");
            default -> {
                var json = wellFormedJson(inputs);
                yield "data: " + json.substring(0, json.length() / 2);
            }
        };
        return new Line(text, null);
    }

    /** A well-formed data line, with random leading/trailing padding to be trimmed. */
    private static Line eventLine(GeneratedInputs inputs) {
        var json = wellFormedJson(inputs);
        var pad = inputs.string(" \t", 0, 3);
        return new Line("data: " + pad + json + pad, json);
    }

    private static GeneratedStream sseStream(GeneratedInputs inputs) {
        var lines = inputs.list(40,
                () -> inputs.bool() ? eventLine(inputs) : noiseLine(inputs));
        return new GeneratedStream(
                lines.stream().map(Line::text).collect(Collectors.joining("\n")),
                lines.stream().map(Line::payloadOrNull)
                        .filter(java.util.Objects::nonNull).toList());
    }

    // ── Properties ────────────────────────────────────────────────────────

    /**
     * For any interleaving of well-formed events and noise, the parser recovers
     * exactly the well-formed payloads, in order, and reports the round as
     * completed. Nothing is dropped, nothing is invented, nothing throws.
     */
    @Test
    void recoversExactlyTheWellFormedEventsInOrder() {
        GeneratedInputs.forAll(500, inputs -> {
            var stream = inputs.draw(() -> sseStream(inputs));
            var seen = new ArrayList<String>();
            var session = new CollectingSession();

            var completed = new TestClient(stubbing(200, stream.wire()))
                    .callRunRound(request(), session, new AtomicBoolean(false),
                            node -> seen.add(node.toString()));

            assertTrue(completed, "reading a 2xx stream to end-of-input must report completion");
            assertFalse(session.failed(), "a well-framed 2xx stream must not surface an error");

            // Compare on parsed shape, not raw text: the parser hands back a
            // JsonNode, whose toString() normalises key order and spacing.
            var expected = stream.expectedPayloads().stream()
                    .map(SseFramingPropertyTest::normalise).toList();
            assertEquals(expected, seen);
        });
    }

    /**
     * Chunk boundaries are a transport concern the line parser must be immune
     * to: the same bytes split at arbitrary points — including mid-JSON and
     * mid-line — must yield the identical event sequence, because the parser
     * reads lines, not chunks.
     */
    @Test
    void isInsensitiveToChunkBoundaries() {
        GeneratedInputs.forAll(300, inputs -> {
            var stream = inputs.draw(() -> sseStream(inputs));
            var drip = inputs.draw(inputs::bool);
            var bytes = stream.wire().getBytes(StandardCharsets.UTF_8);
            // A ByteArrayInputStream already hands the reader arbitrary slices via
            // its read(byte[],int,int); force a pathological one-byte-at-a-time
            // drip half the time so the BufferedReader must re-assemble every line.
            InputStream body = drip
                    ? new DrippingInputStream(bytes)
                    : new ByteArrayInputStream(bytes);

            var seen = new ArrayList<String>();
            var session = new CollectingSession();
            var completed = new TestClient(stubbing(200, body))
                    .callRunRound(request(), session, new AtomicBoolean(false),
                            node -> seen.add(node.toString()));

            assertTrue(completed);
            assertFalse(session.failed());
            assertEquals(stream.expectedPayloads().stream()
                    .map(SseFramingPropertyTest::normalise).toList(), seen);
        });
    }

    /**
     * A stream truncated at an arbitrary byte offset — the shape a provider
     * connection reset produces — must still not throw, and must emit only a
     * prefix of the events the untruncated stream would have produced. A parser
     * that emitted a partial or invented event here would corrupt the reply.
     */
    @Test
    void truncationYieldsAPrefixAndNeverThrows() {
        GeneratedInputs.forAll(300, inputs -> {
            var stream = inputs.draw(() -> sseStream(inputs));
            var cutPercent = inputs.draw(() -> inputs.intBetween(0, 100));
            var full = stream.wire();
            var cut = full.substring(0, full.length() * cutPercent / 100);

            var seen = new ArrayList<String>();
            var session = new CollectingSession();
            // No exception may escape, whatever the cut lands mid-way through.
            new TestClient(stubbing(200, cut)).callRunRound(
                    request(), session, new AtomicBoolean(false),
                    node -> seen.add(node.toString()));

            var expected = stream.expectedPayloads().stream()
                    .map(SseFramingPropertyTest::normalise).toList();
            assertTrue(seen.size() <= expected.size(),
                    "truncation cannot produce MORE events than the full stream");
            assertEquals(expected.subList(0, seen.size()), seen,
                    "the events seen must be an exact prefix of the full stream's events");
        });
    }

    /**
     * A non-2xx response must surface exactly one error and dispatch zero
     * events, whatever the body looks like — including a body that is itself a
     * valid SSE stream, which a parser that read the body before checking the
     * status would happily emit.
     */
    @Test
    void nonSuccessStatusEmitsOneErrorAndNoEvents() {
        GeneratedInputs.forAll(200, inputs -> {
            var stream = inputs.draw(() -> sseStream(inputs));
            // Non-retryable so RetryPolicy.NONE cannot mask the assertion.
            var status = inputs.draw(() -> inputs.oneOf(400, 401, 403, 404, 409, 422));
            var seen = new ArrayList<String>();
            var session = new CollectingSession();

            var completed = new TestClient(stubbing(status, stream.wire()))
                    .callRunRound(request(), session, new AtomicBoolean(false),
                            node -> seen.add(node.toString()));

            assertFalse(completed, "a non-2xx round must not report completion");
            // NOTE: CollectingSession records the failure but does not override
            // StreamingSession.hasErrored(), which therefore still reports false.
            // failed()/failure() are this class's truthful predicates, so assert
            // on those rather than on the un-overridden interface default.
            assertTrue(session.failed(), "a non-2xx round must surface an error");
            assertNotNull(session.failure(), "the surfaced error must carry a cause");
            assertTrue(seen.isEmpty(),
                    "no event may be dispatched from a non-2xx body, even a well-framed one");
        });
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private static final tools.jackson.databind.ObjectMapper NORMALISER =
            tools.jackson.databind.json.JsonMapper.builder().build();

    /** Re-render through Jackson so key order / spacing match the parser's output. */
    private static String normalise(String json) {
        return NORMALISER.readTree(json).toString();
    }

    private static HttpRequest request() {
        return HttpRequest.newBuilder()
                .uri(URI.create("https://example.test/v1/messages")).GET().build();
    }

    private static HttpClient stubbing(int status, String body) {
        return stubbing(status, new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Hand-written {@link HttpClient} returning one canned response. Avoids
     * per-sample Mockito stubbing, which dominates runtime at 500 tries.
     */
    private static HttpClient stubbing(int status, InputStream body) {
        return new StubHttpClient(status, body);
    }

    /** Feeds the reader one byte per read() so every line must be re-assembled. */
    private static final class DrippingInputStream extends InputStream {
        private final byte[] data;
        private int pos;

        private DrippingInputStream(byte[] data) {
            this.data = data.clone();
        }

        @Override
        public int read() {
            return pos < data.length ? data[pos++] & 0xFF : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (pos >= data.length) {
                return -1;
            }
            b[off] = data[pos++];
            return 1;
        }
    }

    /** Minimal {@link HttpClient} that answers every send with one response. */
    private static final class StubHttpClient extends HttpClient {
        private final int status;
        private final InputStream body;

        private StubHttpClient(int status, InputStream body) {
            this.status = status;
            this.body = body;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(HttpRequest request,
                                        HttpResponse.BodyHandler<T> handler) {
            return (HttpResponse<T>) new StubResponse(status, body, request);
        }

        @Override
        public <T> java.util.concurrent.CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            return java.util.concurrent.CompletableFuture.completedFuture(send(request, handler));
        }

        @Override
        public <T> java.util.concurrent.CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, HttpResponse.BodyHandler<T> handler,
                HttpResponse.PushPromiseHandler<T> pushHandler) {
            return sendAsync(request, handler);
        }

        @Override
        public Optional<java.net.CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<java.net.ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public javax.net.ssl.SSLContext sslContext() {
            try {
                return javax.net.ssl.SSLContext.getDefault();
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public javax.net.ssl.SSLParameters sslParameters() {
            return new javax.net.ssl.SSLParameters();
        }

        @Override
        public Optional<java.net.Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<java.util.concurrent.Executor> executor() {
            return Optional.empty();
        }
    }

    /** Minimal {@link HttpResponse} carrying the canned status and body. */
    private record StubResponse(int status, InputStream body, HttpRequest request)
            implements HttpResponse<InputStream> {

        @Override
        public int statusCode() {
            return status;
        }

        @Override
        public HttpRequest request() {
            return request;
        }

        @Override
        public Optional<HttpResponse<InputStream>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Map.of(), (a, b) -> true);
        }

        @Override
        public InputStream body() {
            return body;
        }

        @Override
        public Optional<javax.net.ssl.SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return request.uri();
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
