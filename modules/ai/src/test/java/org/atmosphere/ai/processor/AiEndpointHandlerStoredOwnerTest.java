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
package org.atmosphere.ai.processor;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.atmosphere.ai.AiConversationMemory;
import org.atmosphere.ai.AiInterceptor;
import org.atmosphere.ai.ConversationPersistence;
import org.atmosphere.ai.InMemoryConversationMemory;
import org.atmosphere.ai.PersistentConversationMemory;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.config.managed.AnnotatedLifecycle;
import org.atmosphere.container.BlockingIOCometSupport;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceEventImpl;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.DefaultBroadcaster;
import org.atmosphere.cpr.DefaultBroadcasterFactory;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HeaderConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.security.Principal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.atmosphere.ai.processor.AiEndpointHandler.Admission.EXPIRING;
import static org.atmosphere.ai.processor.AiEndpointHandler.Admission.HOLDING;
import static org.atmosphere.ai.processor.AiEndpointHandler.Admission.REFUSED;
import static org.atmosphere.ai.processor.AiEndpointHandler.Admission.UNCLAIMED;
import static org.atmosphere.ai.processor.AiEndpointHandler.Admission.UNREADABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A stored conversation outlives the endpoint that wrote it: after a restart,
 * on another node, or at another endpoint, no connection is known here under
 * its tracking id. Whose it is is read from the store, so another identity,
 * which may name any id, does not go on with it.
 */
// Constructs a real AtmosphereResourceImpl via the deprecated 6-arg
// constructor, as AiEndpointHandlerReattachGraceTest does.
@SuppressWarnings("deprecation")
class AiEndpointHandlerStoredOwnerTest {

    private static final ChatMessage QUESTION = ChatMessage.user("Alice's question");

    private final Store store = new Store();
    private final List<AiEndpointHandler> handlers = new ArrayList<>();
    private final String uuid = UUID.randomUUID().toString();
    private AtmosphereConfig config;
    private Broadcaster broadcaster;

    @BeforeEach
    void setUp() {
        config = new AtmosphereFramework().getAtmosphereConfig();
        var factory = new DefaultBroadcasterFactory();
        factory.configure(DefaultBroadcaster.class, "NEVER", config);
        config.framework().setBroadcasterFactory(factory);
        broadcaster = factory.get(DefaultBroadcaster.class, "/ai/stored");
    }

    @AfterEach
    void tearDown() {
        handlers.forEach(AiEndpointHandler::destroy);
    }

    @Test
    void aStoredConversationIsItsOwnersAfterARestart() throws Exception {
        storedAs(AiEndpointHandler.ownerDigest("alice"));
        var memory = new PersistentConversationMemory(store);
        var restarted = handler(memory);

        assertEquals(REFUSED, restarted.admitConnection(connectionOf(restarted, "bob")));
        assertEquals(REFUSED, restarted.admitConnection(connectionOf(restarted, null)),
                "nor does an anonymous connection go on with an identity's conversation");
        assertNull(restarted.trackingIdOwner(uuid), "a refused connection takes nothing");

        assertEquals(HOLDING, restarted.admitConnection(connectionOf(restarted, "alice")));
        assertEquals(List.of(QUESTION), memory.getHistory(uuid), "Alice goes on with hers");
    }

    @Test
    void theIdentityIsStoredAsItsDigest() {
        // echo -n alice | shasum -a 256
        assertEquals("2bd806c97f0e00af1a1fc3328fa763a9269723c8db8fac4f93af71db186d6e90",
                AiEndpointHandler.ownerDigest("alice"));
        assertNull(AiEndpointHandler.ownerDigest(null));
        assertNull(AiEndpointHandler.ownerDigest(new Object()), "an identity that could not be read is none");
    }

