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
import org.atmosphere.mcp.registry.McpRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.annotation.UserConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The admin MCP tools that return recorded content are gated by the starter as
 * the HTTP reads of the same content are: refused to a caller nobody
 * authenticated, and opened by
 * {@code atmosphere.admin.content-read-auth-required=false}.
 */
class AdminMcpContentReadAuthzTest {

    private static final Map<String, Object> UNAUTHORIZED = Map.of("error", "unauthorized");

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Application.class)
            .withConfiguration(UserConfigurations.of(
                    AtmosphereAdminAutoConfiguration.AdminMcpBridgeConfiguration.class));

    @ParameterizedTest
    @ValueSource(strings = {"atmosphere_audit_log", "atmosphere_query_journal", "atmosphere_list_tasks"})
    void contentIsReadByAnAuthenticatedCallerOnly(String tool) {
        runner.run(context -> {
            assertThat(call(context, tool, null)).isEqualTo(UNAUTHORIZED);
            assertThat(call(context, tool, "alice").toString()).contains("recorded content");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"atmosphere_audit_log", "atmosphere_query_journal", "atmosphere_list_tasks"})
    void theContentReadOptOutOpensThem(String tool) {
        runner.withPropertyValues("atmosphere.admin.content-read-auth-required=false").run(context ->
                assertThat(call(context, tool, null).toString()).contains("recorded content"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"atmosphere_audit_log", "atmosphere_query_journal", "atmosphere_list_tasks"})
    void theApplicationsAuthorizerDecides(String tool) {
        runner.withBean(ControlAuthorizer.class, () -> (action, target, principal) -> "admin".equals(principal))
                .run(context -> {
                    assertThat(call(context, tool, "alice")).isEqualTo(UNAUTHORIZED);
                    assertThat(call(context, tool, "admin").toString()).contains("recorded content");
                });
    }

    @Test
    void toolsThatReturnNoContentStayOpen() {
        runner.run(context ->
                assertThat(call(context, "atmosphere_list_interceptors", null)).isNotEqualTo(UNAUTHORIZED));
    }

    private static Object call(ApplicationContext context, String tool, String principal) throws Exception {
        var handler = context.getBean(McpRegistry.class).tools().get(tool).handler();
        return handler instanceof McpRegistry.IdentityAwareToolHandler aware
                ? aware.execute(Map.of(), principal) : handler.execute(Map.of());
    }

    @Configuration(proxyBeanMethods = false)
    static class Application {

        @Bean
        McpRegistry mcpRegistry() {
            return new McpRegistry();
        }

        @Bean
        AtmosphereProperties atmosphereProperties() {
            return new AtmosphereProperties();
        }

        @Bean
        AtmosphereAdmin atmosphereAdmin() {
            var admin = new AtmosphereAdmin(mock(AtmosphereFramework.class), 100);
            admin.auditLog().record("operator", "broadcast", "/chat", true, "recorded content");
            admin.setCoordinatorController(new Coordinators());
            admin.setTaskController(new Tasks());
            return admin;
        }
    }

    /** What {@code CoordinatorController} answers, for the bridge to find by name. */
    public static final class Coordinators {
        public List<Map<String, Object>> listCoordinators() {
            return List.of();
        }

        public List<Map<String, Object>> queryJournal(String coordinationId, String agent,
                                                      Instant since, Instant until, int limit) {
            return List.of(Map.of("message", "recorded content"));
        }
    }

    /** What {@code TaskController} answers, for the bridge to find by name. */
    public static final class Tasks {
        public List<Map<String, Object>> listTasks(String contextId) {
            return List.of(Map.of("message", "recorded content"));
        }
    }
}
