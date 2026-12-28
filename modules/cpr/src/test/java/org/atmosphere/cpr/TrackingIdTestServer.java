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
import org.atmosphere.interceptor.AtmosphereResourceLifecycleInterceptor;
import org.atmosphere.util.Utils;
import org.atmosphere.websocket.WebSocket;
import org.atmosphere.websocket.WebSocketProcessor;

import jakarta.servlet.ServletException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A framework with a handler on {@link #PATH} that suspends its GET requests, and
 * clients that connect to it over WebSocket and HTTP under the uuid they name.
 */
final class TrackingIdTestServer {

    static final String PATH = "/held";
    static final String ID = "alice-id";

    final AtmosphereFramework framework = new AtmosphereFramework();
    final WebSocketProcessor processor;
    /** Every resource that entered the interceptor chain, in order. */
    final List<AtmosphereResource> inspected = new CopyOnWriteArrayList<>();
    /** The messages the handler was given. */
    final List<String> handled = new CopyOnWriteArrayList<>();

    TrackingIdTestServer(AtmosphereInterceptor... interceptors) throws ServletException {
        framework.addInitParameter(ApplicationConfig.RECYCLE_ATMOSPHERE_REQUEST_RESPONSE, "false");
        framework.addInitParameter(ApplicationConfig.WEBSOCKET_PROTOCOL_EXECUTION, "false");
        framework.setAsyncSupport(new AsynchronousProcessor(framework.getAtmosphereConfig()) {
            @Override
            public Action service(AtmosphereRequest req, AtmosphereResponse res) throws IOException, ServletException {
                return action(req, res);
            }

            @Override
            public boolean supportWebSocket() {
                return true;
            }
        });
        framework.interceptor(new Recorder());
        for (var interceptor : interceptors) {
            framework.interceptor(interceptor);
        }
        framework.init();
        framework.addAtmosphereHandler(PATH, new AbstractReflectorAtmosphereHandler() {
            @Override
            public void onRequest(AtmosphereResource r) throws IOException {
                if (Utils.webSocketMessage(r) || "POST".equals(r.getRequest().getMethod())) {
                    handled.add(r.getRequest().getReader().readLine());
                }
            }

            @Override
            public void destroy() {
            }
        }, List.of(new AtmosphereResourceLifecycleInterceptor()));
        processor = WebSocketProcessorFactory.getDefault().getWebSocketProcessor(framework);
    }

    private final class Recorder extends AtmosphereInterceptorAdapter {
        @Override
        public Action inspect(AtmosphereResource r) {
            inspected.add(r);
            return Action.CONTINUE;
        }

        @Override
        public PRIORITY priority() {
            return org.atmosphere.interceptor.InvokationOrder.FIRST_BEFORE_DEFAULT;
        }
    }

    final class Socket extends WebSocket {
        final StringBuffer written = new StringBuffer();
        volatile boolean closed;

        Socket() {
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

    Socket open(String path, Map<String, String> headers) throws IOException {
        var socket = new Socket();
        var request = request(path, HeaderConfig.WEBSOCKET_TRANSPORT, headers).build();
        processor.open(socket, request,
                AtmosphereResponseImpl.newInstance(framework.getAtmosphereConfig(), request, socket));
        return socket;
    }

    /** The status an HTTP request over {@code transport} is answered. */
    int http(String method, String transport, Map<String, String> headers) throws Exception {
        return http(PATH, method, transport, headers, "POST".equals(method) ? "post" : "");
    }

    int http(String path, String method, String transport, Map<String, String> headers, String body) throws Exception {
        var request = request(path, transport, headers).method(method).body(body).build();
        var response = AtmosphereResponseImpl.newInstance(request);
        framework.doCometSupport(request, response);
        return response.getStatus();
    }

    private AtmosphereRequest.Builder request(String path, String transport, Map<String, String> extra) {
        var headers = new HashMap<>(Map.of(
                HeaderConfig.X_ATMOSPHERE_TRACKING_ID, ID,
                HeaderConfig.X_ATMOSPHERE_TRANSPORT, transport));
        if (HeaderConfig.WEBSOCKET_TRANSPORT.equals(transport)) {
            headers.put("Connection", "Upgrade");
        }
        headers.putAll(extra);
        return new AtmosphereRequestImpl.Builder().destroyable(false).headers(headers).pathInfo(path);
    }

    AtmosphereResource last() {
        return inspected.get(inspected.size() - 1);
    }

    /** {@code socket}'s connection is the one registered under {@link #ID}, open and sent what is broadcast. */
    void assertHolds(Socket socket, AtmosphereResource resource) throws Exception {
        assertSame(resource, framework.atmosphereFactory().findResource(ID).orElse(null),
                "the live connection must stay registered under its uuid");
        assertFalse(resource.isCancelled() || socket.closed, "the live connection must stay open");
        var broadcaster = framework.getBroadcasterFactory().findBroadcaster(PATH).orElseThrow();
        broadcaster.broadcast("after").get(5, TimeUnit.SECONDS);
        assertTrue(socket.written.toString().contains("after"),
                "the live connection must stay subscribed, was sent: " + socket.written);
    }
}
