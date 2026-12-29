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
package org.atmosphere.mcp;

import org.atmosphere.auth.TokenValidator;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.mcp.registry.McpRegistry;
import org.atmosphere.mcp.runtime.McpHandler;
import org.atmosphere.mcp.runtime.McpProtocolHandler;
import org.atmosphere.mcp.runtime.McpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.Principal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A tool that asks for a role is refused to a caller the container
 * authenticated without it, to one a token authenticated when the tool does not
 * exempt it, and to no other, on every way a call reaches a tool
 * (a plain call, a task-augmented call, a stateless call).
 */
class McpRoleGatedToolTest {

    private static final String STATELESS = """
            ,"_meta":{
              "io.modelcontextprotocol/protocolVersion":"2026-07-28",
              "io.modelcontextprotocol/clientInfo":{"name":"c","version":"1"}
            }""";

    private final LinkedBlockingQueue<String> outcomes = new LinkedBlockingQueue<>();
    private String requiredRole = "admin";
    private BiPredicate<TokenValidator, String> tokenExemption;
    private McpRegistry registry;
    private McpProtocolHandler handler;
    private AtmosphereRequest request;
    private AtmosphereResource resource;

    @BeforeEach
    void setUp() {
        registry = new McpRegistry();
        registry.registerTool("gated", "Asks for a role", List.of(), new McpRegistry.RoleGatedToolHandler() {
            @Override
            public String requiredRole() {
                return requiredRole;
            }

            @Override
            public boolean exemptsTokenCaller(TokenValidator validator, String token) {
                return tokenExemption != null ? tokenExemption.test(validator, token)
                        : McpRegistry.RoleGatedToolHandler.super.exemptsTokenCaller(validator, token);
            }

            @Override
            public Object execute(Map<String, Object> arguments, String principal) {
                outcomes.add("ran for " + principal);
                return "ok";
            }

            @Override
            public Object refuse(Map<String, Object> arguments, String principal, String role) {
                outcomes.add("refused " + principal + " without " + role);
                return "no";
            }
        });
        handler = new McpProtocolHandler("test", "1.0", registry, mock(AtmosphereConfig.class));
        resource = mock(AtmosphereResource.class);
        request = mock(AtmosphereRequest.class);
        var session = new McpSession();
        session.markInitialized();
        when(request.getAttribute(McpSession.ATTRIBUTE_KEY)).thenReturn(session);
        when(resource.getRequest()).thenReturn(request);
        when(resource.uuid()).thenReturn("role-test");
    }

    /** A WebSocket's container is asked for the roles during its handshake only: it has to know them then. */
    @Test
    void theHandshakesOfItsApplicationAskForTheRoleUntilTheEndpointIsDestroyed() {
        var framework = new org.atmosphere.cpr.AtmosphereFramework();
        var tools = new McpRegistry();
        var endpoint = new McpHandler(new McpProtocolHandler(
                "test", "1.0", tools, framework.getAtmosphereConfig()));
        try {
            assertEquals(List.of(), askedAtAHandshake(framework));
            // The admin registers its tools after the endpoint was built.
            tools.registerTool("gated", "Asks for a role", List.of(),
                    registry.tool("gated").orElseThrow().handler());
            tools.registerTool("open", "Asks for none", args -> "ok");
            assertEquals(List.of("admin"), askedAtAHandshake(framework));
            requiredRole = " ";
            assertEquals(List.of(), askedAtAHandshake(framework));
            requiredRole = "operator";
            assertEquals(List.of("operator"), askedAtAHandshake(framework));
        } finally {
            endpoint.destroy();
        }
        assertEquals(List.of(), askedAtAHandshake(framework));
    }

    /** One tool that cannot say its role took the roles of all the others off every WebSocket. */
    @Test
    void aToolThatCannotSayItsRoleDoesNotTakeTheOthersDown() {
        var tools = new McpRegistry();
        var gated = registry.tool("gated").orElseThrow().handler();
        tools.registerTool("before", "Asks for a role", List.of(), gated);
        tools.registerTool("broken", "Cannot say", List.of(), new McpRegistry.RoleGatedToolHandler() {
            @Override
            public String requiredRole() {
                throw new IllegalStateException("no configuration");
            }

            @Override
            public Object execute(Map<String, Object> arguments, String principal) {
                return "ran";
            }

            @Override
            public Object refuse(Map<String, Object> arguments, String principal, String role) {
                return "no";
            }
        });
        tools.registerTool("after", "Asks for a role", List.of(), gated);

        assertEquals(java.util.Set.of("admin"), tools.requiredRoles());
    }

    private static List<String> askedAtAHandshake(org.atmosphere.cpr.AtmosphereFramework framework) {
        var asked = new java.util.ArrayList<String>();
        framework.getAtmosphereConfig().handshakeRoles().grantedTo(() -> "alice", asked::add);
        return asked;
    }