    @Test
    void aConversationStoredWithoutAnOwnerIsNotTakenOverByAnIdentity() throws Exception {
        storedAs(null);
        var memory = new PersistentConversationMemory(store);
        var restarted = handler(memory);

        assertEquals(UNCLAIMED, restarted.admitConnection(connectionOf(restarted, null)));
        assertEquals(List.of(QUESTION), memory.getHistory(uuid), "whoever names the id goes on with nobody's");

        assertEquals(HOLDING, restarted.admitConnection(connectionOf(restarted, "bob")));
        assertEquals(List.of(), memory.getHistory(uuid), "Bob starts empty");
        assertTrue(store.values.isEmpty(), "and what was stored is gone");
        assertEquals(HOLDING, restarted.admitConnection(connectionOf(restarted, "bob")), "his next one too");
    }

    @Test
    void noConnectionIsAdmittedWhileAnUnownedConversationIsDropped() throws Exception {
        storedAs(null);
        var restarted = new AiEndpointHandler[1];
        var during = new ArrayList<AiEndpointHandler.Admission>();
        var memory = new PersistentConversationMemory(store) {
            @Override
            public void clear(String conversationId) {
                during.add(restarted[0].admitConnection(connectionOf(restarted[0], "bob")));
                super.clear(conversationId);
            }
        };
        restarted[0] = handler(memory);

        assertEquals(HOLDING, restarted[0].admitConnection(connectionOf(restarted[0], "bob")));

        assertEquals(List.of(EXPIRING), during, "what it opened would have been dropped too");
    }

    @Test
    void anUnownedConversationThatCannotBeDroppedIsNotTakenOver() throws Exception {
        storedAs(null);
        store.ignoresRemovals = true;
        var memory = new PersistentConversationMemory(store);
        var restarted = handler(memory);

        assertEquals(UNREADABLE, restarted.admitConnection(connectionOf(restarted, "bob")));
        assertNull(restarted.trackingIdOwner(uuid), "the id is free again");

        store.ignoresRemovals = false;
        assertEquals(HOLDING, restarted.admitConnection(connectionOf(restarted, "bob")));
        assertEquals(List.of(), memory.getHistory(uuid));
    }

    @Test
    void aStoreThatCannotBeReadRefusesTheConnectionForNow() throws Exception {
        storedAs(AiEndpointHandler.ownerDigest("alice"));
        store.down = true;
        var restarted = handler(new PersistentConversationMemory(store));

        for (var user : new String[] {"alice", "bob", null}) {
            assertEquals(UNREADABLE, restarted.admitConnection(connectionOf(restarted, user)));
        }
        var refused = resourceOf(restarted, "bob", "GET", "long-polling");
        var response = refused.getResponse();
        restarted.onRequest(refused);
        assertFalse(refused.isSuspended());
        assertEquals(503, response.getStatus(), "to be tried again");

        store.down = false;
        assertEquals(HOLDING, restarted.admitConnection(connectionOf(restarted, "alice")));
    }

    /** The id is held here: its owner is known, and no connection of its owner waits for the store. */
    @Test
    void anIdHeldHereIsNotReadFromTheStore() throws Exception {
        var handler = handler(new PersistentConversationMemory(store));
        assertEquals(HOLDING, handler.admitConnection(connectionOf(handler, "alice")));

        store.reads.set(0);

        assertEquals(HOLDING, handler.admitConnection(connectionOf(handler, "alice")));
        assertEquals(REFUSED, handler.admitConnection(connectionOf(handler, "bob")));
        assertEquals(0, store.reads.get());
    }

    /** Each poll is a connection of its own: the store is asked for the first one only. */
    @Test
    void theLaterPollsOfAnAnonymousClientAreNotReadFromTheStore() throws Exception {
        var handler = handler(new PersistentConversationMemory(store));
        var poll = resourceOf(handler, null, "GET", "long-polling");
        handler.onRequest(poll);
        assertTrue(poll.isSuspended(), "the client's first poll waits");
        assertTrue(store.reads.get() > 0, "the store was asked whose the id is");
        store.reads.set(0);

        assertEquals(UNCLAIMED, handler.admitConnection(resourceOf(handler, null, "GET", "long-polling")));
        assertEquals(0, store.reads.get());

        handler.admitConnection(resourceOf(handler, "bob", "GET", "long-polling"));
        assertTrue(store.reads.get() > 0, "an identity taking the id is another matter");
    }

