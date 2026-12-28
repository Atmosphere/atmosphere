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
package org.atmosphere.agent.processor;

import org.atmosphere.agent.command.CommandRegistry;
import org.atmosphere.agent.command.CommandRouter;
import org.atmosphere.agent.session.AgentSessionRegistry;
import org.atmosphere.ai.processor.AiEndpointHandler;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceEventListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The admin session listing shows the connections the endpoint admitted: a
 * refused one neither replaces nor ends the entry of the id's holder, and a
 * replaced one does not end the entry of the connection that took its place.
 */
class AgentSessionListingTest {

    private static final String AGENT = "listed-agent";
    private static final String ID = "listed-client";

    private final AgentSessionRegistry registry = AgentSessionRegistry.instance();
    private final AiEndpointHandler delegate = mock(AiEndpointHandler.class);
    private AgentHandler handler;
    private Consumer<AtmosphereResource> accepted;

    @BeforeEach
    @SuppressWarnings("unchecked") // Mockito's captor takes the raw class of a generic type
    void setUp() {
        registry.sessionEnded(ID);
        handler = new AgentHandler(delegate, new CommandRouter(new CommandRegistry(), new Object()), null, null);
        handler.setAgentName(AGENT);
        var listener = ArgumentCaptor.forClass(Consumer.class);
        verify(delegate).onAcceptedMessage(listener.capture());
        accepted = listener.getValue();
    }

    @AfterEach
    void tearDown() {
        registry.sessionEnded(ID);
    }

    @Test
    void aRefusedConnectionLeavesTheHoldersEntry() throws Exception {
        connect(AtmosphereResource.TRANSPORT.WEBSOCKET);
        accepted.accept(connection(AtmosphereResource.TRANSPORT.WEBSOCKET));
        var holder = only();

        // What the endpoint does to a connection it refuses: a new id, closed.
        var refused = connection(AtmosphereResource.TRANSPORT.SSE);
        doAnswer(call -> {
            when(refused.uuid()).thenReturn("renewed");
            when(refused.isSuspended()).thenReturn(false);
            return null;
        }).when(delegate).onRequest(refused);
        handler.onRequest(refused);
        listenerOf(refused).onClose(mock(AtmosphereResourceEvent.class));

        assertEquals(holder, only());
        assertEquals(1, only().messageCount());
    }

    @Test
    void theDepartureOfAReplacedConnectionLeavesTheLiveEntry() throws Exception {
        var first = connect(AtmosphereResource.TRANSPORT.WEBSOCKET);
        var second = connect(AtmosphereResource.TRANSPORT.WEBSOCKET);

        listenerOf(first).onClose(mock(AtmosphereResourceEvent.class));
        assertEquals(1, registry.sessionCount(AGENT));

        listenerOf(second).onClose(mock(AtmosphereResourceEvent.class));
        assertEquals(0, registry.sessionCount(AGENT));
    }

    @Test
    void aPollingClientKeepsItsSessionBetweenPolls() throws Exception {
        var poll = connect(AtmosphereResource.TRANSPORT.LONG_POLLING);
        accepted.accept(poll);
        var started = only().startTime();
        listenerOf(poll).onResume(mock(AtmosphereResourceEvent.class));
        assertEquals(1, registry.sessionCount(AGENT), "the client is between two polls");

        connect(AtmosphereResource.TRANSPORT.LONG_POLLING);
        assertEquals(started, only().startTime());
        assertEquals(1, only().messageCount());
    }

    @Test
    void aResumedStreamEndsItsEntry() throws Exception {
        var stream = connect(AtmosphereResource.TRANSPORT.SSE);
        listenerOf(stream).onResume(mock(AtmosphereResourceEvent.class));
        assertEquals(0, registry.sessionCount(AGENT));
    }

    @Test
    void aMessageThatOnlyNamesTheIdIsNotCounted() throws Exception {
        connect(AtmosphereResource.TRANSPORT.WEBSOCKET);
        var post = connection(AtmosphereResource.TRANSPORT.AJAX);
        when(post.getRequest().getMethod()).thenReturn("POST");
        when(post.getRequest().body()).thenReturn(
                new org.atmosphere.cpr.AtmosphereRequestImpl.Body.StringBody("hello"));

        // The endpoint answers it and reports nothing.
        doNothing().when(delegate).onRequest(any());
        handler.onRequest(post);

        verify(delegate).onRequest(post);
        assertEquals(0, only().messageCount());
    }

    private AtmosphereResource connect(AtmosphereResource.TRANSPORT transport) throws Exception {
        var connection = connection(transport);
        handler.onRequest(connection);
        return connection;
    }

    private static AtmosphereResource connection(AtmosphereResource.TRANSPORT transport) {
        var resource = mock(AtmosphereResource.class);
        var request = mock(AtmosphereRequest.class);
        when(request.getMethod()).thenReturn("GET");
        when(resource.getRequest()).thenReturn(request);
        when(resource.uuid()).thenReturn(ID);
        when(resource.getAtmosphereConfig()).thenReturn(mock(AtmosphereConfig.class));
        when(resource.transport()).thenReturn(transport);
        when(resource.isSuspended()).thenReturn(true);
        return resource;
    }

    private static AtmosphereResourceEventListener listenerOf(AtmosphereResource resource) {
        var listener = ArgumentCaptor.forClass(AtmosphereResourceEventListener.class);
        verify(resource).addEventListener(listener.capture());
        return listener.getValue();
    }

    private AgentSessionRegistry.SessionInfo only() {
        var sessions = registry.sessionsForAgent(AGENT);
        assertTrue(sessions.size() == 1, () -> "expected one session: " + sessions);
        return sessions.getFirst();
    }
}
