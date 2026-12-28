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

import org.atmosphere.spring.boot.AtmosphereCheckpointEndpoint;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The checkpoint controller under a path prefix: with
 * {@code atmosphere.admin.http-read-auth-required=true}, the gate its reads
 * are under, an anonymous list is refused after routing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = AdminControllersUnderAPrefixHttpTest.TestApp.class,
        properties = {"atmosphere.packages=org.atmosphere.adminreadgateprefix",
                "atmosphere.admin.http-read-auth-required=true"})
class AdminCheckpointsUnderAPrefixHttpTest {

    @LocalServerPort
    private int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Test
    void theCheckpointListUnderThePrefixIsRefusedToAnAnonymousCaller() throws Exception {
        var path = "/v1/api/admin/checkpoints";
        assertEquals(AtmosphereCheckpointEndpoint.class, AdminControllersUnderAPrefixHttpTest.controllerOf(handlerMapping, path));

        assertEquals(401, AdminControllersUnderAPrefixHttpTest.get(port, path, null).statusCode());
        assertEquals(401, AdminControllersUnderAPrefixHttpTest.get(port, path, "bad").statusCode());
        assertEquals(200, AdminControllersUnderAPrefixHttpTest.get(port, path, "good").statusCode());
    }
}
