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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * {@code quarkus.atmosphere.durable-runs.journal=postgres} with
 * {@code atmosphere-checkpoint-postgres} present but no datasource fails
 * startup: a node of a cluster must not keep its runs in memory or in a file
 * of its own while the other nodes share theirs.
 */
public class DurableRunsPostgresNoDataSourceTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(DurableRunsPostgresNoDataSourceTest.class))
            .overrideConfigKey("quarkus.atmosphere.packages", "org.atmosphere.quarkus.deployment")
            .overrideConfigKey("quarkus.http.test-port", "0")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.enabled", "true")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.journal", "postgres")
            .assertException(t -> {
                var messages = new StringBuilder();
                for (Throwable cause = t; cause != null; cause = cause.getCause()) {
                    messages.append(cause).append('\n');
                }
                assertTrue(messages.toString().contains("application has no default datasource"),
                        messages.toString());
            });

    @Test
    public void startupFails() {
        fail("startup must fail without a datasource");
    }
}
