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
package org.atmosphere.container.version;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpSession;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.SendHandler;
import jakarta.websocket.SendResult;
import jakarta.websocket.Session;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpointConfig;
import org.atmosphere.cache.BroadcastMessage;
import org.atmosphere.container.JSR356Endpoint;
import org.atmosphere.cpr.AsyncIOInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterCache;
import org.atmosphere.cpr.BroadcasterConfig;
import org.atmosphere.websocket.WebSocketProcessor;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Vector;

import static org.atmosphere.cpr.ApplicationConfig.JSR356_MAPPING_PATH;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

public class JSR356WebSocketTest {

    private JSR356WebSocket webSocket;
    private Session session;
    private RemoteEndpoint.Async asyncRemoteEndpoint;
    private BroadcasterCache broadcasterCache;

    @BeforeEach
    public void setUp() throws Exception {
        session = mock(Session.class);
        when(session.isOpen()).thenReturn(true);
        when(session.getRequestURI()).thenReturn(URI.create("/"));

        asyncRemoteEndpoint = mock(RemoteEndpoint.Async.class);
        when(session.getAsyncRemote()).thenReturn(asyncRemoteEndpoint);
        webSocket = new JSR356WebSocket(session, new AtmosphereFramework().getAtmosphereConfig()) {
            @Override
            public boolean isOpen() {
                return true;
            }
        };
    }

