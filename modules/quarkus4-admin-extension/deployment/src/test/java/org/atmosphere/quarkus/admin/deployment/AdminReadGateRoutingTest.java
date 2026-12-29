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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * The admin reads that carry recorded content are refused to an anonymous
 * caller by default, over HTTP on a started application, however the path is
 * spelled: the router serves {@code /api/admin/audit/} and
 * {@code /api/admin/audit;x} as {@code /api/admin/audit}.
 */
public class AdminReadGateRoutingTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClass(AdminReadGateRoutingTest.class))
            .overrideConfigKey("quarkus.http.test-port", "0");

    @TestHTTPResource("/")
    URL base;

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/admin/audit", "/api/admin/audit/", "/api/admin/audit;x", "/api/admin/audit;x=y/",
            "/api/admin/governance/decisions", "/api/admin/governance/decisions/",
            "/api/admin/governance;x/decisions", "/api/admin/journal", "/api/admin/journal/",
            "/api/admin/journal;x", "/api/admin/ai/lineage", "/api/admin/ai/lineage/",
            "/api/admin/ai/lineage;x",
            "/api/admin/journal/c1/tree", "/api/admin/journal/c1/tree/", "/api/admin/journal/c1/tree;x",
            "/api/admin/agents/a/rules", "/api/admin/agents/a/rules/", "/api/admin/agents/a/rules;x",
            "/api/admin/agents/a/facts", "/api/admin/agents/a/facts/", "/api/admin/agents/a/facts;x",
            "/api/admin/agents/a/conversation/s1", "/api/admin/agents/a/conversation/s1/", "/api/admin/agents/a/conversation/s1;x",
            "/api/admin/workflow", "/api/admin/workflow/", "/api/admin/workflow;x",
            "/api/admin/workflow/wf-1", "/api/admin/workflow/wf-1/", "/api/admin/workflow/wf-1;x",
            "/api/admin/workflow/approvals", "/api/admin/workflow/approvals/", "/api/admin/workflow/approvals;x",
            "/api/admin/tasks", "/api/admin/tasks/", "/api/admin/tasks;x",
            "/api/admin/tasks/t1", "/api/admin/tasks/t1/", "/api/admin/tasks/t1;x"})
    public void anonymousContentReadIsRefusedHoweverItsPathIsSpelled(String path) throws Exception {
        assertEquals(401, status(path), "anonymous GET " + path);
    }

    /**
     * The path of these reads, once decoded, has a segment more than any
     * gated path: only the template of the method the router matched says
     * that a gated read is being served.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/api/admin/journal/a%2Fb/tree", "/api/admin/agents/a%2Fb/facts?userId=u",
            "/api/admin/workflow/a%2Fb"})
    public void anEncodedSlashInAnIdIsStillTheGatedRead(String path) throws Exception {
        assertEquals(401, status(path), "anonymous GET " + path);
    }

    @Test
    public void theOpenReadPlaneStaysOpen() throws Exception {
        assertNotEquals(401, status("/api/admin/overview"), "a metadata read needs no credentials by default");
        assertNotEquals(401, status("/api/admin/overview/"));
        // Beside the gated /workflow/{id}, and spelled like it.
        for (var plans : new String[] {"plans", "plans/", "plans;x", "plan%73", "plans/ops/p1/verify"}) {
            assertNotEquals(401, status("/api/admin/workflow/" + plans), plans);
        }
    }

    private int status(String path) throws Exception {
        var root = base.toString();
        var uri = URI.create(root.substring(0, root.length() - 1) + path);
        return HttpClient.newHttpClient()
                .send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }
}
