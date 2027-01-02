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
package org.atmosphere.admineventws;

import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.StreamObserver;
import jakarta.servlet.Filter;
import org.atmosphere.admin.AdminEventHandler;
import org.atmosphere.auth.TokenRefresher;
import org.atmosphere.auth.TokenValidator;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterListenerAdapter;
import org.atmosphere.grpc.AtmosphereGrpcServer;
import org.atmosphere.grpc.proto.AtmosphereMessage;
import org.atmosphere.grpc.proto.AtmosphereServiceGrpc;
import org.atmosphere.grpc.proto.MessageType;
import org.atmosphere.interceptor.AuthInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Who a running server sends the admin events to: with
 * {@code atmosphere.admin.http-read-auth-required} on, the callers that may read
 * the HTTP admin API; with it off, everybody.
 */
class AdminEventStreamAccessTest {

    private static final String PATH = "/atmosphere/admin/events";
    private static final String TOKEN = "X-Atmosphere-Auth";
    /** A validator bean that leaves the transport to whatever else guards it. */
    private static final String NO_TRANSPORT_AUTH =
            "spring.autoconfigure.exclude=org.atmosphere.spring.boot.AtmosphereAuthAutoConfiguration";
    private static final String GATE_ON = "atmosphere.admin.http-read-auth-required=true";

    private final HttpClient http = HttpClient.newHttpClient();
    private ConfigurableApplicationContext context;
    private AtmosphereFramework framework;
    /** The connections ever put on the channel. */
    private final AtomicInteger served = new AtomicInteger();

    private void start(String... properties) {
        var all = new ArrayList<>(List.of("--server.port=0", "--atmosphere.packages=org.atmosphere.admineventws"));
        for (var property : properties) {
            all.add("--" + property);
        }
        context = SpringApplication.run(TestApp.class, all.toArray(String[]::new));
        framework = context.getBean(AtmosphereFramework.class);
        framework.getBroadcasterFactory().lookup(AdminEventHandler.CHANNEL, false)
                .addBroadcasterListener(new BroadcasterListenerAdapter() {
                    @Override
                    public void onAddAtmosphereResource(Broadcaster b, AtmosphereResource r) {
                        if (AdminEventHandler.CHANNEL.equals(b.getID())) {
                            served.incrementAndGet();
                        }
                    }
                });
    }

    @AfterEach
    void stop() {
        http.shutdownNow();
        if (context != null) {
            context.close();
        }
    }

    @Test
    void anAnonymousWebSocketIsClosedAndATokenIsServed() throws Exception {
        start(GATE_ON, NO_TRANSPORT_AUTH);
        assertRefused(Map.of(), "");
        assertRefused(Map.of(), "?" + TOKEN + "=wrong");
        assertServed(Map.of(), "?" + TOKEN + "=admin-token");
        assertServed(Map.of(TOKEN, "admin-token"), "");
    }

