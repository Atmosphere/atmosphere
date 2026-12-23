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
package org.atmosphere.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.atmosphere.cache.UUIDBroadcasterCache;
import org.atmosphere.cpr.AsyncSupport;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.DefaultBroadcaster;
import org.atmosphere.cpr.DefaultBroadcasterFactory;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.util.ExecutorsFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code atmosphere.messages.delivered} counts each message a broadcaster hands to a
 * resource once: however many broadcasters the resource is a member of, and when the
 * message is replayed from the broadcaster cache to a client that reconnects, on every
 * transport, and for a connection that was already up when the metrics were installed.
 */
public class AtmosphereMetricsDeliveredTest {

    private AtmosphereConfig config;
    private DefaultBroadcasterFactory factory;
    private SimpleMeterRegistry registry;

    @BeforeEach
    public void setUp() {
        config = new AtmosphereFramework().getAtmosphereConfig();
        factory = new DefaultBroadcasterFactory();
        factory.configure(DefaultBroadcaster.class, "NEVER", config);
        config.framework().setBroadcasterFactory(factory);
        registry = new SimpleMeterRegistry();
        AtmosphereMetrics.install(config.framework(), registry);
    }

    @AfterEach
    public void tearDown() {
        factory.destroy();
        ExecutorsFactory.reset(config);
        registry.close();
    }

    @Test
    public void aResourceInTwoBroadcastersIsCountedOncePerMessage() throws Exception {
        // A chat connection that also joined a room: the room's broadcaster and the
        // endpoint's broadcaster both hold it.
        Broadcaster chat = factory.get(DefaultBroadcaster.class, "/chat");
        DefaultBroadcaster room = factory.get(DefaultBroadcaster.class, "/room");
        var alice = new Recorder();
        var bob = new Recorder();
        var a = resource(chat, "alice-uuid", alice);
        var b = resource(chat, "bob-uuid", bob);
        a.suspend();
        b.suspend();
        room.addAtmosphereResource(a);
        room.addAtmosphereResource(b);

        chat.broadcast("to-the-chat").get();
        room.broadcastToAllExcept("to-the-room", a).get();

        assertEquals(List.of("to-the-chat"), alice.received);
        assertEquals(List.of("to-the-chat", "to-the-room"), bob.received);
        assertEquals(3.0, delivered(), "three messages reached a resource");
        assertEquals(2.0, registry.find("atmosphere.messages.broadcast").counter().count(),
                "two messages were broadcast");

        // The connection drops.
        a.dirtyClose();
        assertEquals(1.0, registry.find("atmosphere.connections.disconnects").counter().count(),
                "one connection dropped");
    }

    @ParameterizedTest
    @ValueSource(strings = {HeaderConfig.WEBSOCKET_TRANSPORT, HeaderConfig.LONG_POLLING_TRANSPORT,
            HeaderConfig.SSE_TRANSPORT, HeaderConfig.STREAMING_TRANSPORT})
    public void eachTransportCountsAMemberOfTwoBroadcastersOnce(String transport) throws Exception {
        Broadcaster chat = factory.get(DefaultBroadcaster.class, "/chat-" + transport);
        Broadcaster room = factory.get(DefaultBroadcaster.class, "/room-" + transport);
        var alice = new Recorder();
        var bob = new Recorder();
        var a = resource(chat, "alice-" + transport, alice, transport);
        var b = resource(chat, "bob-" + transport, bob, transport);
        a.suspend();
        b.suspend();
        room.addAtmosphereResource(a);
        room.addAtmosphereResource(b);

        room.broadcast("to-the-room").get();

        assertEquals(List.of("to-the-room"), alice.received);
        assertEquals(List.of("to-the-room"), bob.received);
        assertEquals(2.0, delivered(), "one message reached two resources over " + transport);
    }

    @Test
    public void aResourceThatJoinedBeforeTheInstallIsCounted() throws Exception {
        Broadcaster chat = factory.get(DefaultBroadcaster.class, "/early");
        var dave = new Recorder();
        resource(chat, "dave-uuid", dave).suspend();

        // Metrics installed on a running application, whose connections are already up.
        var later = new SimpleMeterRegistry();
        try {
            AtmosphereMetrics.install(config.framework(), later);
            chat.broadcast("after-install").get();

            assertEquals(List.of("after-install"), dave.received);
            assertEquals(1.0, later.find("atmosphere.messages.broadcast").counter().count());
            assertEquals(1.0, later.find("atmosphere.messages.delivered").counter().count(),
                    "the connection that was already up received the message");
        } finally {
            later.close();
        }
    }

    @Test
    public void messagesReplayedFromTheCacheAreCountedAsDelivered() throws Exception {
        Broadcaster chat = factory.get(DefaultBroadcaster.class, "/cached");
        var cache = new UUIDBroadcasterCache();
        cache.configure(config);
        chat.getBroadcasterConfig().setBroadcasterCache(cache);

        // The client is known to the cache, then its connection drops.
        var first = resource(chat, "carol-uuid", new Recorder());
        first.suspend();
        first.cancel();
        assertEquals(0, chat.getAtmosphereResources().size(), "the dropped connection left the broadcaster");

        chat.broadcast("missed-1").get();
        chat.broadcast("missed-2").get();
        assertEquals(0.0, delivered(), "nobody was connected");

        // It reconnects with the same tracking id: the cache replays what it missed.
        var carol = new Recorder();
        var again = resource(chat, "carol-uuid", carol);
        again.suspend();

        assertEquals(List.of(List.of("missed-1", "missed-2")), carol.received,
                "the cache replays both messages in one write");
        assertEquals(2.0, delivered(), "two missed messages reached the client");

        chat.broadcast("live").get();
        assertEquals(3.0, delivered());
    }

    private double delivered() {
        return registry.find("atmosphere.messages.delivered").counter().count();
    }

    private AtmosphereResourceImpl resource(Broadcaster broadcaster, String uuid, AtmosphereHandler handler) {
        return resource(broadcaster, uuid, handler, HeaderConfig.WEBSOCKET_TRANSPORT);
    }

    @SuppressWarnings({"deprecation", "unchecked"})
    private AtmosphereResourceImpl resource(Broadcaster broadcaster, String uuid, AtmosphereHandler handler,
                                            String transport) {
        var request = AtmosphereRequestImpl.newInstance();
        request.header(HeaderConfig.X_ATMOSPHERE_TRANSPORT, transport);
        request.header(HeaderConfig.X_ATMOSPHERE_TRACKING_ID, uuid);
        return new AtmosphereResourceImpl(config, broadcaster, request, AtmosphereResponseImpl.newInstance(),
                mock(AsyncSupport.class), handler);
    }

    private static final class Recorder implements AtmosphereHandler {
        final List<Object> received = new CopyOnWriteArrayList<>();

        @Override
        public void onRequest(AtmosphereResource resource) {
        }

        @Override
        public void onStateChange(AtmosphereResourceEvent event) {
            if (event.getMessage() != null && !event.isCancelled() && !event.isClosedByApplication()) {
                received.add(event.getMessage());
            }
        }

        @Override
        public void destroy() {
        }
    }
}