    private void signIn() {
        Principal alice = () -> "alice";
        when(request.getUserPrincipal()).thenReturn(alice);
    }

    private String call(String extraParams) throws Exception {
        var response = handler.handleMessage(resource,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{"
                        + "\"name\":\"gated\",\"arguments\":{}" + extraParams + "}}");
        var outcome = outcomes.poll(5, TimeUnit.SECONDS);
        return outcome != null ? outcome : "neither ran nor refused: " + response;
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"task\":{}", STATELESS})
    void aContainerCallerNeedsTheRole(String params) throws Exception {
        signIn();
        assertEquals("refused alice without admin", call(params));

        when(request.isUserInRole("admin")).thenReturn(true);
        assertEquals("ran for alice", call(params));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"task\":{}", STATELESS})
    void aTokenCallerIsNotAskedForIt(String params) throws Exception {
        Principal token = () -> "operator";
        when(request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL)).thenReturn(token);
        assertEquals("ran for operator", call(params));

        // Nor when the container knows the caller too.
        signIn();
        assertEquals("ran for alice", call(params));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"task\":{}", STATELESS})
    void aTokenCallerTheToolDoesNotExemptNeedsTheRole(String params) throws Exception {
        tokenExemption = (validator, token) -> false;
        Principal token = () -> "bob";
        when(request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL)).thenReturn(token);
        assertEquals("refused bob without admin", call(params));

        requiredRole = null;
        assertEquals("ran for bob", call(params));
        requiredRole = "admin";

        // One the container knows too, with the role, has what is asked for.
        signIn();
        when(request.isUserInRole("admin")).thenReturn(true);
        assertEquals("ran for alice", call(params));
    }

    /** The tool learns the bearer token, and which validator accepted it, of a caller the endpoint validated itself. */
    @Test
    void theValidatorOfABearerTokenIsToldToTheTool() throws Exception {
        var asked = new ArrayList<String>();
        tokenExemption = (validator, token) -> {
            asked.add(validator.getClass().getSimpleName() + " " + token);
            return true;
        };
        var attributes = new HashMap<String, Object>();
        doAnswer(set -> attributes.put(set.getArgument(0), set.getArgument(1)))
                .when(request).setAttribute(anyString(), any());
        when(request.getHeader("Authorization")).thenReturn("Bearer bob");
        // Not the token the caller was authenticated with.
        when(request.getHeader(HeaderConfig.X_ATMOSPHERE_AUTH)).thenReturn("junk");
        var config = mock(AtmosphereConfig.class);
        when(config.getInitParameter(ApplicationConfig.AUTH_TOKEN_VALIDATOR))
                .thenReturn(AnyToken.class.getName());
        handler = new McpProtocolHandler("test", "1.0", registry, config);
        assertTrue(handler.authorization().authenticate(request));
        attributes.forEach((name, value) -> when(request.getAttribute(name)).thenReturn(value));

        assertEquals("ran for bob", call(""));
        assertEquals(List.of("AnyToken bob"), asked);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"task\":{}", STATELESS})
    void aTokenThatCannotBeCheckedDoesNotStandInForTheRole(String params) throws Exception {
        tokenExemption = (validator, token) -> {
            throw new IllegalStateException("no key");
        };
        Principal token = () -> "bob";
        when(request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL)).thenReturn(token);
        assertEquals("refused bob without admin", call(params));
    }

    @Test
    void theTokenOfAnInterceptorIsReadWhereTheApplicationPutsIt() throws Exception {
        var asked = new ArrayList<String>();
        tokenExemption = (validator, token) -> asked.add(token);
        var config = mock(AtmosphereConfig.class);
        when(config.getInitParameter(ApplicationConfig.AUTH_TOKEN_QUERY_PARAM)).thenReturn("tok");
        handler = new McpProtocolHandler("test", "1.0", registry, config);
        Principal token = () -> "bob";
        when(request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL)).thenReturn(token);
        when(request.getParameter("tok")).thenReturn("from-the-query");

        assertEquals("ran for bob", call(""));
        assertEquals(List.of("from-the-query"), asked);
    }

    /** Accepts every token, as the caller of that name. */
    public static final class AnyToken implements TokenValidator {
        @Override
        public Result validate(String token) {
            return new Valid(token);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"task\":{}", STATELESS})
    void anAnonymousCallerIsLeftToTheTool(String params) throws Exception {
        assertEquals("ran for null", call(params));
    }

    /** As the request of a WebSocket frame may answer. */
    @ParameterizedTest
    @ValueSource(strings = {"", ",\"task\":{}", STATELESS})
    void aRoleThatCannotBeAskedForIsMissing(String params) throws Exception {
        signIn();
        when(request.isUserInRole("admin")).thenThrow(new UnsupportedOperationException());
        assertEquals("refused alice without admin", call(params));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void noRoleIsAskedForWhenNoneIsConfigured(String none) throws Exception {
        signIn();
        requiredRole = none;
        assertEquals("ran for alice", call(""));
    }
}