    /** A validator that throws, or that names nobody, vouches for no token. */
    @Test
    void aTokenTheValidatorCannotAnswerForIsRefused() throws Exception {
        start(GATE_ON, NO_TRANSPORT_AUTH);
        for (var token : List.of("malformed", "nobody")) {
            assertRefused(Map.of(), "?" + TOKEN + "=" + token);
            assertThat(status("sse", Map.of(TOKEN, token))).as(token).isEqualTo(401);
            var read = http.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + port() + "/api/admin/overview"))
                    .header(TOKEN, token).build(), HttpResponse.BodyHandlers.discarding());
            assertThat(read.statusCode()).as("the HTTP read with " + token).isEqualTo(401);
        }
    }

    @Test
    void aSignedInCallerNeedsTheRole() throws Exception {
        start(GATE_ON, NO_TRANSPORT_AUTH, "atmosphere.admin.required-role=operator");
        // In turn, so that what one handshake was granted would reach the next.
        for (var round = 0; round < 3; round++) {
            assertServed(basic("olga"), "");
            assertRefused(basic("bob"), "");
        }
        assertThat(status("sse", basic("bob"))).isEqualTo(403);
        assertThat(status("long-polling", basic("bob"))).isEqualTo(403);
        assertServed(Map.of(), "?" + TOKEN + "=admin-token");
    }

    @Test
    void anAnonymousHttpRequestIsRefusedOnEveryTransport() throws Exception {
        start(GATE_ON, NO_TRANSPORT_AUTH);
        for (var transport : List.of("sse", "streaming", "long-polling")) {
            assertThat(status(transport, Map.of())).as(transport).isEqualTo(401);
        }
        assertNobodyIsSubscribed();

        var stream = http.send(request("sse", Map.of(TOKEN, "admin-token")), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(stream.statusCode()).isEqualTo(200);
        var event = CompletableFuture.supplyAsync(() -> {
            try (var lines = new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
                return lines.lines().filter(line -> line.contains("MessageBroadcast")).findFirst().orElse("none");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        awaitSubscribers(1);
        cause("/app/sse");
        assertThat(event.get(10, TimeUnit.SECONDS)).contains("/app/sse");
        // The server learns that the client left when it writes; the shutdown would wait for it otherwise.
        for (var i = 0; subscribers() > 0 && i < 200; i++) {
            cause("/app/sse");
            Thread.sleep(50);
        }
    }

    /** The framework maps its handlers by itself, apart from the container and Spring MVC. */
    @Test
    void anotherSpellingOfThePathIsNotServedAnonymously() throws Exception {
        start(GATE_ON, NO_TRANSPORT_AUTH);
        for (var path : List.of(PATH + "/", PATH + ";x", PATH + "/;x", "/atmosphere/admin/event%73",
                "/atmosphere/%61dmin/events", "/atmosphere//admin/events",
                "/atmosphere/admin//events", "/atmosphere/ADMIN/EVENTS", "/ATMOSPHERE/admin/events",
                "/atmosphere/x/../admin/events", "/atmosphere/admin/./events")) {
            assertThat(statusOf(path)).as(path).isBetween(400, 499);
        }
        // Spring Framework's own parsing of the path gives up on this one, before Atmosphere sees it.
        assertThat(statusOf("//atmosphere/admin/events")).isGreaterThanOrEqualTo(400);
        assertThat(served).hasValue(0);
        assertNobodyIsSubscribed();
    }

    /** The interceptor of the validator bean refreshes a token the gate would not accept by itself. */
    @Test
    void aTokenTheTransportRefreshedIsServed() throws Exception {
        start(GATE_ON);
        assertServed(Map.of(), "?" + TOKEN + "=expired-token");
        assertRefused(Map.of(), "?" + TOKEN + "=unknown");
    }

    /** The application signs its users in with a validator of the bean's class, for another issuer. */
    @Test
    void aUserOfAnotherValidatorOfTheBeansClassIsRefused() throws Exception {
        start(GATE_ON, NO_TRANSPORT_AUTH, "test.users=true");
        var read = http.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port() + "/api/admin/broadcasters"))
                .header(TOKEN, "user-token").build(), HttpResponse.BodyHandlers.discarding());
        assertThat(read.statusCode()).as("the HTTP read").isEqualTo(401);
        assertRefused(Map.of(), "?" + TOKEN + "=user-token");
        assertThat(status("sse", Map.of(TOKEN, "user-token"))).isEqualTo(401);
    }

    /** A validator bean guards the whole transport unless that is turned off: README, "Who receives it". */
    @Test
    void byDefaultAValidatorBeanAsksForATokenBeforeTheGate() throws Exception {
        start("atmosphere.admin.required-role=operator");
        assertRefused(Map.of(), "");
        assertRefused(basic("olga"), "");
        assertRefused(Map.of(), "?" + TOKEN + "=malformed");
        assertThat(status("sse", Map.of(TOKEN, "malformed"))).isEqualTo(401);
        assertServed(Map.of(), "?" + TOKEN + "=admin-token");
    }

    @Test
    void anAnonymousWebSocketIsServedWhileTheGateIsOff() throws Exception {
        start(NO_TRANSPORT_AUTH, "atmosphere.admin.required-role=operator");
        var broadcasters = http.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port() + "/api/admin/broadcasters")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(broadcasters.body()).as("listed with nobody connected").contains('"' + AdminEventHandler.CHANNEL + '"');
        assertServed(Map.of(), "");
    }

    @Test
    void withoutAValidatorOnlyASignedInCallerIsServed() throws Exception {
        start(GATE_ON, "test.validator=false");
        assertRefused(Map.of(), "?" + TOKEN + "=admin-token");
        assertServed(basic("bob"), "");
    }

    @Test
    void aGrpcClientReachesTheEventsByNoTopic() throws Exception {
        start(NO_TRANSPORT_AUTH);
        var admin = new Client();
        connect(admin, Map.of(), "");
        awaitSubscribers(1);
        var received = new CopyOnWriteArrayList<AtmosphereMessage>();
        try (var server = AtmosphereGrpcServer.builder().framework(framework).port(0).enableReflection(false).build()) {
            server.start();
            var channel = NettyChannelBuilder.forAddress("localhost", server.port()).usePlaintext().build();
            try {
                var requests = AtmosphereServiceGrpc.newStub(channel).stream(new StreamObserver<>() {
                    @Override
                    public void onNext(AtmosphereMessage message) {
                        received.add(message);
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onCompleted() {
                    }
                });
                for (var topic : List.of(AdminEventHandler.CHANNEL, PATH)) {
                    requests.onNext(AtmosphereMessage.newBuilder().setType(MessageType.SUBSCRIBE).setTopic(topic).build());
                    requests.onNext(AtmosphereMessage.newBuilder().setType(MessageType.MESSAGE).setTopic(topic)
                            .setPayload("forged").build());
                }
                await(() -> received.stream().anyMatch(m -> m.getPayload().contains("forged")));
                assertThat(received.stream().filter(m -> m.getTopic().equals(AdminEventHandler.CHANNEL)))
                        .as("naming the channel is refused").hasSize(2)
                        .allMatch(m -> m.getType() == MessageType.ERROR);
                awaitSubscribers(1);

                cause("/app/grpc");
                await(() -> admin.text().contains("/app/grpc"));
                assertThat(admin.text()).doesNotContain("forged");
                assertThat(received).noneMatch(m -> m.getPayload().contains("/app/grpc"));
            } finally {
                channel.shutdownNow();
            }
        }
    }

    private void assertServed(Map<String, String> headers, String query) throws Exception {
        var before = subscribers();
        var client = new Client();
        var socket = connect(client, headers, query);
        awaitSubscribers(before + 1);
        cause("/app/served");
        await(() -> client.text().contains("\"type\":\"MessageBroadcast\",\"broadcasterId\":\"/app/served\""));
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        awaitSubscribers(before);
    }

    private void assertRefused(Map<String, String> headers, String query) throws Exception {
        var before = served.get();
        var client = new Client();
        connect(client, headers, query);
        // Not enough by itself: an idle timeout, as a fixture of the Boot 4 starter sets, closes a served one.
        assertThat(client.closed.get(10, TimeUnit.SECONDS)).isEqualTo(WebSocket.NORMAL_CLOSURE);
        assertThat(served).as("connections served").hasValue(before);
        assertNobodyIsSubscribed();
        cause("/app/refused");
        assertThat(client.text()).doesNotContain("MessageBroadcast");
    }

    /** Has the framework send an event. */
    private void cause(String id) throws Exception {
        framework.getBroadcasterFactory().lookup(id, true).broadcast("hello").get(5, TimeUnit.SECONDS);
    }

    private int subscribers() {
        var channel = framework.getBroadcasterFactory().lookup(AdminEventHandler.CHANNEL, false);
        return channel == null ? 0 : channel.getAtmosphereResources().size();
    }

    private void awaitSubscribers(int count) throws InterruptedException {
        await(() -> subscribers() == count);
    }

    private void assertNobodyIsSubscribed() {
        assertThat(subscribers()).isZero();
        assertThat(framework.getBroadcasterFactory().lookup(PATH, true).getAtmosphereResources()).isEmpty();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("waited too long").isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private WebSocket connect(Client client, Map<String, String> headers, String query) throws Exception {
        var builder = http.newWebSocketBuilder();
        headers.forEach(builder::header);
        return builder.buildAsync(URI.create("ws://localhost:" + port() + PATH + query), client)
                .get(10, TimeUnit.SECONDS);
    }

    private HttpRequest request(String transport, Map<String, String> headers) {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port() + PATH))
                .timeout(Duration.ofSeconds(10)).header("X-Atmosphere-Transport", transport);
        headers.forEach(builder::header);
        return builder.build();
    }

    private int status(String transport, Map<String, String> headers) throws Exception {
        var response = http.send(request(transport, headers), HttpResponse.BodyHandlers.ofInputStream());
        // A stream that is served does not end.
        response.body().close();
        return response.statusCode();
    }

    /** What an anonymous event stream request for {@code path} is answered. */
    private int statusOf(String path) throws Exception {
        var response = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port() + path))
                .timeout(Duration.ofSeconds(10)).header("X-Atmosphere-Transport", "sse").build(),
                HttpResponse.BodyHandlers.ofInputStream());
        response.body().close();
        return response.statusCode();
    }

    private String port() {
        return context.getEnvironment().getProperty("local.server.port");
    }

    private static Map<String, String> basic(String user) {
        return Map.of("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8)));
    }

    private static final class Client implements WebSocket.Listener {
        private final StringBuffer received = new StringBuffer();
        private final CompletableFuture<Integer> closed = new CompletableFuture<>();

        private String text() {
            return received.toString();
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            received.append(data);
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closed.complete(statusCode);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closed.completeExceptionally(error);
        }
    }

    private record Issuer(String accepted) implements TokenValidator {
        @Override
        public Result validate(String token) {
            if (token.equals("malformed")) {
                throw new IllegalArgumentException("not a token");
            }
            if (token.equals("nobody")) {
                return new Valid((java.security.Principal) null, Map.of());
            }
            return token.equals(accepted) ? new Valid("somebody")
                    : token.equals("expired-token") ? new Expired("expired") : new Invalid("unknown");
        }
    }

    @SpringBootApplication
    @EnableWebSecurity
    static class TestApp {

        @Bean
        @ConditionalOnProperty(name = "test.validator", matchIfMissing = true)
        TokenValidator tokenValidator() {
            return new Issuer("admin-token");
        }

        @Bean
        @ConditionalOnProperty("test.users")
        AuthInterceptor applicationUsers(AtmosphereFramework framework) {
            var interceptor = new AuthInterceptor(new Issuer("user-token"));
            framework.interceptor(interceptor);
            return interceptor;
        }

        @Bean
        TokenRefresher tokenRefresher() {
            return expired -> Optional.of("admin-token");
        }

        @Bean
        SecurityFilterChain callers(HttpSecurity security) throws Exception {
            // Anonymous callers get in: what the event stream does with them is asserted.
            return security.csrf(csrf -> csrf.disable()).httpBasic(Customizer.withDefaults())
                    .authorizeHttpRequests(requests -> requests.anyRequest().permitAll()).build();
        }

        @Bean
        UserDetailsService users() {
            return new InMemoryUserDetailsManager(
                    User.withUsername("olga").password("{noop}secret").roles("operator").build(),
                    User.withUsername("bob").password("{noop}secret").roles("user").build());
        }

        /** What Boot's security auto-configuration, off in this module's tests, would register. */
        @Bean
        FilterRegistrationBean<Filter> securityFilter(@Qualifier("springSecurityFilterChain") Filter chain) {
            var registration = new FilterRegistrationBean<>(chain);
            registration.setOrder(-100);
            return registration;
        }
    }
}
