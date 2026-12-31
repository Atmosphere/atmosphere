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
import org.atmosphere.ai.governance.DenyListPolicy;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.PolicyContext;
import org.atmosphere.ai.governance.PolicyDecision;
import org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The admin API answers for the policies the application installed, as on Spring Boot 4. */
public class GovernanceCheckTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClass(GovernanceCheckTest.class)
                    .addAsResource(new StringAsset(Registered.class.getName()),
                            "META-INF/services/" + GovernancePolicy.class.getName()))
            .overrideConfigKey("quarkus.http.test-port", "0");

    @TestHTTPResource("/api/admin/governance/")
    URL governance;

    @Test
    public void aGatewayIsToldWhatThePoliciesDeny() throws Exception {
        LazyAtmosphereConfigurator.getFramework().getAtmosphereConfig().properties()
                .put(GovernancePolicy.POLICIES_PROPERTY, List.of(new DenyListPolicy("no-drop", "DROP TABLE")));

        var denied = check("please drop table users");
        assertTrue(denied.contains("\"allowed\":false"), denied);
        assertTrue(denied.contains("\"matched_policy\":\"no-drop\""), denied);
        var allowed = check("hello");
        assertTrue(allowed.contains("\"allowed\":true"), allowed);

        assertTrue(send(request("policies").GET()).contains("no-drop"));
        assertFalse(send(request("owasp").GET()).contains("\"total_rows\":0"));
    }

    @Test
    public void aPolicyRegisteredAsAServiceIsAnsweredFor() throws Exception {
        var denied = check("a word nobody may say: xyzzy");
        assertTrue(denied.contains("\"allowed\":false"), denied);
        assertTrue(denied.contains("\"matched_policy\":\"registered\""), denied);
        assertTrue(send(request("policies").GET()).contains("registered"));
    }

    /** Registered in {@code META-INF/services}, as an application without Spring does. */
    public static class Registered implements GovernancePolicy {

        private final GovernancePolicy words = new DenyListPolicy("registered", "xyzzy");

        @Override
        public String name() {
            return words.name();
        }

        @Override
        public String source() {
            return words.source();
        }

        @Override
        public String version() {
            return words.version();
        }

        @Override
        public PolicyDecision evaluate(PolicyContext context) {
            return words.evaluate(context);
        }
    }

    private String check(String message) throws Exception {
        return send(request("check").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"agent_id\":\"a\",\"action\":\"chat\",\"context\":{\"message\":\"" + message + "\"}}")));
    }

    private HttpRequest.Builder request(String route) {
        return HttpRequest.newBuilder(URI.create(governance + route));
    }

    private static String send(HttpRequest.Builder request) throws Exception {
        var response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return response.body();
    }
}
