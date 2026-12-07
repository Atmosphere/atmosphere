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
import jakarta.inject.Inject;

import org.atmosphere.ai.resume.DurableRunSpineHolder;
import org.atmosphere.quarkus.runtime.AtmosphereDurableRunsProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Pins the agent-harness preset's harness-scoped durable-runs opt-out:
 * {@code quarkus.atmosphere.ai.harness.durable-runs=false} must keep the
 * spine at the disabled default even with the harness explicitly on and
 * {@code durable-runs.enabled} unset. The operator-level opt-out —
 * an explicit {@code quarkus.atmosphere.durable-runs.enabled=false} beating
 * the implication — is pinned by {@code DurableRunsExplicitFalseWinsTest}.
 */
public class HarnessDurableRunsOptOutTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClass(HarnessDurableRunsOptOutTest.class))
            .overrideConfigKey("quarkus.http.test-port", "0")
            .overrideConfigKey("quarkus.atmosphere.ai.harness.enabled", "true")
            .overrideConfigKey("quarkus.atmosphere.ai.harness.durable-runs", "false");

    @Inject
    AtmosphereDurableRunsProducer producer;

    @Test
    public void optOutKeyBlocksTheImpliedDurableRunSpine() {
        assertNotNull(producer, "AtmosphereDurableRunsProducer must be CDI-resolvable");
        assertFalse(producer.installed(),
                "ai.harness.durable-runs=false must block the harness's durable-runs implication");
        assertFalse(applicationSpine().enabled(),
                "the spine must stay at the disabled default when the opt-out key is set");
    }

    /**
     * The durable-run spine of the application under test: the one installed
     * on the framework the extension's servlet created (the process default
     * when there is none).
     */
    private static org.atmosphere.ai.resume.DurableRunSpine applicationSpine() {
        var framework = org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator.getFramework();
        return framework != null
                ? org.atmosphere.ai.resume.DurableRuns.of(framework.getAtmosphereConfig()).spine()
                : DurableRunSpineHolder.get();
    }
}
