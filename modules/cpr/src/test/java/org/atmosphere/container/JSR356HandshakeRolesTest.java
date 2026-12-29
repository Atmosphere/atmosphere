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
package org.atmosphere.container;

import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.Session;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpointConfig;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AsynchronousProcessor;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a WebSocket's request answers {@code isUserInRole} with: the roles the
 * container granted its caller while the handshake was negotiated, whichever
 * way round the container calls the configurator, and nobody else's.
 */
class JSR356HandshakeRolesTest {

    private AtmosphereFramework framework;

    @BeforeEach
    void start() throws Exception {
        framework = framework();
    }

    @AfterEach
    void stop() {
        framework.destroy();
    }

    /** The configurators, and the order in which a container calls each. */
    enum Container {
        MODIFY_FIRST {
            @Override
            JSR356Endpoint connect(ServerEndpointConfig.Configurator c, Caller caller) throws Exception {
                c.modifyHandshake(null, caller.request, null);
                caller.over.set(true);
                return c.getEndpointInstance(JSR356Endpoint.class);
            }
        },
        ENDPOINT_FIRST {
            @Override
            JSR356Endpoint connect(ServerEndpointConfig.Configurator c, Caller caller) throws Exception {
                var endpoint = c.getEndpointInstance(JSR356Endpoint.class);
                c.modifyHandshake(null, caller.request, null);
                caller.over.set(true);
                return endpoint;
            }
        },
        QUARKUS {
            @Override
            ServerEndpointConfig.Configurator configurator(AtmosphereFramework framework) {
                return new JSR356AsyncSupport.QuarkusAtmosphereConfigurator(framework);
            }

            @Override
            JSR356Endpoint connect(ServerEndpointConfig.Configurator c, Caller caller) throws Exception {
                return MODIFY_FIRST.connect(c, caller);
            }
        };

        ServerEndpointConfig.Configurator configurator(AtmosphereFramework framework) {
            return new JSR356AsyncSupport.AtmosphereConfigurator(framework);
        }

        abstract JSR356Endpoint connect(ServerEndpointConfig.Configurator c, Caller caller) throws Exception;
    }

    /** A handshake that, like Tomcat's, refuses to be asked for a role once it is over. */
    private static final class Caller {
        private final Principal principal;
        private final AtomicBoolean over = new AtomicBoolean();
        private final List<String> asked = new CopyOnWriteArrayList<>();
        private final HandshakeRequest request = mock(HandshakeRequest.class);

        private Caller(String name, String... roles) {
            principal = name == null ? null : () -> name;
            when(request.getHeaders()).thenReturn(Map.of());
            when(request.getUserPrincipal()).thenReturn(principal);
            when(request.isUserInRole(anyString())).thenAnswer(call -> {
                if (over.get()) {
                    throw new IllegalStateException("the handshake is over");
                }
                asked.add(call.getArgument(0));
                return List.of(roles).contains(call.<String>getArgument(0));
            });
        }
    }

    @ParameterizedTest
    @EnumSource(Container.class)
    void aConnectionHasTheRolesOfItsOwnHandshake(Container container) throws Exception {
        framework.getAtmosphereConfig().handshakeRoles().register(() -> List.of("operator", "auditor"));
        var configurator = container.configurator(framework);

        var olga = new Caller("olga", "operator", "unregistered");
        var hers = open(container.connect(configurator, olga), olga.principal);
        var bob = new Caller("bob");
        var his = open(container.connect(configurator, bob), bob.principal);
        var nobody = new Caller(null, "operator");
        var anonymous = open(container.connect(configurator, nobody), null);

        assertTrue(hers.isUserInRole("operator"));
        assertFalse(hers.isUserInRole("auditor"), "a role she lacks");
        assertFalse(hers.isUserInRole("unregistered"), "a role the container was not asked for");
        assertFalse(hers.isUserInRole(null));
        assertFalse(his.isUserInRole("operator"), "the role of the handshake before");
        assertFalse(anonymous.isUserInRole("operator"), "no principal, no role");
        assertEquals(List.of(), nobody.asked, "and none is asked for");

        // A message's request wraps the handshake's.
        assertTrue(new AtmosphereRequestImpl.Builder().request(hers).build().isUserInRole("operator"));
        assertFalse(new AtmosphereRequestImpl.Builder().request(his).build().isUserInRole("operator"));
        // So does the in-memory copy of it.
        assertTrue(AtmosphereRequestImpl.cloneRequest(hers, true, false, false, false).isUserInRole("operator"));
        assertFalse(AtmosphereRequestImpl.cloneRequest(his, true, false, false, false).isUserInRole("operator"));
    }

