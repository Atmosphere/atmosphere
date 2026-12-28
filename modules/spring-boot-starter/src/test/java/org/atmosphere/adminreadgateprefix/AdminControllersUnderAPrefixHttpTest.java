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
package org.atmosphere.adminreadgateprefix;

import org.atmosphere.auth.TokenValidator;
import org.atmosphere.checkpoint.CheckpointStore;
import org.atmosphere.checkpoint.InMemoryCheckpointStore;
import org.atmosphere.spring.boot.AtmosphereAgentWorkspaceEndpoint;
import org.atmosphere.spring.boot.AtmosphereCheckpointEndpoint;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.HandlerTypePredicate;
import org.springframework.web.servlet.config.annotation.PathMatchConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.Principal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The admin controllers other than the main one, served under a path prefix
 * from a running server: the workspace controller and the checkpoint
 * controller are admin controllers too, and the gate after routing applies to
 * their reads. Each case first checks which controller the request reaches,
 * so a refusal is the gate's and not a missing route's.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = AdminControllersUnderAPrefixHttpTest.TestApp.class,
        properties = {"atmosphere.packages=org.atmosphere.adminreadgateprefix",
                "atmosphere.admin.http-read-auth-required=true"})
class AdminControllersUnderAPrefixHttpTest {

    @LocalServerPort
    private int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Test
    void aWorkspaceFileReadUnderThePrefixIsRefusedToAnAnonymousCaller() throws Exception {
        var path = "/v1/api/admin/agents/shop/files/content";
        assertEquals(AtmosphereAgentWorkspaceEndpoint.class, controllerOf(path));

        var anonymous = get(path + "?path=a.txt", null);
        assertEquals(401, anonymous.statusCode());
        assertTrue(anonymous.body().contains("atmosphere.admin.workspace-read-auth-required"), anonymous.body());
        assertEquals(401, get(path + "?path=a.txt", "bad").statusCode());
        assertNotEquals(401, get(path + "?path=a.txt", "good").statusCode(), "a reader with a valid token passes");
    }

    @Test
    void theCheckpointListUnderThePrefixIsRefusedToAnAnonymousCaller() throws Exception {
        var path = "/v1/api/admin/checkpoints";
        assertEquals(AtmosphereCheckpointEndpoint.class, controllerOf(path));

        assertEquals(401, get(path, null).statusCode());
        assertEquals(401, get(path, "bad").statusCode());
        assertEquals(200, get(path, "good").statusCode());
    }

    /** The controller a GET of {@code path} is routed to. */
    private Class<?> controllerOf(String path) throws Exception {
        var chain = handlerMapping.getHandler(new MockHttpServletRequest("GET", path));
        assertNotNull(chain, path + " is routed");
        return assertInstanceOf(HandlerMethod.class, chain.getHandler()).getBeanType();
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        if (token != null) {
            request.header("X-Atmosphere-Auth", token);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @SpringBootApplication
    static class TestApp {

        @Bean
        TokenValidator tokenValidator() {
            Principal alice = () -> "alice";
            return token -> "good".equals(token)
                    ? new TokenValidator.Valid(alice, Map.of())
                    : new TokenValidator.Invalid("bad token");
        }

        @Bean
        CheckpointStore checkpointStore() {
            return new InMemoryCheckpointStore();
        }

        @Bean
        WebMvcConfigurer controllersUnderAPrefix() {
            return new WebMvcConfigurer() {
                @Override
                public void configurePathMatch(PathMatchConfigurer configurer) {
                    configurer.addPathPrefix("/v1", HandlerTypePredicate.forAnnotation(RestController.class));
                }
            };
        }
    }
}
