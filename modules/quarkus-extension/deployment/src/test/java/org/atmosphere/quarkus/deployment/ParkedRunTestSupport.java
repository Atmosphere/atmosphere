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

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanQuestion;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.config.service.AtmosphereInterceptorService;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.AtmosphereInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.fail;

/** The endpoint, interceptor and WebSocket client of the parked-run Quarkus tests. */
final class ParkedRunTestSupport {

    static final Pattern REQUEST_ID = Pattern.compile("hin_[0-9a-f]{24}");
    static final Pattern RUN_ID = Pattern.compile(
            "\"key\"\\s*:\\s*\"X-Atmosphere-Run-Id\"\\s*,\\s*\"value\"\\s*:\\s*\"([^\"]+)\"");

    private ParkedRunTestSupport() {
    }

    /** The durable runs of the application the extension's servlet created. */
    static DurableRuns durableRuns() {
        var framework = LazyAtmosphereConfigurator.getFramework();
        if (framework == null) {
            return fail("the Atmosphere framework is not up");
        }
        return DurableRuns.of(framework.getAtmosphereConfig());
    }

    static void awaitThat(BooleanSupplier condition, Supplier<String> what) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        fail("timed out waiting: " + what.get());
    }

    /**
     * A turn of {@value #TURN_MILLIS} ms that asks a question for a minute,
     * longer than the turn, then sends how it ended and completes.
     */
    @AiEndpoint(path = AskingEndpoint.PATH, timeout = AskingEndpoint.TURN_MILLIS)
    @AgentScope(unrestricted = true, justification = "Test fixture: asks one question for any prompt.")
    public static class AskingEndpoint {

        static final String PATH = "/atmosphere/park-quarkus";
        static final long TURN_MILLIS = 4_000L;
        static final AtomicInteger PROMPTS = new AtomicInteger();
        static final List<HumanAnswer<String>> OUTCOMES = new CopyOnWriteArrayList<>();

        @Prompt
        public void onPrompt(String message, StreamingSession session, HumanDesk desk) {
            PROMPTS.incrementAndGet();
            session.send("asked ");
            var answer = desk.ask(HumanQuestion.of("confirm", "Ship " + message + "?", String.class)
                    .timeout(Duration.ofMinutes(1)));
            OUTCOMES.add(answer);
            var said = switch (answer) {
                case HumanAnswer.Given<String> given -> "given " + given.answer();
                case HumanAnswer.Expired<String> expired -> "expired";
                case HumanAnswer.Declined<String> declined -> "declined";
                case HumanAnswer.Withdrawn<String> withdrawn -> "withdrawn";
            };
            session.send("ended " + said);
            session.complete();
        }
    }

    /**
     * Copies the {@code userId} query parameter into {@code ai.userId}: an
     * anonymous run never parks.
     */
    @AtmosphereInterceptorService
    public static class UserFromQuery extends AtmosphereInterceptorAdapter {

        @Override
        public Action inspect(AtmosphereResource resource) {
            var request = resource.getRequest();
            if (request != null && request.getAttribute("ai.userId") == null) {
                var userId = request.getParameter("userId");
                if (userId != null && !userId.isBlank()) {
                    request.setAttribute("ai.userId", userId);
                }
            }
            return Action.CONTINUE;
        }
    }

    /** A WebSocket to {@link AskingEndpoint} as {@code userId}, keeping every text frame it receives. */
    static final class Client implements AutoCloseable {

        final List<String> frames = new CopyOnWriteArrayList<>();
        private final HttpClient http = HttpClient.newHttpClient();
        private WebSocket socket;

        static Client open(URL endpoint, String userId) throws Exception {
            var client = new Client();
            var uri = URI.create(endpoint.toString().replaceFirst("^http", "ws")
                    + "?X-Atmosphere-Transport=websocket&X-Atmosphere-tracking-id=0&userId=" + userId);
            client.socket = client.http.newWebSocketBuilder().buildAsync(uri, new WebSocket.Listener() {
                private final StringBuilder partial = new StringBuilder();

                @Override
                public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                    partial.append(data);
                    if (last) {
                        client.frames.add(partial.toString());
                        partial.setLength(0);
                    }
                    webSocket.request(1);
                    return null;
                }
            }).get(10, TimeUnit.SECONDS);
            return client;
        }

        void send(String text) throws Exception {
            socket.sendText(text, true).get(10, TimeUnit.SECONDS);
        }

        boolean saw(Predicate<String> match) {
            return frames.stream().anyMatch(match);
        }

        void await(Predicate<String> match, String what) throws InterruptedException {
            awaitThat(() -> saw(match), () -> what + " in " + frames);
        }

        /** The first group of {@code pattern} (or its whole match) in a frame received. */
        String await(Pattern pattern, String what) throws InterruptedException {
            var found = new String[1];
            awaitThat(() -> {
                for (var frame : frames) {
                    var matcher = pattern.matcher(frame);
                    if (matcher.find()) {
                        found[0] = matcher.groupCount() > 0 ? matcher.group(1) : matcher.group();
                        return true;
                    }
                }
                return false;
            }, () -> what + " in " + frames);
            return found[0];
        }

        @Override
        public void close() {
            socket.abort();
            http.close();
        }
    }
}
