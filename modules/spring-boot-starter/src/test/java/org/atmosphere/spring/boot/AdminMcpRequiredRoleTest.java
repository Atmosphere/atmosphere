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
import org.atmosphere.admin.ControlAuditLog;
import org.atmosphere.admin.ControlAuthorizer;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.mcp.registry.McpRegistry;
import org.atmosphere.mcp.runtime.McpProtocolHandler;
import org.atmosphere.mcp.runtime.McpSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.annotation.UserConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;

import java.security.Principal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The admin MCP tools that change something or return recorded content ask a
 * caller the container authenticated for {@code atmosphere.admin.required-role},
 * as the HTTP writes and gated reads do. Each call goes through the MCP
 * protocol handler, which has the request the role is read from.
 */
class AdminMcpRequiredRoleTest {

    private static final String LACKS_ROLE = "caller lacks required role";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AdminMcpContentReadAuthzTest.Application.class)
            .withConfiguration(UserConfigurations.of(
                    AtmosphereAdminAutoConfiguration.AdminMcpBridgeConfiguration.class))
            .withPropertyValues("atmosphere.admin.required-role=admin");

    @ParameterizedTest
    @ValueSource(strings = {"atmosphere_audit_log", "atmosphere_query_journal", "atmosphere_list_tasks"})
    void recordedContentIsReadWithTheRoleOrAToken(String tool) {
        runner.run(context -> {
            assertThat(call(context, tool, signedIn("alice", false)))
                    .contains(LACKS_ROLE).doesNotContain("recorded content");
            assertThat(call(context, tool, signedIn("alice", true))).contains("recorded content");
            assertThat(call(context, tool, withToken("operator"))).contains("recorded content");
            assertThat(call(context, tool, mock(AtmosphereRequest.class))).contains("unauthorized");
        });
    }

    @Test
    void theRoleIsAskedBesideTheApplicationsAuthorizer() {
        runner.withBean(ControlAuthorizer.class, () -> ControlAuthorizer.REQUIRE_PRINCIPAL).run(context ->
                assertThat(call(context, "atmosphere_audit_log", signedIn("alice", false))).contains(LACKS_ROLE));
    }

    @Test
    void contentOpenedToEveryoneAsksForNoRole() {
        runner.withPropertyValues("atmosphere.admin.content-read-auth-required=false").run(context ->
                assertThat(call(context, "atmosphere_audit_log", signedIn("alice", false)))
                        .contains("recorded content"));
    }

    @Test
    void everyWriteToolAsksForTheRole() {
        writeTools().run(context -> {
            var registry = context.getBean(McpRegistry.class);
            assertThat(registry.tools()).containsKeys("atmosphere_broadcast", "atmosphere_disconnect_resource",
                    "atmosphere_destroy_broadcaster", "atmosphere_cancel_task", "atmosphere_resume_run");
            for (var tool : registry.tools().values()) {
                var gated = tool.handler() instanceof McpRegistry.RoleGatedToolHandler;
                assertThat(gated).as(tool.name()).isEqualTo(
                        tool.handler() instanceof McpRegistry.IdentityAwareToolHandler);
            }
            var arguments = "\"broadcasterId\":\"/chat\"";
            assertThat(call(context, "atmosphere_destroy_broadcaster", signedIn("alice", false), arguments))
                    .contains(LACKS_ROLE);
            assertThat(context.getBean(AtmosphereAdmin.class).auditLog().entries())
                    .filteredOn(entry -> "alice".equals(entry.principal()))
                    .extracting(ControlAuditLog.AuditEntry::action, ControlAuditLog.AuditEntry::target)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple("destroy_broadcaster.denied.role", "/chat"));
        });
    }

    private ApplicationContextRunner writeTools() {
        return runner.withInitializer(context -> context.addBeanFactoryPostProcessor(factory ->
                factory.addBeanPostProcessor(new org.springframework.beans.factory.config.BeanPostProcessor() {
                    @Override
                    public Object postProcessAfterInitialization(Object bean, String name) {
                        if (bean instanceof AtmosphereProperties properties) {
                            properties.setAdminMcpWriteTools("true");
                        }
                        return bean;
                    }
                })));
    }

    private static AtmosphereRequest signedIn(String name, boolean hasRole) {
        var request = mock(AtmosphereRequest.class);
        Principal principal = () -> name;
        when(request.getUserPrincipal()).thenReturn(principal);
        when(request.isUserInRole("admin")).thenReturn(hasRole);
        return request;
    }

    private static AtmosphereRequest withToken(String name) {
        var request = mock(AtmosphereRequest.class);
        Principal principal = () -> name;
        when(request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL)).thenReturn(principal);
        return request;
    }

    private static String call(ApplicationContext context, String tool, AtmosphereRequest request) {
        return call(context, tool, request, "");
    }

    private static String call(ApplicationContext context, String tool, AtmosphereRequest request, String arguments) {
        var session = new McpSession();
        session.markInitialized();
        when(request.getAttribute(McpSession.ATTRIBUTE_KEY)).thenReturn(session);
        var resource = mock(AtmosphereResource.class);
        when(resource.getRequest()).thenReturn(request);
        when(resource.uuid()).thenReturn("role-test");
        return new McpProtocolHandler("test", "1.0", context.getBean(McpRegistry.class), mock(AtmosphereConfig.class))
                .handleMessage(resource, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{"
                        + "\"name\":\"" + tool + "\",\"arguments\":{" + arguments + "}}}");
    }
}
