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
import org.atmosphere.auth.TokenValidator;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.interceptor.AuthInterceptor;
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
import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The admin MCP tools that change something or return recorded content ask a
 * caller the container authenticated for {@code atmosphere.admin.required-role},
 * as the HTTP writes and gated reads do, and one whose token the HTTP admin does
 * not accept. Each call goes through the MCP
 * protocol handler, which has the request the role is read from.
 */
class AdminMcpRequiredRoleTest {

    private static final String LACKS_ROLE = "caller lacks required role";

    /** The configuration of the endpoint that authenticates a request and runs its call. */
    private final AtmosphereConfig config = mock(AtmosphereConfig.class);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AdminMcpContentReadAuthzTest.Application.class)
            .withConfiguration(UserConfigurations.of(
                    AtmosphereAdminAutoConfiguration.AdminMcpBridgeConfiguration.class))
            .withPropertyValues("atmosphere.admin.required-role=admin");

    @ParameterizedTest
    @ValueSource(strings = {"atmosphere_audit_log", "atmosphere_query_journal", "atmosphere_list_tasks"})
    void recordedContentIsReadWithTheRoleOrATokenOfTheValidatorBean(String tool) {
        runner.withBean(TokenValidator.class, UserTokens::new).run(context -> {
            assertThat(call(context, tool, signedIn("alice", false)))
                    .contains(LACKS_ROLE).doesNotContain("recorded content");
            assertThat(call(context, tool, signedIn("alice", true))).contains("recorded content");
            assertThat(call(context, tool, withToken("operator"))).contains("recorded content");
            assertThat(call(context, tool, mock(AtmosphereRequest.class))).contains("unauthorized");
        });
    }

    /** The HTTP admin validates tokens with the bean only: it accepts none here. */
    @ParameterizedTest
    @ValueSource(strings = {"atmosphere_audit_log", "atmosphere_query_journal", "atmosphere_list_tasks"})
    void withoutAValidatorBeanATokenDoesNotStandInForTheRole(String tool) {
        runner.run(context -> {
            assertThat(call(context, tool, withToken("bob")))
                    .contains(LACKS_ROLE).doesNotContain("recorded content");
            assertThat(call(context, tool, withBearerToken("bob", UserTokens.class)))
                    .contains(LACKS_ROLE).doesNotContain("recorded content");
        });
        runner.withPropertyValues("atmosphere.admin.required-role=").run(context ->
                assertThat(call(context, tool, withBearerToken("bob", UserTokens.class)))
                        .contains("recorded content"));
    }

    @Test
    void aBearerTokenStandsInForTheRoleWhenItsValidatorIsTheBeans() {
        runner.withBean(TokenValidator.class, OperatorTokens::new).run(context -> {
            assertThat(call(context, "atmosphere_audit_log", withBearerToken("bob", UserTokens.class)))
                    .contains(LACKS_ROLE).doesNotContain("recorded content");
            assertThat(call(context, "atmosphere_audit_log", withBearerToken("operator", OperatorTokens.class)))
                    .contains("recorded content");
        });
    }

    /** An application can sign its users in with one validator, and its operators with the bean. */
    @Test
    void aTokenAnInterceptorAcceptedStandsInForTheRoleWhenItsValidatorIsTheBeans() {
        var bean = new OperatorTokens();
        runner.withBean(TokenValidator.class, () -> bean).run(context -> {
            assertThat(call(context, "atmosphere_audit_log", withInterceptedToken("bob", new UserTokens())))
                    .contains(LACKS_ROLE).doesNotContain("recorded content");
            assertThat(call(context, "atmosphere_audit_log", withInterceptedToken("operator", bean)))
                    .contains("recorded content");
        });
    }

    /** One class can validate the tokens of two populations, each with its own issuer or key. */
    @Test
    void aTokenAnotherValidatorOfTheBeansClassAcceptedDoesNotStandInForTheRole() {
        runner.withBean(TokenValidator.class, () -> new Issuer("operator")).run(context -> {
            assertThat(call(context, "atmosphere_audit_log", withInterceptedToken("bob", new Issuer("bob"))))
                    .contains(LACKS_ROLE).doesNotContain("recorded content");
            // The HTTP admin takes that token, whoever validated it here.
            assertThat(call(context, "atmosphere_audit_log", withInterceptedToken("operator", new Issuer("operator"))))
                    .contains("recorded content");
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

    /** As the admin README says: that gate is over HTTP only. */
    @Test
    void theGeneralHttpReadGateDoesNotApplyToTheTools() {
        var gated = runner.withPropertyValues("atmosphere.admin.http-read-auth-required=true");
        gated.run(context -> {
            assertThat(call(context, "atmosphere_list_interceptors", signedIn("alice", false)))
                    .contains("result").doesNotContain(LACKS_ROLE);
            assertThat(call(context, "atmosphere_audit_log", signedIn("alice", false))).contains(LACKS_ROLE);
        });
        gated.withPropertyValues("atmosphere.admin.content-read-auth-required=false").run(context ->
                assertThat(call(context, "atmosphere_audit_log", mock(AtmosphereRequest.class)))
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

    @Test
    void aWriteToolIsRunForATokenOfTheValidatorBeanOnly() {
        var arguments = "\"broadcasterId\":\"/chat\"";
        writeTools().run(context -> assertThat(call(context, "atmosphere_destroy_broadcaster",
                withBearerToken("bob", UserTokens.class), arguments)).contains(LACKS_ROLE));
        writeTools().withBean(TokenValidator.class, UserTokens::new)
                .withBean(ControlAuthorizer.class, () -> ControlAuthorizer.REQUIRE_PRINCIPAL).run(context ->
                assertThat(call(context, "atmosphere_destroy_broadcaster",
                        withBearerToken("bob", UserTokens.class), arguments))
                        .doesNotContain(LACKS_ROLE).contains("success"));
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

    /** A request whose bearer token the MCP endpoint is to validate with the class its init-param names. */
    private AtmosphereRequest withBearerToken(String name, Class<? extends TokenValidator> validator) {
        var request = mock(AtmosphereRequest.class);
        var attributes = new HashMap<String, Object>();
        doAnswer(set -> attributes.put(set.getArgument(0), set.getArgument(1)))
                .when(request).setAttribute(anyString(), any());
        doAnswer(get -> attributes.get(get.<String>getArgument(0))).when(request).getAttribute(anyString());
        when(request.getHeader("Authorization")).thenReturn("Bearer " + name);
        when(config.getInitParameter(ApplicationConfig.AUTH_TOKEN_VALIDATOR)).thenReturn(validator.getName());
        return request;
    }

    /** A request an {@code AuthInterceptor} built with {@code validator} let through. */
    private static AtmosphereRequest withInterceptedToken(String name, TokenValidator validator) {
        var request = mock(AtmosphereRequest.class);
        var attributes = new HashMap<String, Object>();
        doAnswer(set -> attributes.put(set.getArgument(0), set.getArgument(1)))
                .when(request).setAttribute(anyString(), any());
        when(request.getHeader(HeaderConfig.X_ATMOSPHERE_AUTH)).thenReturn(name);
        var resource = mock(AtmosphereResourceImpl.class);
        when(resource.getRequest()).thenReturn(request);
        when(resource.getRequest(false)).thenReturn(request);
        when(resource.getResponse()).thenReturn(mock(AtmosphereResponse.class));
        when(resource.uuid()).thenReturn("intercepted");
        assertThat(new AuthInterceptor(validator).inspect(resource)).isEqualTo(Action.CONTINUE);
        attributes.forEach((key, value) -> when(request.getAttribute(key)).thenReturn(value));
        return request;
    }

    /** Accepts every token, as the caller of that name. */
    public static class UserTokens implements TokenValidator {
        @Override
        public Result validate(String token) {
            return new Valid(token);
        }
    }

    private record Issuer(String accepted) implements TokenValidator {
        @Override
        public Result validate(String token) {
            return accepted.equals(token) ? new Valid(token) : new Invalid("another issuer's");
        }
    }

    /** Another validator, which accepts one token. */
    public static class OperatorTokens implements TokenValidator {
        @Override
        public Result validate(String token) {
            return "operator".equals(token) ? new Valid(token) : new Invalid("unknown token");
        }
    }

    private String call(ApplicationContext context, String tool, AtmosphereRequest request) {
        return call(context, tool, request, "");
    }

    private String call(ApplicationContext context, String tool, AtmosphereRequest request, String arguments) {
        var session = new McpSession();
        session.markInitialized();
        when(request.getAttribute(McpSession.ATTRIBUTE_KEY)).thenReturn(session);
        var resource = mock(AtmosphereResource.class);
        when(resource.getRequest()).thenReturn(request);
        when(resource.uuid()).thenReturn("role-test");
        var handler = new McpProtocolHandler("test", "1.0", context.getBean(McpRegistry.class), config);
        if (request.getHeader("Authorization") != null) {
            assertThat(handler.authorization().authenticate(request)).isTrue();
        }
        return handler
                .handleMessage(resource, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{"
                        + "\"name\":\"" + tool + "\",\"arguments\":{" + arguments + "}}}");
    }
}
