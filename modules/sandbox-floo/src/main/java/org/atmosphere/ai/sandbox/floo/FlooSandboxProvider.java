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
package org.atmosphere.ai.sandbox.floo;

import org.atmosphere.ai.sandbox.IsolationTier;
import org.atmosphere.ai.sandbox.Sandbox;
import org.atmosphere.ai.sandbox.SandboxExec;
import org.atmosphere.ai.sandbox.SandboxLimits;
import org.atmosphere.ai.sandbox.SandboxProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link SandboxProvider} backed by Floo hosted sandboxes
 * (https://getfloo.com). Floo runs isolated code-execution sandboxes
 * through its API: a sandbox's files live in a workspace and a micro-VM
 * attaches only while a command runs.
 *
 * <p>Modeled on the in-tree {@code DockerSandboxProvider} /
 * {@code InProcessSandboxProvider} pair in {@code atmosphere-sandbox}:
 * same SPI, same fail-hard availability semantics (Correctness
 * Invariant #5 — Runtime Truth), same argv-form {@code exec}. Unlike
 * the in-tree backends this provider ships in its own module, per the
 * {@code atmosphere-sandbox} README's third-party backend rule, and it
 * talks to the Floo API with the JDK {@link HttpClient} only — no
 * third-party SDK dependency.</p>
 *
 * <p>Configuration, following the pattern of the other providers'
 * system-property / environment-variable pairs:</p>
 * <ul>
 *   <li>API key: system property {@value #API_KEY_PROPERTY} or the
 *       {@code FLOO_KEY} environment variable. {@link #isAvailable()}
 *       returns {@code false} when no key is configured.</li>
 *   <li>API base URL: system property {@value #BASE_URL_PROPERTY} or
 *       the {@code FLOO_SANDBOX_URL} environment variable; defaults to
 *       {@value #DEFAULT_BASE_URL}.</li>
 * </ul>
 *
 * <p>The {@code image} argument of {@link #create} is the Floo sandbox
 * image reference (for example {@code "debian-slim"}); a {@code null}
 * or blank image lets the service pick its default. {@code expose},
 * {@code snapshot}, and {@code hibernate} keep the {@link Sandbox}
 * interface defaults (unsupported) in this first version.</p>
 */
public final class FlooSandboxProvider implements SandboxProvider {

    /** System property holding the Floo API key. */
    public static final String API_KEY_PROPERTY = "atmosphere.sandbox.floo.api-key";

    /** System property holding the Floo sandbox API base URL. */
    public static final String BASE_URL_PROPERTY = "atmosphere.sandbox.floo.base-url";

    /** Default Floo API base URL. */
    public static final String DEFAULT_BASE_URL = "https://api.getfloo.com";

    private static final Logger logger = LoggerFactory.getLogger(FlooSandboxProvider.class);

    private final HttpClient http = HttpClient.newHttpClient();

    @Override
    public String name() {
        return "floo";
    }

    @Override
    public IsolationTier tier() {
        return IsolationTier.REMOTE;
    }

    @Override
    public boolean isAvailable() {
        return apiKey() != null && !apiKey().isBlank();
    }

    @Override
    public Sandbox create(String image, SandboxLimits limits, Map<String, String> metadata) {
        if (!isAvailable()) {
            throw new IllegalStateException(
                    "Floo sandbox backend is unavailable: set the FLOO_KEY environment variable "
                            + "(or -D" + API_KEY_PROPERTY + ") to a Floo API key");
        }
        var effective = limits == null ? SandboxLimits.DEFAULT : limits;
        var body = new StringBuilder("{");
        if (image != null && !image.isBlank()) {
            body.append("\"image\":").append(jsonString(image)).append(',');
        }
        body.append("\"cpu\":").append(effective.cpuFraction())
                .append(",\"memory_bytes\":").append(effective.memoryBytes())
                .append(",\"timeout_seconds\":").append(effective.wallTime().toSeconds())
                .append(",\"network\":").append(effective.networkPolicy().hasEgress())
                .append(",\"metadata\":").append(jsonObject(metadata))
                .append('}');
        var response = send(request("/sandboxes")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build());
        var id = jsonField(response, "id");
        if (id == null || id.isBlank()) {
            throw new IllegalStateException("Floo sandbox create returned no sandbox id");
        }
        logger.debug("created Floo sandbox {}", id);
        return new FlooSandbox(id, effective,
                metadata == null ? Map.of() : Map.copyOf(metadata));
    }

    private String apiKey() {
        var sys = System.getProperty(API_KEY_PROPERTY);
        return sys != null ? sys : System.getenv("FLOO_KEY");
    }

    private String baseUrl() {
        var sys = System.getProperty(BASE_URL_PROPERTY);
        var url = sys != null ? sys : System.getenv("FLOO_SANDBOX_URL");
        return url == null || url.isBlank() ? DEFAULT_BASE_URL : url.replaceAll("/+$", "");
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Authorization", "Bearer " + apiKey())
                .header("Content-Type", "application/json");
    }

    private String send(HttpRequest request) {
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("Floo sandbox API returned HTTP "
                        + response.statusCode() + ": " + response.body());
            }
            return response.body();
        } catch (IOException e) {
            throw new IllegalStateException("Floo sandbox API call failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted calling the Floo sandbox API", e);
        }
    }

    // Minimal JSON helpers: the request/response shapes used here are
    // flat, and this module deliberately carries no JSON library
    // dependency (same stance as atmosphere-checkpoint-postgres pinning
    // no driver). String values are escaped on write and unescaped for
    // the flat string fields read back.

    static String jsonString(String value) {
        var out = new StringBuilder("\"");
        for (var c : value.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c);
            }
        }
        return out.append('"').toString();
    }

    private static String jsonObject(Map<String, String> map) {
        if (map == null || map.isEmpty()) {
            return "{}";
        }
        var out = new StringBuilder("{");
        map.forEach((k, v) -> {
            if (out.length() > 1) {
                out.append(',');
            }
            out.append(jsonString(k)).append(':').append(jsonString(v == null ? "" : v));
        });
        return out.append('}').toString();
    }

    private static String jsonArray(List<String> values) {
        var out = new StringBuilder("[");
        for (var i = 0; i < values.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(jsonString(values.get(i)));
        }
        return out.append(']').toString();
    }

    /** Extract a flat string field, or {@code null} when absent. */
    static String jsonField(String json, String field) {
        var key = "\"" + field + "\"";
        var at = json.indexOf(key);
        if (at < 0) {
            return null;
        }
        var colon = json.indexOf(':', at + key.length());
        if (colon < 0) {
            return null;
        }
        var i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        if (i >= json.length() || json.charAt(i) != '"') {
            return null;
        }
        var out = new StringBuilder();
        for (var j = i + 1; j < json.length(); j++) {
            var c = json.charAt(j);
            if (c == '\\' && j + 1 < json.length()) {
                var next = json.charAt(++j);
                out.append(switch (next) {
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    case 't' -> '\t';
                    default -> next;
                });
            } else if (c == '"') {
                return out.toString();
            } else {
                out.append(c);
            }
        }
        return null;
    }

    /** Extract a flat integer field, or the fallback when absent. */
    static long jsonLong(String json, String field, long fallback) {
        var key = "\"" + field + "\"";
        var at = json.indexOf(key);
        if (at < 0) {
            return fallback;
        }
        var colon = json.indexOf(':', at + key.length());
        if (colon < 0) {
            return fallback;
        }
        var i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        var start = i;
        if (i < json.length() && json.charAt(i) == '-') {
            i++;
        }
        while (i < json.length() && Character.isDigit(json.charAt(i))) {
            i++;
        }
        try {
            return i > start ? Long.parseLong(json.substring(start, i)) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static boolean jsonBoolean(String json, String field) {
        var key = "\"" + field + "\"";
        var at = json.indexOf(key);
        if (at < 0) {
            return false;
        }
        var colon = json.indexOf(':', at + key.length());
        return colon >= 0 && json.substring(colon + 1).stripLeading().startsWith("true");
    }

    final class FlooSandbox implements Sandbox {

        private final String id;
        private final SandboxLimits limits;
        private final Map<String, String> metadata;
        private final AtomicBoolean closed = new AtomicBoolean();

        FlooSandbox(String id, SandboxLimits limits, Map<String, String> metadata) {
            this.id = Objects.requireNonNull(id);
            this.limits = Objects.requireNonNull(limits);
            this.metadata = metadata;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public SandboxExec exec(List<String> command, Duration timeout) {
            checkOpen();
            var effective = timeout == null ? limits.wallTime() : timeout;
            var body = "{\"command\":" + jsonArray(command)
                    + ",\"timeout_seconds\":" + effective.toSeconds() + "}";
            var start = Instant.now();
            var response = send(request("/sandboxes/" + id + "/exec")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build());
            return new SandboxExec(
                    (int) jsonLong(response, "exit_code", -1),
                    Objects.requireNonNullElse(jsonField(response, "stdout"), ""),
                    Objects.requireNonNullElse(jsonField(response, "stderr"), ""),
                    Duration.between(start, Instant.now()),
                    jsonBoolean(response, "timed_out"));
        }

        @Override
        public void writeFile(Path pathInsideSandbox, String content) {
            checkOpen();
            send(request("/sandboxes/" + id + "/files?path="
                    + URLEncoder.encode(pathInsideSandbox.toString(), StandardCharsets.UTF_8))
                    .PUT(HttpRequest.BodyPublishers.ofString(content))
                    .setHeader("Content-Type", "text/plain")
                    .build());
        }

        @Override
        public String readFile(Path pathInsideSandbox) {
            checkOpen();
            return send(request("/sandboxes/" + id + "/files?path="
                    + URLEncoder.encode(pathInsideSandbox.toString(), StandardCharsets.UTF_8))
                    .GET()
                    .build());
        }

        @Override
        public SandboxLimits limits() {
            return limits;
        }

        @Override
        public Map<String, String> metadata() {
            return metadata;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                send(request("/sandboxes/" + id).DELETE().build());
            } catch (IllegalStateException e) {
                logger.trace("failed to terminate Floo sandbox {}: {}", id, e.getMessage());
            }
        }

        private void checkOpen() {
            if (closed.get()) {
                throw new IllegalStateException("sandbox " + id + " is already closed");
            }
        }
    }
}