    @Test
    void aCloseMessageOfAnotherIdentityReleasesNothingOfAStoredConversation() throws Exception {
        storedAs(AiEndpointHandler.ownerDigest("alice"));
        var restarted = handler(new PersistentConversationMemory(store));

        restarted.onStateChange(leaving(closeMessageOf(restarted, "bob")));
        restarted.onStateChange(leaving(closeMessageOf(restarted, null)));
        store.down = true;
        restarted.onStateChange(leaving(closeMessageOf(restarted, "bob")));
        store.down = false;
        assertEquals(2, store.values.size(), "Alice's conversation and its owner are still stored");

        restarted.onStateChange(leaving(closeMessageOf(restarted, "alice")));
        assertTrue(store.values.isEmpty(), "her own releases it");
    }

    /** Alice took the id on another node before Bob's connection here stored anything. */
    @Test
    void aConnectionThatLostTheIdOnAnotherNodeNeitherReadsNorClearsTheConversation() throws Exception {
        var told = new ArrayList<List<ChatMessage>>();
        var interceptor = new AiInterceptor() {
            @Override
            public void onDisconnect(String userId, String conversationId, List<ChatMessage> history) {
                told.add(history);
            }
        };
        var handler = handler(new PersistentConversationMemory(store), interceptor);
        assertEquals(HOLDING, handler.admitConnection(connectionOf(handler, "bob")));
        storedAs(AiEndpointHandler.ownerDigest("alice"));

        handler.onStateChange(leaving(closeMessageOf(handler, "bob")));

        assertEquals(List.of(List.of()), told, "his interceptors are not given her history");
        assertEquals(2, store.values.size(), "her conversation is still stored");
    }

    /** Alice signed in on another node while the connection nobody authenticated was still open here. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAnonymousDepartureNeitherReadsNorClearsAnIdentitysConversation(boolean recycled) throws Exception {
        var told = new ArrayList<List<ChatMessage>>();
        var interceptor = new AiInterceptor() {
            @Override
            public void onDisconnect(String userId, String conversationId, List<ChatMessage> history) {
                told.add(history);
            }
        };
        var handler = handler(new PersistentConversationMemory(store), interceptor);
        var anonymous = connectionOf(handler, null);
        handler.onRequest(anonymous);
        assertTrue(anonymous.isSuspended());
        storedAs(AiEndpointHandler.ownerDigest("alice"));

        handler.onStateChange(recycled ? recycled(anonymous) : leaving(anonymous));
        config.resourcesFactory().remove(uuid);

        assertEquals(List.of(List.of()), told, "its interceptors are not given her history");
        assertEquals(2, store.values.size(), "her conversation is still stored");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAnonymousDepartureIsToldOfAndClearsItsOwnConversation(boolean recycled) throws Exception {
        var told = new ArrayList<List<ChatMessage>>();
        var interceptor = new AiInterceptor() {
            @Override
            public void onDisconnect(String userId, String conversationId, List<ChatMessage> history) {
                told.add(history);
            }
        };
        var handler = handler(new PersistentConversationMemory(store), interceptor);
        var anonymous = connectionOf(handler, null);
        handler.onRequest(anonymous);
        storedAs(null);

        handler.onStateChange(recycled ? recycled(anonymous) : leaving(anonymous));
        config.resourcesFactory().remove(uuid);

        assertEquals(List.of(List.of(QUESTION)), told);
        assertTrue(store.values.isEmpty());
    }

    /** Admitted here in the meantime, Alice holds the id: what she stored is still not the departed connection's. */
    @Test
    void anAnonymousDepartureLeavesTheConversationOfTheIdentityBeingAdmitted() throws Exception {
        var told = new ArrayList<List<ChatMessage>>();
        var interceptor = new AiInterceptor() {
            @Override
            public void onDisconnect(String userId, String conversationId, List<ChatMessage> history) {
                told.add(history);
            }
        };
        var handler = handler(new PersistentConversationMemory(store), interceptor);
        var anonymous = connectionOf(handler, null);
        handler.onRequest(anonymous);
        storedAs(AiEndpointHandler.ownerDigest("alice"));
        assertEquals(HOLDING, handler.admitConnection(connectionOf(handler, "alice")));

        handler.onStateChange(leaving(anonymous));

        assertEquals(List.of(List.of()), told);
        assertEquals(2, store.values.size(), "her conversation is still stored");
        assertEquals("alice", handler.trackingIdOwner(uuid));
    }