    /** One that failed between the two calls leaves its request where the next handshake looks. */
    @Test
    void aFailedHandshakeLeavesNoRoleToTheNext() throws Exception {
        framework.getAtmosphereConfig().handshakeRoles().register(() -> List.of("operator"));
        var configurator = Container.MODIFY_FIRST.configurator(framework);
        configurator.modifyHandshake(null, new Caller("olga", "operator").request, null);

        var bob = new Caller("bob");
        assertFalse(open(Container.MODIFY_FIRST.connect(configurator, bob), bob.principal).isUserInRole("operator"));

        // Even handed the wrong one, a session answers for its own caller only.
        configurator.modifyHandshake(null, new Caller("olga", "operator").request, null);
        var stale = configurator.getEndpointInstance(JSR356Endpoint.class);
        assertFalse(open(stale, bob.principal).isUserInRole("operator"));
        configurator.modifyHandshake(null, new Caller("olga", "operator").request, null);
        assertFalse(open(configurator.getEndpointInstance(JSR356Endpoint.class), null).isUserInRole("operator"));
    }

    @ParameterizedTest
    @EnumSource(Container.class)
    void aContainerThatCannotBeAskedGrantsNothing(Container container) throws Exception {
        framework.getAtmosphereConfig().handshakeRoles().register(() -> List.of("operator"));
        var configurator = container.configurator(framework);

        var throwing = new Caller("olga", "operator");
        throwing.over.set(true);
        assertFalse(open(container.connect(configurator, throwing), throwing.principal).isUserInRole("operator"));

        var unknown = new Caller("olga", "operator");
        when(unknown.request.getUserPrincipal()).thenThrow(new IllegalStateException("no"));
        assertFalse(open(container.connect(configurator, unknown), unknown.principal).isUserInRole("operator"));
    }

    @Test
    void theRolesAreReadAtEachHandshakeUntilTheirOwnerWithdrawsThem() throws Exception {
        var roles = new CopyOnWriteArrayList<String>();
        var registration = framework.getAtmosphereConfig().handshakeRoles().register(() -> roles);
        assertEquals(List.of(), asked(framework));
        roles.addAll(List.of("operator", " ", "operator"));
        assertEquals(List.of("operator"), asked(framework));
        registration.close();
        registration.close();
        assertEquals(List.of(), asked(framework));
    }

    @Test
    void anApplicationAsksForItsOwnRolesUntilItIsDestroyed() throws Exception {
        var other = framework();
        try {
            other.getAtmosphereConfig().handshakeRoles().register(() -> List.of("operator"));
            assertEquals(List.of(), asked(framework));
            assertEquals(List.of("operator"), asked(other));
        } finally {
            other.destroy();
        }
        assertEquals(List.of(), asked(other));
    }

    @Test
    void oneBrokenRegistrationDoesNotTakeTheOthersDown() throws Exception {
        var handshakeRoles = framework.getAtmosphereConfig().handshakeRoles();
        handshakeRoles.register(() -> {
            throw new IllegalStateException("broken");
        });
        handshakeRoles.register(() -> null);
        handshakeRoles.register(() -> List.of("operator"));
        assertEquals(List.of("operator"), asked(framework));
    }

    @Test
    void aHandshakeAsksForABoundedNumberOfRoles() throws Exception {
        var handshakeRoles = framework.getAtmosphereConfig().handshakeRoles();
        handshakeRoles.register(() -> java.util.stream.IntStream.range(0, 500).mapToObj(i -> "r" + i).toList());
        assertEquals(64, asked(framework).size());

        for (var i = 0; i < 1_023; i++) {
            handshakeRoles.register(Set::of);
        }
        // One too many: not taken, and withdrawing it is harmless.
        handshakeRoles.register(() -> List.of("operator")).close();
        assertEquals(64, asked(framework).size());
    }

    private static List<String> asked(AtmosphereFramework framework) {
        var caller = new Caller("olga");
        framework.getAtmosphereConfig().handshakeRoles().grantedTo(caller.principal, caller.request::isUserInRole);
        return caller.asked;
    }

    private static AtmosphereFramework framework() throws Exception {
        var framework = new AtmosphereFramework();
        framework.addInitParameter(ApplicationConfig.JSR356_MAPPING_PATH, "/");
        framework.setAsyncSupport(mock(AsynchronousProcessor.class));
        var config = mock(ServletConfig.class);
        when(config.getInitParameterNames()).thenReturn(java.util.Collections.emptyEnumeration());
        var context = mock(ServletContext.class);
        when(context.getContextPath()).thenReturn("");
        when(config.getServletContext()).thenReturn(context);
        framework.init(config);
        return framework;
    }

    private static AtmosphereRequest open(JSR356Endpoint endpoint, Principal caller) throws Exception {
        var session = mock(Session.class);
        when(session.isOpen()).thenReturn(true);
        when(session.getAsyncRemote()).thenReturn(mock(RemoteEndpoint.Async.class));
        when(session.getRequestURI()).thenReturn(URI.create("/chat"));
        when(session.getUserPrincipal()).thenReturn(caller);
        endpoint.onOpen(session, mock(EndpointConfig.class));
        var field = JSR356Endpoint.class.getDeclaredField("request");
        field.setAccessible(true);
        return (AtmosphereRequest) field.get(endpoint);
    }
}
