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
package org.atmosphere.quarkus.admin.deployment;

import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URL;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * On {@code quarkus.atmosphere.container=vertx}, with
 * {@code atmosphere.admin.http-read-auth-required} on, the admin events
 * go to the callers that may read the HTTP admin API, over a started application.
 */
public class AdminEventStreamVertxTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .setForcedDependencies(AdminEventStreamClient.userStore())
            .withApplicationRoot(jar -> jar.addClasses(AdminEventStreamVertxTest.class, AdminEventStreamClient.class))
            .overrideConfigKey("quarkus.http.test-port", "0")
            .overrideConfigKey("quarkus.atmosphere.container", "vertx")
            .overrideConfigKey("atmosphere.admin.http-read-auth-required", "true")
            .overrideConfigKey("atmosphere.admin.auth.token", "admin-token")
            .overrideConfigKey("atmosphere.admin.required-role", "operator")
            .overrideConfigKey("quarkus.http.auth.basic", "true")
            .overrideConfigKey("quarkus.security.users.embedded.enabled", "true")
            .overrideConfigKey("quarkus.security.users.embedded.plain-text", "true")
            .overrideConfigKey("quarkus.security.users.embedded.users.olga", "secret")
            .overrideConfigKey("quarkus.security.users.embedded.roles.olga", "operator")
            .overrideConfigKey("quarkus.security.users.embedded.users.bob", "secret")
            .overrideConfigKey("quarkus.security.users.embedded.roles.bob", "user");

    @TestHTTPResource("/")
    URL base;

    @Test
    public void onlyACallerThatMayReadTheAdminApiIsServed() throws Exception {
        var stream = new AdminEventStreamClient(base);
        try {
            stream.assertRefused(Map.of(), "");
            stream.assertRefused(Map.of(), "?" + AdminEventStreamClient.TOKEN + "=wrong");
            stream.assertServed(Map.of(), "?" + AdminEventStreamClient.TOKEN + "=admin-token");
            stream.assertServed(Map.of(AdminEventStreamClient.TOKEN, "admin-token"), "");
            // In turn, so that what one handshake was granted would reach the next.
            for (var round = 0; round < 3; round++) {
                stream.assertServed(AdminEventStreamClient.basic("olga"), "");
                stream.assertRefused(AdminEventStreamClient.basic("bob"), "");
            }
            for (var transport : List.of("sse", "streaming", "long-polling")) {
                assertEquals(401, stream.status(transport, Map.of()), transport);
                assertEquals(403, stream.status(transport, AdminEventStreamClient.basic("bob")), transport);
            }
        } finally {
            stream.stop();
        }
    }
}
