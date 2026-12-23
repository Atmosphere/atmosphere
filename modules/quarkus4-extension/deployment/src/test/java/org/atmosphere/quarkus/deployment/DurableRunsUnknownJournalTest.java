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
 * A mistyped {@code quarkus.atmosphere.durable-runs.journal} fails startup
 * rather than running the application on the in-memory journal, which
 * survives nothing; Spring Boot parity.
 */
public class DurableRunsUnknownJournalTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(DurableRunsUnknownJournalTest.class))
            .overrideConfigKey("quarkus.atmosphere.packages", "org.atmosphere.quarkus.deployment")
            .overrideConfigKey("quarkus.http.test-port", "0")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.enabled", "true")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.journal", "postgresql")
            .assertException(t -> {
                var messages = new StringBuilder();
                for (Throwable cause = t; cause != null; cause = cause.getCause()) {
                    messages.append(cause).append('\n');
                }
                assertTrue(messages.toString().contains(
                        "quarkus.atmosphere.durable-runs.journal=postgresql is not a journal backend"),
                        messages.toString());
            });

    @Test
    public void startupFails() {
        fail("startup must fail on an unknown journal");
    }
}
