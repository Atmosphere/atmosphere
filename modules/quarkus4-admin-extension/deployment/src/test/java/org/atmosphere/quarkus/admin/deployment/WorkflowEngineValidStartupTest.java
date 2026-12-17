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

import io.quarkus.arc.Arc;
import io.quarkus.test.QuarkusExtensionTest;

import org.atmosphere.quarkus.admin.runtime.AdminProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code atmosphere.admin.workflow.engine} that names an engine starts the
 * application with the admin extension in place: the counterpart of
 * {@link WorkflowEngineStartupTest}, so a failed start there is the value
 * being refused, not the extension failing to boot.
 */
public class WorkflowEngineValidStartupTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClass(WorkflowEngineValidStartupTest.class))
            .overrideConfigKey("atmosphere.admin.workflow.engine", "graph")
            .overrideConfigKey("quarkus.http.test-port", "0");

    @Test
    public void startsWithTheAdminProducerInPlace() {
        assertTrue(Arc.container().instance(AdminProducer.class).isAvailable(),
                "the admin extension's producer is a bean of the started application");
    }
}
