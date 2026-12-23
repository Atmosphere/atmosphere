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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * An {@code atmosphere.admin.workflow.engine} that names no engine fails the
 * application's startup, as it does on the Spring Boot starter, instead of
 * the admin facade failing on its first injection and every workflow route
 * answering 503.
 */
public class WorkflowEngineStartupTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClass(WorkflowEngineStartupTest.class))
            .overrideConfigKey("atmosphere.admin.workflow.engine", "dag")
            .overrideConfigKey("quarkus.http.test-port", "0")
            .assertException(t -> {
                var messages = new StringBuilder();
                for (var cause = t; cause != null; cause = cause.getCause()) {
                    messages.append(cause).append('\n');
                }
                assertTrue(messages.toString().contains(
                                "atmosphere.admin.workflow.engine=dag names no admin workflow engine"),
                        messages.toString());
            });

    @Test
    public void startupFails() {
        fail("the application must not start");
    }
}
