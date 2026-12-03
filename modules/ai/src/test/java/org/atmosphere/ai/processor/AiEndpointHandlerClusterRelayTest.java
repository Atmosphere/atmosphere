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

import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEnvironment;
import org.atmosphere.ai.AiInterceptor;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.approval.ClusterApprovalRelay;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterFactory;
import org.atmosphere.cpr.BroadcasterListener;
import org.atmosphere.cpr.FrameworkConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The cluster approval relay existed with no production caller: nothing ever
 * installed it, so an application could not turn "approve on any node" on and
 * an approval answered on another node was dropped. The AI endpoints now
 * install it for their own application from the request path, so the node that
 * parks an approval listens for answers relayed by the others.
 */
class AiEndpointHandlerClusterRelayTest {

    static class Endpoint {
        @Prompt
        public void onPrompt(String message) {
            // Not exercised: the request carries no prompt.
        }
    }

    private final List<AtmosphereFramework> frameworks = new ArrayList<>();

    @AfterEach
    void destroy() {
        frameworks.forEach(AtmosphereFramework::destroy);
    }

    private AtmosphereConfig application(List<BroadcasterListener> listeners, String relay) {
        var broadcaster = mock(Broadcaster.class);
        when(broadcaster.addBroadcasterListener(any())).thenAnswer(inv -> {
            listeners.add(inv.getArgument(0));
            return broadcaster;
        });
        when(broadcaster.removeBroadcasterListener(any())).thenAnswer(inv -> {
            listeners.remove((BroadcasterListener) inv.getArgument(0));
            return broadcaster;
        });
        var factory = mock(BroadcasterFactory.class);
        when(factory.lookup(eq(ClusterApprovalRelay.CHANNEL), anyBoolean())).thenReturn(broadcaster);
        var framework = new AtmosphereFramework();
        frameworks.add(framework);
        framework.setBroadcasterFactory(factory);
        AiEnvironment.create(framework.getAtmosphereConfig(),
                key -> AiConfig.APPROVAL_CLUSTER_RELAY_PROPERTY.equals(key) ? relay : null);
        return framework.getAtmosphereConfig();
    }

    /** A WebSocket frame with no prompt in it: the handler returns right after its setup. */
    private static AtmosphereResource emptyFrameOf(AtmosphereConfig config) {
        var request = mock(AtmosphereRequest.class);
        when(request.getMethod()).thenReturn("POST");
        when(request.getAttribute(FrameworkConfig.WEBSOCKET_MESSAGE)).thenReturn("true");
        when(request.body()).thenReturn(new AtmosphereRequestImpl.Body.EmptyBody());
        var resource = mock(AtmosphereResource.class);
        when(resource.getRequest()).thenReturn(request);
        when(resource.getAtmosphereConfig()).thenReturn(config);
        when(resource.uuid()).thenReturn("uuid-relay");
        return resource;
    }

    private static AiEndpointHandler handler() throws Exception {
        return new AiEndpointHandler(new Endpoint(), Endpoint.class.getMethod("onPrompt", String.class),
                30_000L, "", mock(AgentRuntime.class), List.<AiInterceptor>of());
    }

    @Test
    void aRequestInstallsTheRelayOfAnApplicationThatTurnsItOn() throws Exception {
        var listeners = new ArrayList<BroadcasterListener>();
        var config = application(listeners, "true");

        handler().onRequest(emptyFrameOf(config));

        // Counted before anything else looks the relay up: a lookup installs it too,
        // so only the listener the request registered can make this 1.
        assertEquals(1, listeners.size(),
                "a request reaching the AI endpoint must install the application's relay on the cluster channel");
    }

    @Test
    void aRequestInstallsNothingForAnApplicationThatLeavesItOff() throws Exception {
        var listeners = new ArrayList<BroadcasterListener>();
        var config = application(listeners, null);

        handler().onRequest(emptyFrameOf(config));

        assertEquals(0, listeners.size(), "an application that does not turn the relay on must not get one");
    }
}
