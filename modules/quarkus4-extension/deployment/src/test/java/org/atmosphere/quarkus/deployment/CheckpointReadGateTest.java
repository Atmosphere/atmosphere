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
package org.atmosphere.quarkus.deployment;

import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;

import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The checkpoint list is served by a servlet of the base extension: with the
 * admin read gate on, it refuses an anonymous read as the other admin reads do.
 */
public class CheckpointReadGateTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(CheckpointReadGateTest.class))
            .overrideConfigKey("quarkus.atmosphere.packages", "org.atmosphere.quarkus.deployment")
            .overrideConfigKey("atmosphere.admin.http-read-auth-required", "true")
            .overrideConfigKey("atmosphere.admin.auth.token", "good")
            .overrideConfigKey("quarkus.http.test-port", "0");

    @TestHTTPResource("/api/admin/checkpoints")
    URL checkpointsUrl;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    public void anAnonymousReadIsRefused() throws Exception {
        assertEquals(401, status("GET", null));
    }

    @Test
    public void anAnonymousHeadIsRefused() throws Exception {
        assertEquals(401, status("HEAD", null));
    }

    @Test
    public void aWrongTokenIsRefused() throws Exception {
        assertEquals(401, status("GET", "bad"));
    }

    @Test
    public void theConfiguredTokenReadsTheList() throws Exception {
        assertEquals(200, status("GET", "good"));
    }

    private int status(String method, String token) throws Exception {
        var request = HttpRequest.newBuilder(checkpointsUrl.toURI())
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            request.header("X-Atmosphere-Auth", token);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
