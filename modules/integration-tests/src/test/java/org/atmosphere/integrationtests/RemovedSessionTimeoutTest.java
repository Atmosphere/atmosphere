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
package org.atmosphere.integrationtests;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceEventListenerAdapter;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.handler.AbstractReflectorAtmosphereHandler;
import org.atmosphere.util.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.CookieManager;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** With {@code removeSessionTimeout}, a session does not time out while a request waits, and does again after. */
@Tag("core")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class RemovedSessionTimeoutTest {

    private static final String PATH = "/polls";
    private static final int TIMEOUT = 1800;

    private final List<AtmosphereResource> polls = new CopyOnWriteArrayList<>();
    private final AtomicBoolean resumeDuringSetup = new AtomicBoolean();
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager())
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    private volatile HttpSession session;
    private volatile Consumer<AtmosphereResource> beforeSuspend = r -> { };
    private EmbeddedAtmosphereServer server;

    private final class SessionFilter extends HttpFilter {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            var created = request.getSession();
            if (created.isNew()) {
                created.setMaxInactiveInterval(TIMEOUT);
                session = created;
            }
            chain.doFilter(resumeDuringSetup.get() ? new HttpServletRequestWrapper(request) {
                @Override
                public HttpSession getSession(boolean create) {
                    return resuming(super.getSession(create));
                }
            } : request, response);
        }
    }

    /** {@code session}, whose request is answered by another thread while its timeout is being removed. */
    private HttpSession resuming(HttpSession session) {
        return (HttpSession) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{HttpSession.class},
                (proxy, method, args) -> {
                    if ("setMaxInactiveInterval".equals(method.getName()) && (int) args[0] < 0) {
                        CompletableFuture.runAsync(() -> polls.get(0).resume()).get(5, TimeUnit.SECONDS);
                    }
                    try {
                        return method.invoke(session, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private void start(boolean blocking) throws Exception {
        start(blocking, false);
    }

    private void start(boolean blocking, boolean executeAsync) throws Exception {
        server = new EmbeddedAtmosphereServer()
                .withAnnotationPackage("org.atmosphere.integrationtests.none")
                .withInitParam(ApplicationConfig.PROPERTY_SESSION_SUPPORT, "true")
                .withInitParam(ApplicationConfig.PROPERTY_ALLOW_SESSION_TIMEOUT_REMOVAL, "true")
                .withInitParam(ApplicationConfig.PROPERTY_BLOCKING_COMETSUPPORT, String.valueOf(blocking))
                .withInitParam(ApplicationConfig.WEBSOCKET_PROTOCOL_EXECUTION, String.valueOf(executeAsync))
                .withFilter(new SessionFilter())
                .withInitOnStart();
        server.getFramework().addAtmosphereHandler(PATH, new AbstractReflectorAtmosphereHandler() {
            @Override
            public void onRequest(AtmosphereResource r) {
                polls.add(r);
                beforeSuspend.accept(r);
                var timeout = r.getRequest().getHeader("X-Timeout");
                r.suspend(timeout != null ? Long.parseLong(timeout) : -1);
            }

            @Override
            public void destroy() {
            }
        });
        server.start();
    }

    @AfterEach
    public void tearDown() throws Exception {
        http.shutdownNow();
        server.close();
    }

    private CompletableFuture<HttpResponse<String>> poll(String transport, long timeout) throws Exception {
        var count = polls.size();
        var builder = HttpRequest.newBuilder(URI.create(server.getBaseUrl() + PATH + "?X-Atmosphere-Transport=" + transport));
        if (timeout > 0) {
            builder.header("X-Timeout", String.valueOf(timeout));
        }
        var answer = http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString());
        await(() -> polls.size() == count + 1, "the request must reach the handler");
        return answer;
    }

    private void awaitInterval(int expected, String when) throws InterruptedException {
        await(() -> session.getMaxInactiveInterval() == expected, when + ": " + session.getMaxInactiveInterval());
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(message);
            }
            Thread.sleep(10);
        }
    }

    private void assertCount(int count) {
        assertEquals("SessionTimeoutRestorer[timeout=" + TIMEOUT + ", requestCount=" + count + "]",
                session.getAttribute("atmosphere.session.timeout.restorer").toString());
    }

    @ParameterizedTest
    @CsvSource({"long-polling,answer,false", "long-polling,resume,false", "long-polling,cancel,false",
            "long-polling,close,false", "long-polling,timeout,false", "sse,resume,false", "streaming,close,false",
            "long-polling,answer,true", "long-polling,resume,true", "long-polling,close,true",
            "long-polling,timeout,true"})
    public void theTimeoutIsBackOnceTheRequestEnds(String transport, String end, boolean blocking) throws Exception {
        start(blocking);
        var answer = poll(transport, "timeout".equals(end) ? 1000 : -1);
        awaitInterval(-1, "while it waits");

        var resource = (AtmosphereResourceImpl) polls.get(0);
        switch (end) {
            case "answer" -> resource.getBroadcaster().broadcast("message").get(5, TimeUnit.SECONDS);
            case "resume" -> resource.resume();
            case "cancel" -> resource.cancel();
            case "close" -> resource.close();
            default -> { }
        }

        answer.get(10, TimeUnit.SECONDS);
        awaitInterval(TIMEOUT, "after " + end);
        resource.cancel();
        resource.close();
        resource.close();
        assertCount(0);
        assertEquals(TIMEOUT, session.getMaxInactiveInterval());
    }

    @Test
    public void theTimeoutIsBackOnceTheLastOfTwoRequestsEnds() throws Exception {
        start(false);
        // Creates the session that both polls belong to.
        var first = poll("long-polling", -1);
        awaitInterval(-1, "while the first waits");
        polls.get(0).resume();
        first.get(10, TimeUnit.SECONDS);
        awaitInterval(TIMEOUT, "between two polls");

        var second = poll("long-polling", -1);
        var third = poll("long-polling", -1);
        await(() -> session.getAttribute("atmosphere.session.timeout.restorer").toString().contains("Count=2"),
                "both wait");

        polls.get(1).resume();
        second.get(10, TimeUnit.SECONDS);
        ((AtmosphereResourceImpl) polls.get(1)).cancel();
        polls.get(1).close();
        polls.get(1).close();
        assertCount(1);
        assertEquals(-1, session.getMaxInactiveInterval(), "the other one still waits");

        polls.get(2).resume();
        third.get(10, TimeUnit.SECONDS);
        awaitInterval(TIMEOUT, "after both");
        assertCount(0);
    }

    @Test
    public void aRequestAnsweredWhileTheTimeoutIsRemovedDoesNotKeepItRemoved() throws Exception {
        resumeDuringSetup.set(true);
        start(false);

        poll("long-polling", -1).get(10, TimeUnit.SECONDS);

        awaitInterval(TIMEOUT, "after the answer");
        assertCount(0);
    }

    /** Tomcat counts the idle time from the start of the request, which may be longer ago than the timeout. */
    @Test
    public void theTimeoutIsNotBackBeforeTheListenersAreDone() throws Exception {
        var during = new CompletableFuture<Integer>();
        beforeSuspend = r -> r.addEventListener(new AtmosphereResourceEventListenerAdapter() {
            @Override
            public void onResume(AtmosphereResourceEvent event) {
                during.complete(session.getMaxInactiveInterval());
            }
        });
        start(false);
        var answer = poll("long-polling", -1);
        awaitInterval(-1, "while it waits");

        polls.get(0).resume();

        answer.get(10, TimeUnit.SECONDS);
        assertEquals(-1, during.get(5, TimeUnit.SECONDS));
        awaitInterval(TIMEOUT, "after the answer");
    }

    @Test
    public void aMessageStillHandledWhenItsWebSocketClosesDoesNotKeepTheTimeoutRemoved() throws Exception {
        var handling = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        beforeSuspend = r -> {
            if (Utils.webSocketMessage(r)) {
                handling.countDown();
                try {
                    closed.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        start(false, true);
        var socket = http.newWebSocketBuilder().buildAsync(URI.create(server.getWebSocketUrl() + PATH
                + "?X-Atmosphere-Transport=websocket"), new WebSocket.Listener() { }).get(5, TimeUnit.SECONDS);
        awaitInterval(-1, "while it is open");
        socket.sendText("one", true).get(5, TimeUnit.SECONDS);
        handling.await(10, TimeUnit.SECONDS);
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
        awaitInterval(TIMEOUT, "after the close");

        closed.countDown();

        await(() -> polls.size() == 2 && ((AtmosphereResourceImpl) polls.get(1)).isSuspended(), "the handler suspends");
        Thread.sleep(300);
        assertEquals(TIMEOUT, session.getMaxInactiveInterval());
        assertCount(0);
    }

    @Test
    public void theTimeoutIsBackOnceTheWriteToALostClientFails() throws Exception {
        start(false);
        try (var socket = new Socket("localhost", server.getPort())) {
            socket.setSoLinger(true, 0);
            socket.getOutputStream().write(("GET " + PATH + "?X-Atmosphere-Transport=streaming HTTP/1.1\r\n"
                    + "Host: localhost\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            await(() -> polls.size() == 1, "the request must reach the handler");
            awaitInterval(-1, "while it waits");
        }
        var broadcaster = polls.get(0).getBroadcaster();
        await(() -> {
            broadcaster.broadcast("message");
            return session.getMaxInactiveInterval() == TIMEOUT;
        }, "the connection is lost");
        assertCount(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"client", "server"})
    public void theTimeoutIsBackOnceAWebSocketCloses(String by) throws Exception {
        start(false);
        var socket = http.newWebSocketBuilder().buildAsync(URI.create(server.getWebSocketUrl() + PATH
                + "?X-Atmosphere-Transport=websocket"), new WebSocket.Listener() { }).get(5, TimeUnit.SECONDS);
        awaitInterval(-1, "while it is open");
        // Each message is suspended by the handler, as it suspends whatever it is given.
        socket.sendText("one", true).get(5, TimeUnit.SECONDS);
        socket.sendText("two", true).get(5, TimeUnit.SECONDS);
        await(() -> polls.size() == 3, "both messages must reach the handler");

        if ("client".equals(by)) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
        } else {
            polls.get(0).close();
        }
        awaitInterval(TIMEOUT, "after the close");
        assertCount(0);
    }
}
