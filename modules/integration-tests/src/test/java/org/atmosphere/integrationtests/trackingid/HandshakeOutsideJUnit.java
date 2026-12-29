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
package org.atmosphere.integrationtests.trackingid;

import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.WebSocketProcessorFactory;
import org.atmosphere.handler.AbstractReflectorAtmosphereHandler;
import org.atmosphere.integrationtests.EmbeddedAtmosphereServer;
import org.atmosphere.integrationtests.ai.isolation.NamedTokenValidator;
import org.atmosphere.integrationtests.trackingid.TrackingIdServer.Frames;
import org.atmosphere.interceptor.AuthInterceptor;
import org.atmosphere.websocket.WebSocket;
import org.atmosphere.websocket.WebSocketHandlerAdapter;

import java.net.URI;
import java.net.http.HttpClient;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Opens WebSockets with query strings that name another transport, and prints for each whom its
 * handler was opened for. A program of its own: the framework skips its check that a WebSocket is an
 * upgrade when JUnit is on the classpath, so a test cannot see in its own JVM what that check does.
 */
public final class HandshakeOutsideJUnit {

    static final List<String> QUERIES = List.of("X-Atmosphere-Transport=websocket", "X-Atmosphere-Transport=close",
            "X-Atmosphere-Transport=long-polling", "x-atmosphere-transport=close", "Connection=x", "connection=x",
            "Upgrade=x");

    private HandshakeOutsideJUnit() {
    }

    public static void main(String[] args) throws Exception {
        var opened = new CopyOnWriteArrayList<String>();
        var server = new EmbeddedAtmosphereServer().withInitOnStart()
                .withInitParam(ApplicationConfig.ATMOSPHERE_INTERCEPTORS, AuthInterceptor.class.getName())
                .withInitParam(ApplicationConfig.AUTH_TOKEN_VALIDATOR, NamedTokenValidator.class.getName());
        server.start();
        server.getFramework().addWebSocketHandler("/ws", new WebSocketHandlerAdapter() {
            @Override
            public void onOpen(WebSocket webSocket) {
                var principal = webSocket.resource().getRequest().getAttribute(FrameworkConfig.AUTH_PRINCIPAL);
                opened.add(principal instanceof Principal p ? p.getName() : "nobody");
            }
        }, new AbstractReflectorAtmosphereHandler.Default(), List.<AtmosphereInterceptor>of());

        var client = HttpClient.newHttpClient();
        for (var query : QUERIES) {
            for (var token : List.of("", "&X-Atmosphere-Auth=token-alice")) {
                opened.clear();
                var frames = new Frames();
                client.newWebSocketBuilder().buildAsync(
                        URI.create(server.getWebSocketUrl() + "/ws?" + query + token), frames).get(5, TimeUnit.SECONDS);
                for (int i = 0; i < 500 && opened.isEmpty() && !frames.closed.isDone(); i++) {
                    Thread.sleep(10);
                }
                System.out.println("RESULT " + query + (token.isEmpty() ? " anonymous " : " alice ") + opened);
            }
        }

        // A container that hands over a request without its Connection header.
        opened.clear();
        var framework = server.getFramework();
        var socket = new Unconnected(framework.getAtmosphereConfig());
        var request = new AtmosphereRequestImpl.Builder().pathInfo("/ws").requestURI("/ws").servletPath("")
                .headers(Map.of()).build();
        WebSocketProcessorFactory.getDefault().getWebSocketProcessor(framework).open(socket, request,
                AtmosphereResponseImpl.newInstance(framework.getAtmosphereConfig(), request, socket));
        System.out.println("RESULT no-upgrade anonymous " + opened + (socket.closed ? " closed" : " open"));
        System.out.flush();
        // The client and the server have threads that would keep the JVM alive.
        Runtime.getRuntime().halt(0);
    }

    private static final class Unconnected extends WebSocket {
        private volatile boolean closed;

        Unconnected(org.atmosphere.cpr.AtmosphereConfig config) {
            super(config);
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