    /** A connection nobody authenticated, closed between two polls by a message that carries an identity. */
    @Test
    void aCloseMessageUnderAnIdNobodyHoldsClearsWhatIsStoredWithoutAnOwner() throws Exception {
        storedAs(null);
        var handler = handler(new PersistentConversationMemory(store));

        handler.onStateChange(leaving(closeMessageOf(handler, "alice")));

        assertTrue(store.values.isEmpty());
    }

    @Test
    void aDepartureWhileTheStoreIsDownKeepsTheIdItsOwnersUntilTheConversationIsCleared() throws Exception {
        var handler = handler(new PersistentConversationMemory(store));
        var alice = connectionOf(handler, "alice");
        handler.onRequest(alice);
        assertEquals("alice", handler.trackingIdOwner(uuid));
        storedAs(AiEndpointHandler.ownerDigest("alice"));

        store.down = true;
        handler.onStateChange(leaving(alice));
        // As the end of a connection does.
        config.resourcesFactory().remove(uuid);
        assertEquals("alice", handler.trackingIdOwner(uuid), "what she left is not cleared yet");

        store.down = false;
        handler.trackingIdIdle(Duration.ZERO);
        assertEquals(HOLDING, handler.admitConnection(connectionOf(handler, "bob")), "cleared once the id expires");
        assertEquals("bob", handler.trackingIdOwner(uuid));
        assertTrue(store.values.isEmpty());
    }

    /** The interceptors extract what they keep from the history: one that could not be read is given later. */
    @Test
    void theInterceptorsAreToldAgainWhenTheHistoryCouldNotBeRead() throws Exception {
        var told = new ArrayList<List<ChatMessage>>();
        var interceptor = new AiInterceptor() {
            @Override
            public void onDisconnect(String userId, String conversationId, List<ChatMessage> history) {
                told.add(history);
            }
        };
        var handler = handler(new PersistentConversationMemory(store), interceptor);
        var alice = connectionOf(handler, "alice");
        handler.onRequest(alice);
        storedAs(AiEndpointHandler.ownerDigest("alice"));

        store.down = true;
        handler.onStateChange(leaving(alice));
        // As the end of a connection does.
        config.resourcesFactory().remove(uuid);
        store.down = false;
        handler.trackingIdIdle(Duration.ZERO);
        assertEquals(HOLDING, handler.admitConnection(connectionOf(handler, "bob")));

        assertEquals(List.of(List.of(), List.of(QUESTION)), told);
    }

