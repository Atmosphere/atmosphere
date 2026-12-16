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
package org.atmosphere.annotation.idlecache;

import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import org.atmosphere.config.service.ManagedService;
import org.atmosphere.config.service.Message;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.AsynchronousProcessor;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.WebSocketProcessorFactory;
import org.atmosphere.interceptor.HeartbeatInterceptor;
import org.atmosphere.interceptor.IdleResourceInterceptor;
import org.atmosphere.websocket.WebSocket;
import org.atmosphere.websocket.WebSocketProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.Enumeration;
import java.util.concurrent.TimeUnit;

import static org.atmosphere.cpr.ApplicationConfig.MAX_INACTIVE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A broadcast written to a WebSocket does not refresh its idle clock
 * ({@code MAX_INACTIVE}), so what the client sends must: every message and
 * every heartbeat frame has to move the clock of the connection
 * {@link IdleResourceInterceptor} sweeps, or a live but quiet WebSocket would
 * be evicted. Frames reach the framework as a request built per frame, so the
 * refresh must land on the suspended connection's request, not only on that
 * per-frame one.
 */
class WebSocketFramesRefreshIdleClockTest {

    private static final String PATH = "/idle-clock";

    @ManagedService(path = PATH)
    public static final class EchoService {

        @Message
        public String onMessage(String message) {
            return message;
        }
    }

    private AtmosphereFramework framework;

    @BeforeEach
    void start() throws ServletException {
        framework = new AtmosphereFramework();
        framework.addAnnotationPackage(EchoService.class);
        framework.addInitParameter(MAX_INACTIVE, "60000");
        framework.setAsyncSupport(new AsynchronousProcessor(framework.getAtmosphereConfig()) {
            @Override
            public Action service(AtmosphereRequest req, AtmosphereResponse res)
                    throws IOException, ServletException {
                return suspended(req, res);
            }
        });
        framework.init(new ServletConfig() {
            @Override
            public String getServletName() {
                return "void";
            }

            @Override
            public ServletContext getServletContext() {
                return mock(ServletContext.class);
            }

            @Override
            public String getInitParameter(String name) {
                return null;
            }

            @Override
            public Enumeration<String> getInitParameterNames() {
                return null;
            }
        });
    }

    @AfterEach
    void tearDown() {
        if (framework != null) {
            framework.destroy();
        }
    }

    /**
     * @param frame a message, or the heartbeat padding the
     *              {@link HeartbeatInterceptor} swallows
     */
    @ParameterizedTest
    @ValueSource(strings = {"hello", "X"})
    void aFrameFromTheClientRefreshesTheIdleClockOfItsConnection(String frame) throws Exception {
        assertTrue(framework.findInterceptor(IdleResourceInterceptor.class).isPresent(),
                "the idle sweep is installed");
        assertTrue(framework.findInterceptor(HeartbeatInterceptor.class).isPresent(),
                "the heartbeat interceptor is installed");
        assertEquals(new String(framework.findInterceptor(HeartbeatInterceptor.class).get().getPaddingBytes()),
                "X", "the frame X is the heartbeat");

        WebSocketProcessor processor = WebSocketProcessorFactory.getDefault().getWebSocketProcessor(framework);
        var webSocket = new SilentWebSocket(framework);
        AtmosphereRequest request = new AtmosphereRequestImpl.Builder()
                .destroyable(false).pathInfo(PATH).build();
        processor.open(webSocket, request,
                AtmosphereResponseImpl.newInstance(framework.getAtmosphereConfig(), request, webSocket));
        var resource = (AtmosphereResourceImpl) webSocket.resource();
        assertNotNull(resource, "the WebSocket must be open");
        assertEquals(AtmosphereResource.TRANSPORT.WEBSOCKET, resource.transport());
        assertTrue(framework.atmosphereFactory().findResource(resource.uuid()).isPresent(),
                "the connection is the one the idle sweep walks");

        // Heard from half the idle timeout ago: well before the frame, not yet
        // old enough for the sweep to evict the connection meanwhile.
        resource.getRequest(false).setAttribute(MAX_INACTIVE, System.currentTimeMillis() - 30_000);
        long before = System.currentTimeMillis();
        processor.invokeWebSocketProtocol(webSocket, frame);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (idleClock(resource) < before && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(idleClock(resource) >= before,
                "the frame '" + frame + "' must refresh the swept connection's idle clock, still at "
                        + idleClock(resource) + " for a frame sent after " + before);
    }

    private static long idleClock(AtmosphereResourceImpl resource) {
        return (Long) resource.getRequest(false).getAttribute(MAX_INACTIVE);
    }

    private static final class SilentWebSocket extends WebSocket {

        private volatile boolean closed;

        SilentWebSocket(AtmosphereFramework framework) {
            super(framework.getAtmosphereConfig());
        }

        @Override
        public boolean isOpen() {
            return !closed;
        }

        @Override
        public WebSocket write(String s) {
            return this;
        }

        @Override
        public WebSocket write(byte[] b, int offset, int length) {
            return this;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
