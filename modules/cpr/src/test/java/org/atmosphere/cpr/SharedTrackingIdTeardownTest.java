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
package org.atmosphere.cpr;

import org.atmosphere.handler.AbstractReflectorAtmosphereHandler;
import org.atmosphere.util.Utils;
import org.atmosphere.websocket.WebSocket;
import org.atmosphere.websocket.WebSocketHandlerAdapter;
import org.atmosphere.websocket.WebSocketProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Resources are equal by uuid, and a client names its own. The end of one
 * connection must leave the other connection registered under the same uuid in
 * the resource factory and in its broadcasters.
 */
class SharedTrackingIdTeardownTest {

    private static final String ID = "shared-id";
    private static final String NO_SUSPEND = "X-Test-No-Suspend";

    private AtmosphereFramework framework;
    private WebSocketProcessor processor;
    private final AtomicReference<AtmosphereResource> frame = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        start("0");
    }

    private void start(String thinkTime) throws Exception {
        framework = new AtmosphereFramework();
        framework.addInitParameter(ApplicationConfig.RECYCLE_ATMOSPHERE_REQUEST_RESPONSE, "false");
        framework.addInitParameter(ApplicationConfig.CLOSED_ATMOSPHERE_THINK_TIME, thinkTime);
        framework.addInitParameter(ApplicationConfig.WEBSOCKET_PROTOCOL_EXECUTION, "false");
        framework.setAsyncSupport(new AsynchronousProcessor(framework.getAtmosphereConfig()) {
            @Override
            public Action service(AtmosphereRequest req, AtmosphereResponse res)
                    throws IOException, jakarta.servlet.ServletException {
                return action(req, res);
            }

            @Override
            public boolean supportWebSocket() {
                return true;
            }
        });
        framework.init();
        framework.addAtmosphereHandler("/held", new Handler());
        framework.addAtmosphereHandler("/other", new Handler());
        processor = WebSocketProcessorFactory.getDefault().getWebSocketProcessor(framework);
    }

    @AfterEach
    void tearDown() {
        framework.destroy();
    }

    /** Suspends a connection unless its request asks not to, and closes the resource of a "close" frame. */
    private final class Handler extends AbstractReflectorAtmosphereHandler {
        @Override
        public void onRequest(AtmosphereResource r) throws IOException {
            if (Utils.webSocketMessage(r)) {
                frame.set(r);
                if ("close".equals(r.getRequest().getReader().readLine())) {
                    r.close();
                }
            } else if (r.getRequest().getHeader(NO_SUSPEND) == null) {
                r.suspend();
            }
        }

        @Override
        public void destroy() {
        }
    }

    private final class TestWebSocket extends WebSocket {
        private final StringBuffer written = new StringBuffer();

        TestWebSocket() {
            super(framework.getAtmosphereConfig());
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public WebSocket write(String s) {
            written.append(s);
            return this;
        }

        @Override
        public WebSocket write(byte[] b, int offset, int length) {
            written.append(new String(b, offset, length, java.nio.charset.StandardCharsets.UTF_8));
            return this;
        }

        @Override
        public void close() {
        }
    }

    private AtmosphereRequest request(String path, Map<String, String> extra) {
        var headers = new HashMap<>(Map.of(
                HeaderConfig.X_ATMOSPHERE_TRACKING_ID, ID,
                HeaderConfig.X_ATMOSPHERE_TRANSPORT, HeaderConfig.WEBSOCKET_TRANSPORT,
                "Connection", "Upgrade"));
        headers.putAll(extra);
        return new AtmosphereRequestImpl.Builder().destroyable(false).headers(headers).pathInfo(path).build();
    }

    private TestWebSocket open(String path, Map<String, String> extra) throws IOException {
        var socket = new TestWebSocket();
        var request = request(path, extra);
        processor.open(socket, request,
                AtmosphereResponseImpl.newInstance(framework.getAtmosphereConfig(), request, socket));
        return socket;
    }

    private Broadcaster broadcaster(String path) {
        return framework.getBroadcasterFactory().findBroadcaster(path).orElseThrow();
    }

    private AtmosphereResource registered() {
        return framework.atmosphereFactory().findResource(ID).orElse(null);
    }

    private void assertHolds(TestWebSocket socket, AtmosphereResource resource) throws Exception {
        assertSame(resource, registered(), "the live connection must stay registered under its uuid");
        assertFalse(resource.isCancelled(), "the live connection must stay open");
        broadcaster("/held").broadcast("after").get(5, TimeUnit.SECONDS);
        assertTrue(socket.written.toString().contains("after"),
                "the live connection must stay subscribed, was sent: " + socket.written);
    }

    @Test
    void aSocketOnAnUnmappedPathEndsAlone() throws Exception {
        var held = open("/held", Map.of());
        var resource = held.resource();
        assertSame(resource, registered());

        var silent = open("/nowhere", Map.of());
        processor.close(silent, 1000);
        assertHolds(held, resource);

        var talking = open("/nowhere", Map.of());
        processor.invokeWebSocketProtocol(talking, "frame");
        processor.close(talking, 1000);
        assertHolds(held, resource);
    }

    @Test
    void aSocketThatIsNeverSuspendedEndsAlone() throws Exception {
        var held = open("/held", Map.of());
        var resource = held.resource();

        var silent = open("/held", Map.of(NO_SUSPEND, "true"));
        assertNotSame(resource, silent.resource());
        assertEquals(ID, silent.resource().uuid(), "precondition: both connections share the uuid");
        processor.close(silent, 1000);
        assertHolds(held, resource);

        var talking = open("/held", Map.of(NO_SUSPEND, "true"));
        processor.invokeWebSocketProtocol(talking, "frame");
        processor.close(talking, 1000);
        assertHolds(held, resource);
    }

    @Test
    void aSocketThatFailsToOpenEndsAlone() throws Exception {
        var held = open("/held", Map.of());
        var resource = held.resource();
        processor.registerWebSocketHandler("/ws", new WebSocketProcessor.WebSocketHandlerProxy(
                new WebSocketHandlerAdapter() { }));

        assertThrows(AtmosphereMappingException.class, () -> open("/nowhere", Map.of()));

        assertHolds(held, resource);
    }

    @Test
    void aSocketWhoseCloseIsDelayedEndsAlone() throws Exception {
        framework.destroy();
        start("50");
        var held = open("/held", Map.of());
        var resource = held.resource();

        var other = open("/other", Map.of(NO_SUSPEND, "true"));
        var ending = other.resource();
        processor.close(other, 1000);

        await(ending::isCancelled, "the delayed close must end the connection that closed");
        await(() -> other.resource() == null, "and detach it from its socket");
        assertHolds(held, resource);
    }

    @Test
    void aFrameThatClosesItsResourceEndsTheConnectionItCameThrough() throws Exception {
        var held = open("/held", Map.of());

        processor.invokeWebSocketProtocol(held, "close");

        assertTrue(broadcaster("/held").getAtmosphereResources().isEmpty(),
                "closing a frame's resource unsubscribes its own connection");
    }

    @Test
    void aFrameOfAnotherSocketThatClosesItsResourceLeavesTheConnection() throws Exception {
        var held = open("/held", Map.of());
        var resource = held.resource();
        var other = open("/held", Map.of(NO_SUSPEND, "true"));

        processor.invokeWebSocketProtocol(other, "close");

        assertHolds(held, resource);
    }

    @Test
    void aFrameBelongsToTheSocketItCameThrough() throws Exception {
        open("/held", Map.of());
        var other = open("/held", Map.of(NO_SUSPEND, "true"));

        processor.invokeWebSocketProtocol(other, "frame");

        assertNotSame(other.resource(), frame.get(), "precondition: a frame has a resource of its own");
        assertSame(other.resource(), Utils.websocketResource(frame.get()),
                "not the connection registered under the shared uuid");
    }

    @Test
    void aSecondSocketIsSubscribedItselfToThePathItOpened() throws Exception {
        var held = open("/held", Map.of());
        var other = open("/other", Map.of());

        broadcaster("/other").broadcast("for-other").get(5, TimeUnit.SECONDS);

        assertTrue(other.written.toString().contains("for-other"), "the socket that opened the path is subscribed");
        assertFalse(held.written.toString().contains("for-other"), "the first one never opened that path");
    }

    @Test
    void anHttpRequestThatClosesItselfEndsAlone() throws Exception {
        var held = open("/held", Map.of());
        var resource = held.resource();
        var request = request("/held", Map.of(HeaderConfig.X_ATMOSPHERE_TRANSPORT, HeaderConfig.LONG_POLLING_TRANSPORT));

        var ended = framework.atmosphereFactory().create(framework.getAtmosphereConfig(), broadcaster("/held"),
                request, AtmosphereResponseImpl.newInstance(request), framework.getAsyncSupport(),
                resource.getAtmosphereHandler());
        assertEquals(resource, ended, "precondition: both share the uuid");
        ended.close();

        assertHolds(held, resource);
    }

    @Test
    void unregisteringAResourceLeavesTheOtherOneUnderItsUuid() throws Exception {
        var held = open("/held", Map.of());
        var resource = held.resource();
        var other = open("/held", Map.of(NO_SUSPEND, "true"));

        framework.atmosphereFactory().unRegisterUuidForFindCandidate(other.resource());
        assertSame(resource, registered());

        framework.atmosphereFactory().unRegisterUuidForFindCandidate(resource);
        assertTrue(framework.atmosphereFactory().findResource(ID).isEmpty());
    }

    private static void await(java.util.function.BooleanSupplier condition, String message) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, message);
            Thread.sleep(10);
        }
    }
}