    /** A memory that does not tell whose a conversation is goes on as before, and says so once per endpoint. */
    @Test
    void aMemoryThatStoresNoOwnersGoesOnAsBefore() throws Exception {
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        var logger = (Logger) LoggerFactory.getLogger(AiEndpointHandler.class);
        var level = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.INFO);
        logger.addAppender(appender);
        try {
            var memory = new Custom();
            memory.addMessage(uuid, QUESTION);
            var handler = handler(memory);
            assertEquals(HOLDING, handler.admitConnection(connectionOf(handler, "bob")));
            assertEquals(List.of(QUESTION), memory.getHistory(uuid), "its history is left alone");
            handler(new InMemoryConversationMemory());
            handler(new PersistentConversationMemory(store));
            handler(null);

            assertEquals(1, appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.contains("does not store whose a conversation is")
                            && m.contains(Custom.class.getName())).count());
            assertEquals(1, appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.contains("does not store whose a conversation is")).count(),
                    "the memories the framework ships have nothing to say");
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(level);
        }
    }

    /** The conversation as a node that is gone left it. */
    private void storedAs(String owner) {
        new PersistentConversationMemory(store).addMessage(uuid, QUESTION, owner);
        assertNotNull(store.values.get(uuid));
    }

    private AiEndpointHandler handler(AiConversationMemory memory, AiInterceptor... interceptors) throws Exception {
        var handler = new AiEndpointHandler(new Endpoint(),
                Endpoint.class.getDeclaredMethod("onPrompt", String.class, StreamingSession.class),
                30_000L, "", "/ai/stored", null, List.of(interceptors),
                memory, AnnotatedLifecycle.scan(Endpoint.class));
        handlers.add(handler);
        return handler;
    }

    private AtmosphereResourceImpl connectionOf(AiEndpointHandler handler, String user) {
        return resourceOf(handler, user, "GET", "websocket");
    }

    private AtmosphereResourceImpl closeMessageOf(AiEndpointHandler handler, String user) {
        return resourceOf(handler, user, "POST", HeaderConfig.DISCONNECT_TRANSPORT_MESSAGE);
    }

    private AtmosphereResourceImpl resourceOf(AiEndpointHandler handler, String user, String method,
                                              String transport) {
        var request = new AtmosphereRequestImpl.Builder().method(method).pathInfo("/ai/stored")
                .headers(new HashMap<>(Map.of(HeaderConfig.X_ATMOSPHERE_TRANSPORT, transport,
                        HeaderConfig.X_ATMOSPHERE_TRACKING_ID, uuid)))
                .build();
        if (user != null) {
            Principal principal = () -> user;
            request.setAttribute(FrameworkConfig.AUTH_PRINCIPAL, principal);
        }
        return new AtmosphereResourceImpl(config, broadcaster, request, AtmosphereResponseImpl.newInstance(),
                mock(BlockingIOCometSupport.class), handler);
    }

    private static AtmosphereResourceEvent leaving(AtmosphereResourceImpl resource) {
        var leave = mock(AtmosphereResourceEvent.class);
        when(leave.getResource()).thenReturn(resource);
        when(leave.isClosedByClient()).thenReturn(true);
        return leave;
    }

    /** The departure of a connection whose request the container recycled: only its id is left. */
    private static AtmosphereResourceEvent recycled(AtmosphereResourceImpl resource) throws Exception {
        resource.cancel();
        var leave = new AtmosphereResourceEventImpl(resource, true, true);
        leave.destroy();
        assertNull(leave.getResource());
        return leave;
    }

    /** A store shared by nodes; like the shipped ones, only {@link #loadOrFail} tells it is down. */
    private static final class Store implements ConversationPersistence {

        private final Map<String, String> values = new ConcurrentHashMap<>();
        private final AtomicInteger reads = new AtomicInteger();
        private volatile boolean down;
        private volatile boolean ignoresRemovals;

        @Override
        public Optional<String> load(String conversationId) {
            return down ? Optional.empty() : Optional.ofNullable(values.get(conversationId));
        }

        @Override
        public Optional<String> loadOrFail(String conversationId) {
            reads.incrementAndGet();
            if (down) {
                throw new IllegalStateException("the store is down");
            }
            return load(conversationId);
        }

        @Override
        public void save(String conversationId, String data) {
            if (!down) {
                values.put(conversationId, data);
            }
        }

        @Override
        public void remove(String conversationId) {
            if (!down && !ignoresRemovals) {
                values.remove(conversationId);
            }
        }
    }

    /** An application's memory, written before owners were stored. */
    private static final class Custom implements AiConversationMemory {

        private final Map<String, List<ChatMessage>> histories = new ConcurrentHashMap<>();

        @Override
        public List<ChatMessage> getHistory(String conversationId) {
            return List.copyOf(histories.getOrDefault(conversationId, List.of()));
        }

        @Override
        public void addMessage(String conversationId, ChatMessage message) {
            histories.computeIfAbsent(conversationId, id -> new ArrayList<>()).add(message);
        }

        @Override
        public void clear(String conversationId) {
            histories.remove(conversationId);
        }

        @Override
        public int maxMessages() {
            return 20;
        }
    }

    @AiEndpoint(path = "/ai/stored")
    static final class Endpoint {

        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.complete();
        }
    }
}
