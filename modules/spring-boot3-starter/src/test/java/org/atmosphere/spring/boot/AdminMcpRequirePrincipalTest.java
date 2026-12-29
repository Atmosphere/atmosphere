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
package org.atmosphere.spring.boot;

import org.atmosphere.admin.AtmosphereAdmin;
import org.atmosphere.admin.ControlAuthorizer;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.BroadcasterFactory;
import org.atmosphere.mcp.registry.McpRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code atmosphere.admin.require-principal=false} closes the admin writes to
 * everyone, through the MCP write tools as over HTTP, and leaves the reads of
 * recorded content to the callers the HTTP reads admit.
 */
class AdminMcpRequirePrincipalTest {

    private static final Map<String, Object> UNAUTHORIZED = Map.of("error", "unauthorized");

    private AtmosphereAdmin admin;

    @Test
    void withoutItEveryWriteToolIsDenied() throws Exception {
        var registry = registry(false);

        for (var tool : new String[] {"atmosphere_broadcast", "atmosphere_disconnect_resource",
                "atmosphere_destroy_broadcaster", "atmosphere_cancel_task", "atmosphere_resume_run"}) {
            assertThat(call(registry, tool, "alice")).as(tool).isEqualTo(UNAUTHORIZED);
        }
        assertThat(call(registry, "atmosphere_audit_log", "alice")).isNotEqualTo(UNAUTHORIZED);
        assertThat(call(registry, "atmosphere_audit_log", null)).isEqualTo(UNAUTHORIZED);
    }

    @Test
    void withItAnAuthenticatedCallerWrites() throws Exception {
        var registry = registry(true);

        assertThat(call(registry, "atmosphere_broadcast", "alice")).isNotEqualTo(UNAUTHORIZED);
        assertThat(call(registry, "atmosphere_broadcast", null)).isEqualTo(UNAUTHORIZED);
    }

    /** An authorizer that admits everyone is not one the HTTP writes give an anonymous caller. */
    @Test
    void anAdminOpenedToEveryoneStillNeedsAPrincipal() throws Exception {
        var registry = registry(true);
        admin.setAuthorizer(ControlAuthorizer.ALLOW_ALL);

        assertThat(call(registry, "atmosphere_broadcast", null)).isEqualTo(UNAUTHORIZED);
        assertThat(call(registry, "atmosphere_broadcast", "alice")).isNotEqualTo(UNAUTHORIZED);
    }

    /** The admin and its bridge, wired as the starter does without a {@code ControlAuthorizer} bean. */
    private McpRegistry registry(boolean requirePrincipal) {
        var framework = mock(AtmosphereFramework.class);
        when(framework.getBroadcasterFactory()).thenReturn(mock(BroadcasterFactory.class));
        admin = new AtmosphereAdminAutoConfiguration().atmosphereAdmin(framework,
                new StaticListableBeanFactory().getBeanProvider(ControlAuthorizer.class), requirePrincipal);
        var properties = new AtmosphereProperties();
        properties.setAdminMcpWriteTools("true");
        var registry = new McpRegistry();
        new AtmosphereAdminAutoConfiguration.AdminMcpBridgeConfiguration()
                .atmosphereAdminMcpBridge(admin, registry, properties, null, null, new MockEnvironment());
        return registry;
    }

    private static Object call(McpRegistry registry, String tool, String principal) throws Exception {
        var handler = (McpRegistry.IdentityAwareToolHandler) registry.tools().get(tool).handler();
        return handler.execute(Map.of("broadcasterId", "/chat", "message", "hi"), principal);
    }
}
