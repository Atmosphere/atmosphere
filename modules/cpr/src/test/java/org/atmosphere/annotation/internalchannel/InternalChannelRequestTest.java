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
package org.atmosphere.annotation.internalchannel;

import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.atmosphere.config.service.DeliverTo;
import org.atmosphere.config.service.Get;
import org.atmosphere.config.service.ManagedService;
import org.atmosphere.config.service.Message;
import org.atmosphere.config.service.WebSocketHandlerService;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.AsynchronousProcessor;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereMappingException;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.BroadcastFilter.BroadcastAction;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.WebSocketProcessorFactory;
import org.atmosphere.websocket.WebSocket;
import org.atmosphere.websocket.WebSocketHandlerAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A templated service gives each request path a broadcaster of its own, so the
 * path a client asks for names the broadcaster. It must not name one of the
 * framework's internal channels.
 */
class InternalChannelRequestTest {

    private static final String CHANNEL = "/__atmosphere/approvals";

    /** The broadcasters the services below were given. */
    private static final List<String> SERVED = new CopyOnWriteArrayList<>();

    @ManagedService(path = "/{a}/{b}")
    public static final class TemplatedService {
        @Get
        public void get(AtmosphereResource resource) {
            SERVED.add(resource.getBroadcaster().getID());
        }
    }

    @ManagedService(path = "/named/{a}/{b}")
    public static final class NamedBroadcasterService {
        @Inject
        @Named("/{a}")
        private Broadcaster topic;

        @Get
        public void get() {
            SERVED.add(topic == null ? "none" : topic.getID());
        }
    }

    /** Sends what a client says to every broadcaster. */
    @ManagedService(path = "/lobby")
    public static final class LobbyService {
        @Message
        @DeliverTo(DeliverTo.DELIVER_TO.ALL)
        public String onMessage(String message) {
            return message;
        }
    }

    /** Of another length than the services above: it also registers an AtmosphereHandler at its path. */
    @WebSocketHandlerService(path = "/{a}/{b}/{c}/{d}")
    public static final class TemplatedWebSocketHandler extends WebSocketHandlerAdapter {
        @Override
        public void onOpen(WebSocket webSocket) {
            SERVED.add(webSocket.resource().getBroadcaster().getID());
        }
    }

    private AtmosphereFramework framework;

    @BeforeEach
    void create() throws Exception {
        SERVED.clear();
        framework = new AtmosphereFramework();
        framework.addAnnotationPackage(TemplatedService.class);
        framework.setAsyncSupport(new AsynchronousProcessor(framework.getAtmosphereConfig()) {
            @Override
            public Action service(AtmosphereRequest req, AtmosphereResponse res)
                    throws IOException, jakarta.servlet.ServletException {
                return suspended(req, res);
            }
        }).init();
    }

    @AfterEach
    void destroy() {
        framework.destroy();
    }

    private int get(AtmosphereRequest request) throws Exception {
        var response = AtmosphereResponseImpl.newInstance(request);
        framework.doCometSupport(request, response);
        return response.getStatus();
    }

    private int get(String path) throws Exception {
        return get(new AtmosphereRequestImpl.Builder().pathInfo(path).method("GET").destroyable(false).build());
    }

    @Test
    void aTemplatedPathIsServedOnItsOwnBroadcaster() throws Exception {
        assertEquals(200, get("/chat/room"));
        assertEquals(List.of("/chat/room"), SERVED);
    }

    @Test
    void aTemplatedPathThatNamesAnInternalChannelIsNotFound() throws Exception {
        assertEquals(404, get(CHANNEL));
        assertEquals(List.of(), SERVED);
        assertNull(framework.getBroadcasterFactory().lookup(CHANNEL, false), "nor created");
    }

    /** Services that key a broadcaster by the request URI read this one. */
    @Test
    void aRequestUriThatNamesAnInternalChannelIsNotFound() throws Exception {
        assertEquals(404, get(new AtmosphereRequestImpl.Builder().pathInfo("/chat/room")
                .requestURI(CHANNEL).method("GET").destroyable(false).build()));
        assertEquals(List.of(), SERVED);
    }

    /** Broadcaster ids are matched exactly: none of these is the channel, and each stays an application path. */
    @ParameterizedTest
    @ValueSource(strings = {"/__ATMOSPHERE/approvals", "/__atmospheres/approvals", "/_atmosphere/approvals"})
    void aPathThatOnlyLooksLikeAnInternalChannelIsServedOnItsOwnBroadcaster(String path) throws Exception {
        var channel = framework.getBroadcasterFactory().lookup(CHANNEL, true);
        assertEquals(200, get(path));
        assertEquals(List.of(path), SERVED);
        assertTrue(channel.getAtmosphereResources().isEmpty());
    }

    @Test
    void aNamedBroadcasterIsInjectedFromThePath() throws Exception {
        assertEquals(200, get("/named/x/y"));
        assertEquals(List.of("/x/y"), SERVED);
    }

    @Test
    void aNamedBroadcasterIsNeverAnInternalChannel() throws Exception {
        assertEquals(404, get("/named" + CHANNEL));
        assertEquals(List.of(), SERVED);
        assertNull(framework.getBroadcasterFactory().lookup(CHANNEL, false), "nor created");
    }

    @Test
    void aMessageDeliveredToAllDoesNotReachAnInternalChannel() throws Exception {
        var reached = new CopyOnWriteArrayList<String>();
        for (var id : List.of("/lobby", "/other", CHANNEL)) {
            framework.getBroadcasterFactory().lookup(id, true).getBroadcasterConfig()
                    .addFilter((broadcasterId, original, message) -> {
                        reached.add(id);
                        return new BroadcastAction(message);
                    });
        }

        assertEquals(200, get(new AtmosphereRequestImpl.Builder().pathInfo("/lobby").method("POST")
                .body("hello").destroyable(false).build()));

        assertEquals(List.of("/lobby", "/other"), reached.stream().sorted().toList());
    }

    @Test
    void aWebSocketHandlerIsOpenedOnThePathsBroadcaster() throws Exception {
        open("/chat/room/of/ours");
        assertTrue(SERVED.contains("/chat/room/of/ours"), SERVED::toString);
    }

    @Test
    void aWebSocketThatNamesAnInternalChannelIsRefused() {
        assertThrows(AtmosphereMappingException.class, () -> open("/__atmosphere/some/other/channel"));
        assertEquals(List.of(), SERVED);
        assertNull(framework.getBroadcasterFactory().lookup("/__atmosphere/some/other/channel", false), "nor created");
    }

    private void open(String path) throws IOException {
        var webSocket = new WebSocket(framework.getAtmosphereConfig()) {
            @Override
            public boolean isOpen() {
                return true;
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
            }
        };
        var request = new AtmosphereRequestImpl.Builder().pathInfo(path).method("GET").build();
        WebSocketProcessorFactory.getDefault().getWebSocketProcessor(framework).open(webSocket, request,
                AtmosphereResponseImpl.newInstance(framework.getAtmosphereConfig(), request, webSocket));
    }
}
