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
package org.atmosphere.mcp.runtime;

import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.mcp.registry.McpRegistry;
import org.atmosphere.websocket.WebSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Which session the end of a WebSocket ends: the one that socket created, never
 * one it shares a tracking id with or only named.
 */
class McpWebSocketStreamTest {

    private final McpHandler handler = new McpHandler(new McpProtocolHandler("test-server", "1.0.0",
            new McpRegistry(), mock(AtmosphereConfig.class)));

    @AfterEach
    void tearDown() {
        handler.destroy();
    }

    @Test
    void theEndOfASocketLeavesTheSessionOfAnotherUnderTheSameTrackingId() throws Exception {
        var first = socket("shared-id", null);
        var firstSession = initialize(first);
        var second = socket("shared-id", null);
        var secondSession = initialize(second);
        assertEquals(2, handler.webSocketStreamCount(), "each socket is the stream of its own session");

        end(first);

        assertTrue(firstSession.isClosed());
        assertFalse(secondSession.isClosed(), "the other socket's session must stay open");
        assertTrue(secondSession.hasStream());
        assertTrue(handler.sessions().containsKey(secondSession.sessionId()));
        assertEquals(1, handler.webSocketStreamCount());
    }

    @Test
    void theEndOfASocketThatOnlyNamedASessionLeavesIt() throws Exception {
        var creator = socket("creator", null);
        var session = initialize(creator);
        var follower = socket("follower", session.sessionId());
        when(follower.getRequest().getMethod()).thenReturn("GET");
        handler.onRequest(follower);

        end(follower);

        assertFalse(session.isClosed(), "a socket that named a session did not create it");
        end(creator);
        assertTrue(session.isClosed());
    }

    @Test
    void aTerminatedSessionLeavesNoStreamBehind() throws Exception {
        var session = initialize(socket("terminated", null));
        var delete = socket("other", session.sessionId());
        when(delete.getRequest().getMethod()).thenReturn("DELETE");

        handler.onRequest(delete);

        assertTrue(session.isClosed());
        assertEquals(0, handler.webSocketStreamCount());
    }

    private McpSession initialize(AtmosphereResource socket) throws Exception {
        handler.onRequest(socket);
        return (McpSession) socket.getRequest().getAttribute(McpSession.ATTRIBUTE_KEY);
    }

    /** An HTTP client that offers {@code Upgrade: h2c} is given the WEBSOCKET transport. */
    @Test
    void anHttpRequestThatReadsAsAWebSocketGetsNoStream() throws Exception {
        var post = socket("client", null);
        post.getRequest().setAttribute(WebSocket.WEBSOCKET_SUSPEND, null);

        handler.onRequest(post);

        assertEquals(1, handler.sessions().size());
        assertEquals(0, handler.webSocketStreamCount());
    }

    private void end(AtmosphereResource socket) throws Exception {
        var event = mock(AtmosphereResourceEvent.class);
        when(event.getResource()).thenReturn(socket);
        when(event.isCancelled()).thenReturn(true);
        handler.onStateChange(event);
    }

    /** A WebSocket whose next request is an {@code initialize} frame. */
    private static AtmosphereResource socket(String uuid, String sessionId) throws Exception {
        var resource = mock(AtmosphereResource.class);
        var request = mock(AtmosphereRequest.class);
        var response = mock(AtmosphereResponse.class);
        when(resource.uuid()).thenReturn(uuid);
        when(resource.transport()).thenReturn(AtmosphereResource.TRANSPORT.WEBSOCKET);
        when(resource.getRequest()).thenReturn(request);
        when(resource.getResponse()).thenReturn(response);
        when(response.getWriter()).thenReturn(new PrintWriter(new StringWriter()));
        when(request.getMethod()).thenReturn("POST");
        when(request.getHeader(McpSession.SESSION_ID_HEADER)).thenReturn(sessionId);
        when(request.getReader()).thenReturn(new BufferedReader(new StringReader("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
                    "protocolVersion":"2025-03-26",
                    "clientInfo":{"name":"test","version":"1.0"}
                }}""")));
        var attributes = new HashMap<String, Object>();
        attributes.put(WebSocket.WEBSOCKET_SUSPEND, true);
        doAnswer(inv -> attributes.put(inv.getArgument(0), inv.getArgument(1)))
                .when(request).setAttribute(anyString(), any());
        when(request.getAttribute(anyString())).thenAnswer(inv -> attributes.get(inv.getArgument(0, String.class)));
        return resource;
    }
}
