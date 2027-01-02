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
package org.atmosphere.interceptor;

import org.atmosphere.config.managed.ManagedServiceInterceptor;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AsynchronousProcessor;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.room.RoomProtocolInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** An interceptor that throws has its request refused: what a client sends, or leaves out, must not make one throw. */
class InterceptorClientInputTest {

    private AtmosphereFramework framework;

    @BeforeEach
    void setUp() {
        framework = new AtmosphereFramework();
        framework.addInitParameter(ApplicationConfig.WEBSOCKET_SUPPRESS_JSR356, "true");
        framework.setAsyncSupport(new AsynchronousProcessor(framework.getAtmosphereConfig()) {
            @Override
            public Action service(AtmosphereRequest req, AtmosphereResponse res) {
                return Action.CONTINUE;
            }
        });
        framework.init();
    }

    @AfterEach
    void tearDown() {
        framework.destroy();
    }

    private <T extends AtmosphereInterceptor> T configured(T interceptor) {
        interceptor.configure(framework.getAtmosphereConfig());
        return interceptor;
    }

    private AtmosphereResource resource(AtmosphereRequest request) {
        var resource = new AtmosphereResourceImpl();
        resource.initialize(framework.getAtmosphereConfig(), framework.getBroadcasterFactory().lookup("/a", true),
                request, AtmosphereResponseImpl.newInstance(request), framework.getAsyncSupport(), null);
        return resource;
    }

    private static AtmosphereRequest.Builder request(Map<String, String> headers) {
        return new AtmosphereRequestImpl.Builder().method("GET").pathInfo("/a").headers(new HashMap<>(headers));
    }

    @Test
    void parametersTheContainerCannotDecodeCarryNoMessageId() {
        var container = new jakarta.servlet.http.HttpServletRequestWrapper(AtmosphereRequestImpl.newInstance()) {
            @Override
            public String getParameter(String name) {
                throw new IllegalArgumentException("Unable to parse URI query");
            }

            @Override
            public Map<String, String[]> getParameterMap() {
                throw new IllegalArgumentException("Unable to parse URI query");
            }
        };
        var request = request(Map.of()).request(container).build();
        assertThrows(IllegalArgumentException.class, () -> request.getParameter("a"));

        assertEquals(Action.CONTINUE, configured(new MessageAckInterceptor()).inspect(resource(request)));
    }

    @Test
    void aVersionWithoutAnyPartIsTooOld() {
        var resource = resource(request(Map.of(HeaderConfig.X_ATMOSPHERE_TRACKING_ID, "0",
                HeaderConfig.X_ATMO_PROTOCOL, "true", HeaderConfig.X_ATMOSPHERE_FRAMEWORK, "-")).build());

        assertEquals(Action.CANCELLED, configured(new JavaScriptProtocol()).inspect(resource));
        assertEquals(501, resource.getResponse().getStatus());
    }

    @Test
    void aPollOfAClientWithoutASuspendedResponseGoesOn() {
        var resource = resource(request(Map.of(
                HeaderConfig.X_ATMOSPHERE_TRANSPORT, HeaderConfig.POLLING_TRANSPORT)).build());

        assertEquals(Action.CONTINUE, configured(new SimpleRestInterceptor()).inspect(resource));
    }

    @Test
    void aRestMessageMayNameAShorterPathThanItsConnection() throws Exception {
        var connection = request(Map.of()).requestURI("/rest/connection").requestURL("http://h/rest/connection").build();
        var rest = configured(new SimpleRestInterceptor());

        assertEquals("http://h/rest/a", rest.createAtmosphereRequest(connection,
                "{\"id\": \"1\", \"path\": \"/rest/a\"}").getRequestURL().toString());
        assertEquals("http://h/rest/connection/topic", rest.createAtmosphereRequest(connection,
                "{\"id\": \"2\", \"path\": \"/rest/connection/topic\"}").getRequestURL().toString());
    }

    @Test
    void aRestMessageWithoutAnIdIsMalformed() {
        var rest = configured(new SimpleRestInterceptor());
        assertThrows(IOException.class,
                () -> rest.createAtmosphereRequest(request(Map.of()).build(), "{\"path\": \"/rest/a\"}"));
    }

    @Test
    void aMessageOfAWebSocketNoAtmosphereHandlerMapsGoesOn() {
        assertEquals(Action.CONTINUE,
                configured(new ManagedServiceInterceptor()).inspect(resource(request(Map.of()).build())));
    }

    @Test
    void aRoomMessageWhoseConnectionEndedMeanwhileIsConsumed() {
        var request = request(Map.of()).method("POST")
                .body("{\"type\":\"direct\",\"room\":\"lobby\",\"targetId\":\"nobody\",\"data\":\"hello\"}").build();
        var ended = new AtmosphereResourceImpl() {
            @Override
            public AtmosphereResponse getResponse() {
                if (framework.getAtmosphereConfig().properties().containsKey("ended")) {
                    throw new IllegalStateException("Response object no longer valid. This object has been cancelled");
                }
                return super.getResponse();
            }
        };
        ended.initialize(framework.getAtmosphereConfig(), framework.getBroadcasterFactory().lookup("/a", true),
                request, AtmosphereResponseImpl.newInstance(request), framework.getAsyncSupport(), null);
        var rooms = configured(new RoomProtocolInterceptor());
        framework.getAtmosphereConfig().properties().put("ended", true);

        assertEquals(Action.CANCELLED, rooms.inspect(ended));
    }
}
