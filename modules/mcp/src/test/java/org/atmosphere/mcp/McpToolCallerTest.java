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

import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.mcp.registry.McpRegistry;
import org.atmosphere.mcp.runtime.McpProtocolHandler;
import org.atmosphere.mcp.runtime.McpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A tool handler that asks who called it is given the caller of the
 * {@code tools/call}: its principal and the roles and permissions its request
 * carries, the same on every way a call reaches a tool (a plain call, a
 * task-augmented call, a stateless call).
 */
class McpToolCallerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String STATELESS_META = """
            ,"_meta":{
              "io.modelcontextprotocol/protocolVersion":"2026-07-28",
              "io.modelcontextprotocol/clientInfo":{"name":"c","version":"1"}
            }""";

    private final LinkedBlockingQueue<McpRegistry.Caller> callers = new LinkedBlockingQueue<>();
    private McpProtocolHandler handler;
    private AtmosphereRequest request;
    private AtmosphereResource resource;

    @BeforeEach
    void setUp() {
        var registry = new McpRegistry();
        registry.registerTool("whoami", "Reports its caller", List.of(),
                (McpRegistry.CallerAwareToolHandler) (args, caller) -> {
                    callers.add(caller);
                    return "ok";
                });
        handler = new McpProtocolHandler("test", "1.0", registry, mock(AtmosphereConfig.class));
        resource = mock(AtmosphereResource.class);
        request = mock(AtmosphereRequest.class);
        var session = new McpSession();
        session.markInitialized();
        when(request.getAttribute(McpSession.ATTRIBUTE_KEY)).thenReturn(session);
        when(resource.getRequest()).thenReturn(request);
        when(resource.uuid()).thenReturn("caller-test");
    }

    private void authenticate(String name, Object roles, Object permissions) {
        Principal principal = () -> name;
        when(request.getUserPrincipal()).thenReturn(principal);
        when(request.getAttribute("ai.userRoles")).thenReturn(roles);
        when(request.getAttribute("ai.userPermissions")).thenReturn(permissions);
    }

    private McpRegistry.Caller callerOf(String extraParams) throws Exception {
        var response = handler.handleMessage(resource,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{"
                        + "\"name\":\"whoami\",\"arguments\":{}" + extraParams + "}}");
        assertNotNull(MAPPER.readTree(response).get("result"), response);
        var caller = callers.poll(5, TimeUnit.SECONDS);
        assertNotNull(caller, "the tool did not run: " + response);
        return caller;
    }

    @Test
    void aPlainCallCarriesItsCaller() throws Exception {
        authenticate("alice", Set.of("admin"), "users:delete, users:read");

        var caller = callerOf("");

        assertEquals("alice", caller.principal());
        assertEquals(Set.of("admin"), caller.roles());
        assertEquals(Set.of("users:delete", "users:read"), caller.permissions());
    }

    @Test
    void aTaskAugmentedCallCarriesTheCallerOfTheRequestThatCreatedIt() throws Exception {
        authenticate("alice", List.of("admin"), null);

        var caller = callerOf(",\"task\":{}");

        assertEquals(new McpRegistry.Caller("alice", Set.of("admin"), Set.of()), caller);
    }

    @Test
    void aStatelessCallCarriesItsCaller() throws Exception {
        authenticate("alice", Set.of("admin"), Set.of("users:delete"));

        var caller = callerOf(STATELESS_META);

        assertEquals(new McpRegistry.Caller("alice", Set.of("admin"), Set.of("users:delete")), caller);
    }

    @Test
    void aCallerWhoseRequestCarriesNoRolesHasNone() throws Exception {
        for (var params : List.of("", ",\"task\":{}", STATELESS_META)) {
            var caller = callerOf(params);

            assertNull(caller.principal(), params);
            assertEquals(Set.of(), caller.roles(), params);
            assertEquals(Set.of(), caller.permissions(), params);
        }
    }

    /**
     * The principal Atmosphere's token authentication publishes is the caller,
     * behind the container's own and before {@code ai.userId}.
     */
    @Test
    void aCallerAuthenticatedByATokenIsNamed() throws Exception {
        Principal token = () -> "token-user";
        when(request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL)).thenReturn(token);
        when(request.getAttribute("ai.userId")).thenReturn("pipeline-user");

        for (var params : List.of("", ",\"task\":{}", STATELESS_META)) {
            assertEquals("token-user", callerOf(params).principal(), params);
        }

        authenticate("alice", null, null);
        assertEquals("alice", callerOf("").principal());
    }

    /** What the call itself says about roles is not where they come from. */
    @Test
    void rolesNamedInTheCallAreIgnored() throws Exception {
        var caller = callerOf(",\"_meta\":{\"ai.userRoles\":[\"admin\"]},\"ai.userRoles\":[\"admin\"]");

        assertEquals(Set.of(), caller.roles());
    }

    @Test
    void aHandlerThatDoesNotAskIsCalledAsBefore() throws Exception {
        var registry = new McpRegistry();
        var seen = new LinkedBlockingQueue<Map<String, Object>>();
        registry.registerTool("plain", "Plain tool", List.of(), args -> {
            seen.add(args);
            return "ok";
        });
        var plain = new McpProtocolHandler("test", "1.0", registry, mock(AtmosphereConfig.class));

        plain.handleMessage(resource,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"plain\",\"arguments\":{}}}");

        assertNotNull(seen.poll(5, TimeUnit.SECONDS));
    }
}
