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
package org.atmosphere.adminmcpws;

import jakarta.servlet.Filter;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.mcp.registry.McpRegistry;
import org.atmosphere.mcp.runtime.McpHandler;
import org.atmosphere.mcp.runtime.McpProtocolHandler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The role {@code atmosphere.admin.required-role} asks for, on a running server
 * whose callers Spring Security signs in: an admin MCP tool answers the holder
 * of the role over a WebSocket as it does over HTTP, and nobody else.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = AdminMcpWebSocketRoleTest.TestApp.class,
        properties = {"atmosphere.packages=org.atmosphere.adminmcpws",
                "atmosphere.admin.required-role=operator"})
class AdminMcpWebSocketRoleTest {

    private static final String PATH = "/atmosphere/admin-mcp";
    private static final String LACKS_ROLE = "caller lacks required role";
    private static final String UNAUTHORIZED = "unauthorized";
    private static final String AUDIT_LOG = """
            {"jsonrpc":"2.0","id":2,"method":"tools/call",
             "params":{"name":"atmosphere_audit_log","arguments":{}}}""";

    @LocalServerPort
    private int port;

    @Test
    void theHolderOfTheRoleIsServedOverAWebSocketAndNobodyElseIs() throws Exception {
        // In turn, so a role left behind by one handshake would reach the next.
        for (var round = 0; round < 5; round++) {
            assertThat(overWebSocket("olga")).doesNotContain(LACKS_ROLE).doesNotContain(UNAUTHORIZED)
                    .contains("\"isError\":false");
            assertThat(overWebSocket("bob")).contains(LACKS_ROLE, "\"isError\":true");
            assertThat(overWebSocket(null)).contains(UNAUTHORIZED, "\"isError\":true");
        }
    }

    /** Several at once: the server hands each handshake over on a thread of a shared pool. */
    @Test
    void simultaneousHandshakesDoNotShareARole() throws Exception {
        try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var answers = new java.util.ArrayList<java.util.Map.Entry<String, java.util.concurrent.Future<String>>>();
            for (var i = 0; i < 24; i++) {
                var user = i % 2 == 0 ? "olga" : "bob";
                answers.add(java.util.Map.entry(user, threads.submit(() -> overWebSocket(user))));
            }
            for (var answer : answers) {
                var text = answer.getValue().get(60, TimeUnit.SECONDS);
                if ("olga".equals(answer.getKey())) {
                    assertThat(text).doesNotContain(LACKS_ROLE);
                } else {
                    assertThat(text).contains(LACKS_ROLE);
                }
            }
        }
    }

    @Test
    void httpAnswersTheSame() throws Exception {
        assertThat(overHttp("olga")).doesNotContain(LACKS_ROLE).contains("\"isError\":false");
        assertThat(overHttp("bob")).contains(LACKS_ROLE, "\"isError\":true");
        assertThat(overHttp(null)).contains(UNAUTHORIZED, "\"isError\":true");
    }

    private String overHttp(String user) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH))
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(AUDIT_LOG));
        if (user != null) {
            request.header("Authorization", basic(user));
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    /** What the audit-log tool answers {@code user} on a WebSocket opened with its credentials. */
    private String overWebSocket(String user) throws Exception {
        var received = new LinkedBlockingQueue<String>();
        var text = new StringBuilder();
        var builder = HttpClient.newHttpClient().newWebSocketBuilder();
        if (user != null) {
            builder.header("Authorization", basic(user));
        }
        var socket = builder.buildAsync(URI.create("ws://localhost:" + port + PATH), new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                text.append(data);
                if (last) {
                    received.add(text.toString());
                    text.setLength(0);
                }
                webSocket.request(1);
                return null;
            }
        }).get(10, TimeUnit.SECONDS);
        try {
            socket.sendText("""
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",
                     "capabilities":{},"clientInfo":{"name":"role-test","version":"1"}}}""", true)
                    .get(5, TimeUnit.SECONDS);
            answer(received, 1);
            socket.sendText("""
                    {"jsonrpc":"2.0","method":"notifications/initialized","params":{}}""", true)
                    .get(5, TimeUnit.SECONDS);
            socket.sendText(AUDIT_LOG, true).get(5, TimeUnit.SECONDS);
            return answer(received, 2);
        } finally {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        }
    }

    private static String answer(LinkedBlockingQueue<String> received, int id) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            var frame = received.poll(1, TimeUnit.SECONDS);
            if (frame != null && frame.contains("\"id\":" + id)) {
                return frame;
            }
        }
        throw new AssertionError("no answer to request " + id);
    }

    private static String basic(String user) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8));
    }

    @SpringBootApplication
    @EnableWebSecurity
    static class TestApp {

        @Bean
        McpRegistry mcpRegistry() {
            return new McpRegistry();
        }

        @Bean
        ApplicationRunner mcpEndpoint(AtmosphereFramework framework, McpRegistry mcpRegistry) {
            return args -> framework.addAtmosphereHandler(PATH, new McpHandler(new McpProtocolHandler(
                    "admin", "1.0.0", mcpRegistry, framework.getAtmosphereConfig())));
        }

        @Bean
        SecurityFilterChain callers(HttpSecurity http) throws Exception {
            // Anonymous callers get in: what the tools answer them is asserted too.
            return http.csrf(csrf -> csrf.disable()).httpBasic(Customizer.withDefaults())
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