    @Timeout(value = 1000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void test_semaphore_is_released_in_case_of_successful_write() throws Exception {
        mockWriteResult(new SendResult(session));

        webSocket.write("Hello");
        webSocket.write("Hello");

        verify(asyncRemoteEndpoint, times(2)).sendText(eq("Hello"), any(SendHandler.class));
    }

    @Timeout(value = 1000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void test_semaphore_is_released_in_case_of_failing_write() throws Exception {
        mockWriteResult(new SendResult(session, new RuntimeException("Fails")));

        webSocket.write("Hello");
        webSocket.write("Hello");

        verify(asyncRemoteEndpoint, times(2)).sendText(eq("Hello"), any(SendHandler.class));
    }

    @Timeout(value = 1000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void test_semaphore_is_released_in_case_of_NPE_in_getAsyncRemote() throws Exception {
        when(session.getAsyncRemote()).thenThrow(new NullPointerException()).thenReturn(asyncRemoteEndpoint);
        webSocket.write("Hello1");
        webSocket.write("Hello2");

        verify(asyncRemoteEndpoint).sendText(eq("Hello2"), any(SendHandler.class));
    }

    @Timeout(value = 1000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void test_semaphore_is_released_in_case_of_ERROR_in_getAsyncRemote() throws Exception {
        assertThrows(RuntimeException.class, () -> {
            when(session.getAsyncRemote()).thenThrow(new Error("Unexpected error")).thenReturn(asyncRemoteEndpoint);
            webSocket.write("Hello1");
            webSocket.write("Hello2");

            verify(asyncRemoteEndpoint).sendText(eq("Hello2"), any(SendHandler.class));
        });
    }

    @Timeout(value = 1000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void test_semaphore_is_released_in_case_of_RuntimeException_in_getAsyncRemote() throws Exception {
        assertThrows(RuntimeException.class, () -> {
            when(session.getAsyncRemote()).thenThrow(new IllegalArgumentException("Invalid argument")).thenReturn(asyncRemoteEndpoint);
            webSocket.write("Hello1");
            webSocket.write("Hello2");

            verify(asyncRemoteEndpoint).sendText(eq("Hello2"), any(SendHandler.class));
        });
    }

    @Timeout(value = 1000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void failedTextWriteCachesMessageBeforeInterceptors() throws Exception {
        AtmosphereResponse response = prepareLengthPrefixingWebSocket();
        mockWriteResult(new SendResult(session, new RuntimeException("Fails")));

        webSocket.write(response, "Hello");
        webSocket.write(response, "xHelloy".getBytes(StandardCharsets.UTF_8), 1, 5);

        verify(asyncRemoteEndpoint, times(2)).sendText(eq("5|Hello"), any(SendHandler.class));
        List<Object> cached = cachedMessages(2);
        assertEquals("Hello", cached.get(0));
        assertArrayEquals("Hello".getBytes(StandardCharsets.UTF_8), (byte[]) cached.get(1));
    }

    @Timeout(value = 1000, unit = TimeUnit.MILLISECONDS)
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void failedBinaryWriteCachesMessageBeforeInterceptors(boolean writeString) throws Exception {
        AtmosphereResponse response = prepareLengthPrefixingWebSocket();
        webSocket.binaryWrite(true);
        mockWriteResult(new SendResult(session, new RuntimeException("Fails")));

        if (writeString) {
            webSocket.write(response, "Hello");
        } else {
            webSocket.write(response, "xHelloy".getBytes(StandardCharsets.UTF_8), 1, 5);
        }

        byte[] framed = "5|Hello".getBytes(StandardCharsets.UTF_8);
        verify(asyncRemoteEndpoint).sendBinary(eq(ByteBuffer.wrap(framed)), any(SendHandler.class));
        Object cached = cachedMessages(1).get(0);
        if (writeString) {
            assertEquals("Hello", cached);
        } else {
            assertArrayEquals("Hello".getBytes(StandardCharsets.UTF_8), (byte[]) cached);
        }
    }

    @Timeout(value = 1000, unit = TimeUnit.MILLISECONDS)
    @Test
    public void failedDirectWriteAfterInterceptorWriteCachesItsOwnMessage() throws Exception {
        AtmosphereResponse response = prepareLengthPrefixingWebSocket();
        mockWriteResult(new SendResult(session, new RuntimeException("Fails")));

        webSocket.write(response, "Hello");
        webSocket.write("Other");

        assertEquals(List.of("Hello", "Other"), cachedMessages(2));
    }

    private AtmosphereResponse prepareLengthPrefixingWebSocket() {
        AtmosphereResponse response = AtmosphereResponseImpl.newInstance();
        response.setCharacterEncoding("UTF-8");

        broadcasterCache = mock(BroadcasterCache.class);
        BroadcasterConfig broadcasterConfig = mock(BroadcasterConfig.class);
        when(broadcasterConfig.getBroadcasterCache()).thenReturn(broadcasterCache);
        Broadcaster broadcaster = mock(Broadcaster.class);
        when(broadcaster.getID()).thenReturn("broadcaster");
        when(broadcaster.getBroadcasterConfig()).thenReturn(broadcasterConfig);
        AtmosphereResource resource = mock(AtmosphereResource.class);
        when(resource.uuid()).thenReturn("uuid");
        when(resource.getBroadcaster()).thenReturn(broadcaster);
        when(resource.getResponse()).thenReturn(response);
        webSocket.resource(resource);

        // Frames messages the way TrackMessageSizeInterceptor does
        webSocket.interceptor(new AsyncIOInterceptorAdapter() {
            @Override
            public byte[] transformPayload(AtmosphereResponse response, byte[] responseDraft, byte[] data) {
                String text = new String(responseDraft, StandardCharsets.UTF_8);
                return (text.length() + "|" + text).getBytes(StandardCharsets.UTF_8);
            }
        });
        return response;
    }

    private List<Object> cachedMessages(int count) {
        ArgumentCaptor<BroadcastMessage> message = ArgumentCaptor.forClass(BroadcastMessage.class);
        verify(broadcasterCache, timeout(500).times(count)).addToCache(eq("broadcaster"), eq("uuid"), message.capture());
        List<Object> messages = new ArrayList<>();
        for (BroadcastMessage m : message.getAllValues()) {
            messages.add(m.message());
        }
        return messages;
    }

    private void mockWriteResult(final SendResult sendResult) {
        Answer<Void> answer = new Answer<Void>() {
            @Override
            public Void answer(final InvocationOnMock invocationOnMock) throws Throwable {
                new Thread() {
                    @Override
                    public void run() {
                        ((SendHandler) invocationOnMock.getArguments()[1]).onResult(sendResult);
                    }
                }.start();
                return null;
            }
        };
        doAnswer(answer).when(asyncRemoteEndpoint).sendText(anyString(), any(SendHandler.class));
        doAnswer(answer).when(asyncRemoteEndpoint).sendBinary(any(ByteBuffer.class), any(SendHandler.class));
    }
    
    @Test
    public void testAttributePropagationFromHandshakeSessionToAtmosphereRequest() throws NoSuchFieldException, IllegalAccessException {
        HandshakeRequest mockHandshakeRequest = mock(HandshakeRequest.class);
        HttpSession mockHttpSession = mock(HttpSession.class);

        Map<String, Object> sessionAttributes = new HashMap<>();
        sessionAttributes.put("attribute1", "value1");
        sessionAttributes.put("attribute2", "value2");

        when(mockHandshakeRequest.getHttpSession()).thenReturn(mockHttpSession);
        when(mockHttpSession.getAttributeNames()).thenReturn(new Vector<>(sessionAttributes.keySet()).elements());
        when(mockHttpSession.getAttribute("attribute1")).thenReturn(sessionAttributes.get("attribute1"));
        when(mockHttpSession.getAttribute("attribute2")).thenReturn(sessionAttributes.get("attribute2"));

        EndpointConfig mockEndpointConfig = mock(EndpointConfig.class);
        when(mockEndpointConfig.getUserProperties()).thenReturn(new HashMap<String, Object>() {{
          put("handshakeRequest", mockHandshakeRequest);
        }});

        AtmosphereFramework mockFramework = mock(AtmosphereFramework.class);
        AtmosphereConfig mockConfig = mock(AtmosphereConfig.class);

        when(mockFramework.getAtmosphereConfig()).thenReturn(mockConfig);
        when(mockFramework.getServletContext()).thenReturn(mock(ServletContext.class));
        when(mockConfig.getInitParameter(JSR356_MAPPING_PATH)).thenReturn("/");
        when(mockConfig.getServletContext()).thenReturn(mock(ServletContext.class));

        WebSocketProcessor webSocketProcessor = mock(WebSocketProcessor.class);

        JSR356Endpoint endpoint = new JSR356Endpoint(mockFramework, webSocketProcessor);
        endpoint.handshakeRequest(mockHandshakeRequest);
        endpoint.onOpen(session, mockEndpointConfig);

        Field requestField = JSR356Endpoint.class.getDeclaredField("request");
        requestField.setAccessible(true);
        AtmosphereRequest request = (AtmosphereRequest) requestField.get(endpoint);

        Enumeration<String> attributeNames = request.getAttributeNames();
        while (attributeNames.hasMoreElements()) {
            String attributeName = attributeNames.nextElement();
            assertEquals(sessionAttributes.get(attributeName), request.getAttribute(attributeName), "Attribute value should match the value from the HttpSession");
        }
    }

    @Test
    public void testOnOpenWithNullHandshakeSession() throws IOException {
        Session mockSession = Mockito.mock(Session.class);
        HandshakeRequest mockHandshakeRequest = Mockito.mock(HandshakeRequest.class);
        ServerEndpointConfig mockConfig = Mockito.mock(ServerEndpointConfig.class);
        WebSocketProcessor mockProcessor = Mockito.mock(WebSocketProcessor.class);
        RemoteEndpoint.Async mockAsyncRemote = Mockito.mock(RemoteEndpoint.Async.class);

        AtmosphereFramework mockFramework = mock(AtmosphereFramework.class);
        AtmosphereConfig mockAtmosphereConfig = mock(AtmosphereConfig.class);

        when(mockProcessor.handshake(Mockito.any(AtmosphereRequest.class))).thenReturn(true);
        when(mockFramework.getAtmosphereConfig()).thenReturn(mockAtmosphereConfig);
        when(mockFramework.getServletContext()).thenReturn(mock(ServletContext.class));
        when(mockAtmosphereConfig.getInitParameter(JSR356_MAPPING_PATH)).thenReturn("/");
        when(mockAtmosphereConfig.getServletContext()).thenReturn(mock(ServletContext.class));
        when(mockFramework.getAtmosphereConfig()).thenReturn(mockAtmosphereConfig);
        when(mockFramework.getServletContext()).thenReturn(mock(ServletContext.class));
        when(mockAtmosphereConfig.getInitParameter(JSR356_MAPPING_PATH)).thenReturn("/");
        when(mockAtmosphereConfig.getServletContext()).thenReturn(mock(ServletContext.class));

        JSR356Endpoint endpoint = new JSR356Endpoint(mockFramework, mockProcessor);

        when(mockSession.getAsyncRemote()).thenReturn(mockAsyncRemote);
        when(mockSession.isOpen()).thenReturn(true);
        when(mockSession.getRequestURI()).thenReturn(URI.create("/"));

        when(mockHandshakeRequest.getHttpSession()).thenReturn(null);
        when(mockHandshakeRequest.getHeaders()).thenReturn(Collections.emptyMap());

        endpoint.handshakeRequest(mockHandshakeRequest);

        endpoint.onOpen(mockSession, mockConfig);

        verify(mockSession, never()).close(Mockito.any());
    }

    @Test
    public void testSecureRequestPropertyPropagated() throws NoSuchFieldException, IllegalAccessException {
        Session mockSession = Mockito.mock(Session.class);
        HttpSession mockHttpSession = mock(HttpSession.class);
        HandshakeRequest mockHandshakeRequest = Mockito.mock(HandshakeRequest.class);
        ServerEndpointConfig mockConfig = Mockito.mock(ServerEndpointConfig.class);
        WebSocketProcessor mockProcessor = Mockito.mock(WebSocketProcessor.class);
        RemoteEndpoint.Async mockAsyncRemote = Mockito.mock(RemoteEndpoint.Async.class);

        AtmosphereFramework mockFramework = mock(AtmosphereFramework.class);
        AtmosphereConfig mockAtmosphereConfig = mock(AtmosphereConfig.class);

        when(mockProcessor.handshake(Mockito.any(AtmosphereRequest.class))).thenReturn(true);
        when(mockFramework.getAtmosphereConfig()).thenReturn(mockAtmosphereConfig);
        when(mockFramework.getServletContext()).thenReturn(mock(ServletContext.class));
        when(mockAtmosphereConfig.getInitParameter(JSR356_MAPPING_PATH)).thenReturn("/");
        when(mockAtmosphereConfig.getServletContext()).thenReturn(mock(ServletContext.class));
        when(mockFramework.getAtmosphereConfig()).thenReturn(mockAtmosphereConfig);
        when(mockFramework.getServletContext()).thenReturn(mock(ServletContext.class));
        when(mockAtmosphereConfig.getInitParameter(JSR356_MAPPING_PATH)).thenReturn("/");
        when(mockAtmosphereConfig.getServletContext()).thenReturn(mock(ServletContext.class));

        Map<String, Object> sessionAttributes = new HashMap<>();
        sessionAttributes.put("attribute1", "value1");
        sessionAttributes.put("attribute2", "value2");

        when(mockHandshakeRequest.getHttpSession()).thenReturn(mockHttpSession);
        when(mockHttpSession.getAttributeNames()).thenReturn(new Vector<>(sessionAttributes.keySet()).elements());
        when(mockHttpSession.getAttribute("attribute1")).thenReturn(sessionAttributes.get("attribute1"));
        when(mockHttpSession.getAttribute("attribute2")).thenReturn(sessionAttributes.get("attribute2"));

        JSR356Endpoint endpoint = new JSR356Endpoint(mockFramework, mockProcessor);

        when(mockSession.getAsyncRemote()).thenReturn(mockAsyncRemote);
        when(mockSession.isOpen()).thenReturn(true);
        when(mockSession.getRequestURI()).thenReturn(URI.create("/"));
        when(mockSession.isSecure()).thenReturn(true);

        when(mockHandshakeRequest.getHttpSession()).thenReturn(mockHttpSession);
        when(mockHandshakeRequest.getHeaders()).thenReturn(Collections.emptyMap());

        endpoint.handshakeRequest(mockHandshakeRequest);

        endpoint.onOpen(mockSession, mockConfig);

        Field requestField = JSR356Endpoint.class.getDeclaredField("request");
        requestField.setAccessible(true);
        AtmosphereRequest request = (AtmosphereRequest) requestField.get(endpoint);

        assertTrue(request.isSecure());
    }
}
