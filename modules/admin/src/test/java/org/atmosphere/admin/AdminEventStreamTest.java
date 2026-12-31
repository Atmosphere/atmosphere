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
package org.atmosphere.admin;

import jakarta.servlet.ServletException;
import org.atmosphere.annotation.AnnotationUtil;
import org.atmosphere.auth.TokenValidator;
import org.atmosphere.cache.UUIDBroadcasterCache;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AsynchronousProcessor;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterListenerAdapter;
import org.atmosphere.cpr.Deliver;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.cpr.WebSocketProcessorFactory;
import org.atmosphere.interceptor.AuthInterceptor;
import org.atmosphere.websocket.WebSocket;
import org.atmosphere.websocket.WebSocketProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who the framework subscribes to the admin events, and through which broadcaster. */
class AdminEventStreamTest {

    private static final String PATH = "/atmosphere/admin/events";
    private static final Map<String, String> ADMIN = Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, "admin");

    private final AtmosphereFramework framework = new AtmosphereFramework();
    private AdminEventProducer producer;
    private boolean required = true;
    private String accepted = "admin";

    @BeforeEach
    void setUp() throws Exception {
        framework.addInitParameter(ApplicationConfig.RECYCLE_ATMOSPHERE_REQUEST_RESPONSE, "false");
        framework.addInitParameter(ApplicationConfig.WEBSOCKET_PROTOCOL_EXECUTION, "false");
        framework.setAsyncSupport(new AsynchronousProcessor(framework.getAtmosphereConfig()) {
            @Override
            public Action service(AtmosphereRequest req, AtmosphereResponse res) throws IOException, ServletException {
                return suspended(req, res);
            }

            @Override
            public boolean supportWebSocket() {
                return true;
            }
        });
        framework.setBroadcasterCacheClassName(UUIDBroadcasterCache.class.getName());
        framework.init();
        producer = new AdminEventProducer(framework);
        producer.install();
    }

    @AfterEach
    void tearDown() {
        framework.destroy();
    }

    private void gated() {
        AdminEventHandler.register(framework, new AdminReadGate(new AdminReadGate.Settings() {
            @Override
            public boolean authRequired() {
                return required;
            }

            @Override
            public boolean acceptsToken(String token) {
                return accepted.equals(token);
            }

            @Override
            public String requiredRole() {
                return null;
            }
        }));
    }

    /** As an application that embeds the handler does. */
    private void registeredByHand() {
        var interceptors = new LinkedList<AtmosphereInterceptor>();
        AnnotationUtil.defaultManagedServiceInterceptors(framework, interceptors);
        framework.addAtmosphereHandler(AdminEventHandler.ADMIN_BROADCASTER_ID, new AdminEventHandler(), interceptors);
    }

    @Test
    void aHandlerRegisteredByHandServesTheEventsToEverybody() throws Exception {
        registeredByHand();
        var client = open(Map.of());
        assertReceives(client);
        assertEquals(1, broadcaster(AdminEventHandler.CHANNEL).getAtmosphereResources().size());
        assertEquals(0, broadcaster(PATH).getAtmosphereResources().size());
        assertTrue(client.resource().broadcasters().stream().noneMatch(b -> PATH.equals(b.getID())),
                "nor is it recorded as a broadcaster of the client");
    }

    @Test
    void theBroadcasterOfThePathReachesNoSubscriberAndCarriesNoEvent() throws Exception {
        registeredByHand();
        var client = open(Map.of());
        var path = broadcaster(PATH);
        var carried = new CopyOnWriteArrayList<Object>();
        path.addBroadcasterListener(new BroadcasterListenerAdapter() {
            @Override
            public void onMessage(Broadcaster b, Deliver deliver) {
                if (b == path) {
                    carried.add(deliver.getMessage());
                }
            }
        });
        assertReceives(client);
        assertEquals(List.of(), carried);

        path.broadcast("forged").get(5, TimeUnit.SECONDS);
        assertEquals(List.of("forged"), carried);
        assertReceives(client);
        assertFalse(client.written.toString().contains("forged"));
    }

    @Test
    void anEventIsNotTheCauseOfAnother() throws Exception {
        gated();
        var client = open(ADMIN);
        assertReceives(client);
        Thread.sleep(200);
        assertEquals(1, client.written.toString().split("MessageBroadcast", -1).length - 1, client.written::toString);
    }

    @ParameterizedTest
    @ValueSource(strings = {HeaderConfig.LONG_POLLING_TRANSPORT, HeaderConfig.SSE_TRANSPORT,
            HeaderConfig.STREAMING_TRANSPORT})
    void anHttpRequestIsRefusedOnEveryTransport(String transport) throws Exception {
        gated();
        assertEquals(401, http(transport, Map.of()));
        assertNobodyIsSubscribed();
        assertEquals(200, http(transport, ADMIN));
        assertEquals(1, broadcaster(AdminEventHandler.CHANNEL).getAtmosphereResources().size());

        // Each poll is asked again.
        accepted = "another";
        assertEquals(401, http(transport, with(ADMIN, HeaderConfig.X_ATMOSPHERE_TRACKING_ID, "later")));
    }

    @Test
    void aRefusedWebSocketIsClosedAndSentNothing() throws Exception {
        gated();
        var refused = open(Map.of());
        assertTrue(refused.closed);
        assertNobodyIsSubscribed();
        var admin = open(ADMIN);
        assertReceives(admin);
        assertFalse(refused.written.toString().contains("MessageBroadcast"));
    }

    @Test
    void aRefusalLeavesTheConnectionItsUuidNamesAlone() throws Exception {
        gated();
        var named = with(ADMIN, HeaderConfig.X_ATMOSPHERE_TRACKING_ID, "admin-id");
        var admin = open(named);
        var connection = admin.resource();
        var refused = Map.of(HeaderConfig.X_ATMOSPHERE_TRACKING_ID, "admin-id");
        assertTrue(open(refused).closed);
        assertEquals(401, http(HeaderConfig.LONG_POLLING_TRANSPORT, refused));
        assertEquals(401, http(HeaderConfig.SSE_TRANSPORT, refused));

        assertSame(connection, framework.atmosphereFactory().findResource("admin-id").orElse(null));
        assertFalse(admin.closed);
        assertReceives(admin);
    }

    /** A client that comes back gets what it missed; one that only names its uuid does not. */
    @Test
    void whatIsCachedForAClientIsNotGivenToAnotherThatNamesIt() throws Exception {
        gated();
        var named = Map.of(HeaderConfig.X_ATMOSPHERE_TRACKING_ID, "admin-id");
        var admin = with(ADMIN, HeaderConfig.X_ATMOSPHERE_TRACKING_ID, "admin-id");
        var lost = open(admin);
        assertReceives(lost);
        lost.closed = true;
        processor().close(lost, 1006);
        broadcaster("/missed", true);

        assertFalse(open(named).written.toString().contains("/missed"));
        assertEquals(401, http(HeaderConfig.LONG_POLLING_TRANSPORT, named));
        var back = open(admin);
        for (int i = 0; i < 500 && !back.written.toString().contains("/missed"); i++) {
            Thread.sleep(10);
        }
        assertTrue(back.written.toString().contains("/missed"), "precondition: it was cached");
    }

    @Test
    void anAcceptedConnectionIsNotAskedAgain() throws Exception {
        gated();
        var admin = open(ADMIN);
        accepted = "another";
        processor().invokeWebSocketProtocol(admin, "anything");
        assertFalse(admin.closed);
        assertReceives(admin);
        assertEquals(1, broadcaster(AdminEventHandler.CHANNEL).getAtmosphereResources().size());
        assertEquals(0, broadcaster(PATH).getAtmosphereResources().size());
    }

    @Test
    void aConnectionOpenedWhileNobodyWasAskedStaysOpen() throws Exception {
        required = false;
        gated();
        var client = open(Map.of());
        assertReceives(client);
        required = true;
        processor().invokeWebSocketProtocol(client, "anything");
        assertFalse(client.closed);
        assertTrue(open(Map.of()).closed);
    }

    /** The token of an application's own AuthInterceptor signs in a user, not an administrator. */
    @Test
    void aUserTheApplicationSignedInIsRefused() throws Exception {
        framework.interceptor(new AuthInterceptor(token -> token.startsWith("user") || token.equals("admin")
                ? new TokenValidator.Valid(token) : new TokenValidator.Invalid("unknown")));
        gated();
        assertTrue(open(Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, "user-1")).closed);
        assertEquals(401, http(HeaderConfig.SSE_TRANSPORT, Map.of(HeaderConfig.X_ATMOSPHERE_AUTH, "user-1")));
        assertReceives(open(ADMIN));
    }

    @Test
    void theGateFollowsTheAuthInterceptorAndPrecedesTheRest() {
        framework.interceptor(new AuthInterceptor(TokenValidator.Valid::new));
        gated();
        var names = framework.getAtmosphereHandlers().get(PATH).interceptors().stream()
                .map(i -> i.getClass().getSimpleName()).toList();
        var gate = names.indexOf("Gatekeeper");
        assertTrue(names.indexOf("AuthInterceptor") < gate, names::toString);
        for (var later : List.of("AtmosphereResourceLifecycleInterceptor", "SuspendTrackerInterceptor",
                "TrackMessageSizeInterceptor", "JavaScriptProtocol")) {
            assertTrue(names.indexOf(later) > gate, () -> later + " in " + names);
        }
    }

    private void assertNobodyIsSubscribed() {
        assertEquals(0, broadcaster(PATH).getAtmosphereResources().size());
        var channel = broadcaster(AdminEventHandler.CHANNEL);
        assertTrue(channel == null || channel.getAtmosphereResources().isEmpty());
    }

    private void assertReceives(Socket client) throws Exception {
        client.written.setLength(0);
        framework.getBroadcasterFactory().lookup("/app/topic", true).broadcast("hello").get(5, TimeUnit.SECONDS);
        // The event of an earlier broadcast can still come first.
        var event = "\"broadcasterId\":\"/app/topic\"";
        for (int i = 0; i < 500 && !client.written.toString().contains(event); i++) {
            Thread.sleep(10);
        }
        assertTrue(client.written.toString().contains(event), client.written::toString);
    }

    private Broadcaster broadcaster(String id) {
        return broadcaster(id, false);
    }

    private Broadcaster broadcaster(String id, boolean create) {
        return framework.getBroadcasterFactory().lookup(id, create);
    }

    private static Map<String, String> with(Map<String, String> headers, String name, String value) {
        var all = new HashMap<>(headers);
        all.put(name, value);
        return all;
    }

    private int http(String transport, Map<String, String> headers) throws Exception {
        var request = request(transport, headers).method("GET").build();
        var response = AtmosphereResponseImpl.newInstance(request);
        framework.doCometSupport(request, response);
        return response.getStatus();
    }

    private Socket open(Map<String, String> headers) throws IOException {
        var socket = new Socket();
        var request = request(HeaderConfig.WEBSOCKET_TRANSPORT, with(headers, "Connection", "Upgrade")).build();
        processor().open(socket, request,
                AtmosphereResponseImpl.newInstance(framework.getAtmosphereConfig(), request, socket));
        return socket;
    }

    private WebSocketProcessor processor() {
        return WebSocketProcessorFactory.getDefault().getWebSocketProcessor(framework);
    }

    private static AtmosphereRequest.Builder request(String transport, Map<String, String> headers) {
        return new AtmosphereRequestImpl.Builder().destroyable(false).pathInfo(PATH)
                .headers(with(headers, HeaderConfig.X_ATMOSPHERE_TRANSPORT, transport));
    }

    private final class Socket extends WebSocket {
        private final StringBuffer written = new StringBuffer();
        private volatile boolean closed;

        private Socket() {
            super(framework.getAtmosphereConfig());
        }

        @Override
        public boolean isOpen() {
            return !closed;
        }

        @Override
        public WebSocket write(String s) {
            written.append(s);
            return this;
        }

        @Override
        public WebSocket write(byte[] b, int offset, int length) {
            written.append(new String(b, offset, length, StandardCharsets.UTF_8));
            return this;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    void anEventCountsTheClientsTheMessageWasSentTo() throws Exception {
        registeredByHand();
        var client = open(Map.of());
        var one = open(Map.of("X-Test", "one"));
        var topic = framework.getBroadcasterFactory().lookup("/app/counted", true);
        topic.addAtmosphereResource(client.resource());
        topic.addAtmosphereResource(one.resource());

        assertEquals(2, countOf(client, () -> topic.broadcast("all")));
        assertEquals(1, countOf(client, () -> topic.broadcast("one", one.resource())));
        assertEquals(1, countOf(client, () -> topic.broadcast("set", java.util.Set.of(one.resource()))));
    }

    /** The resource count of the event {@code send} makes the admin stream carry to {@code client}. */
    private static int countOf(Socket client, Runnable send) throws Exception {
        client.written.setLength(0);
        send.run();
        var event = java.util.regex.Pattern.compile(
                "\"broadcasterId\":\"/app/counted\",\"resourceCount\":(\\d+)");
        for (int i = 0; i < 500; i++) {
            var found = event.matcher(client.written);
            if (found.find()) {
                return Integer.parseInt(found.group(1));
            }
            Thread.sleep(10);
        }
        throw new AssertionError("no event: " + client.written);
    }
}
