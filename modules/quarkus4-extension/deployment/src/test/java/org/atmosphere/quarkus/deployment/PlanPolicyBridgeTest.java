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

import io.quarkus.maven.dependency.ArtifactDependency;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Named;
import jakarta.inject.Singleton;

import org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator;
import org.atmosphere.verifier.policy.ControlFlowMode;
import org.atmosphere.verifier.policy.Policy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The application's plan policy, a {@link Policy} CDI bean no bean injects,
 * reaches the framework property the coordinators read it from before the
 * framework initializes; of several, the one named {@code orchestrationPolicy}.
 */
public class PlanPolicyBridgeTest {

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .setForcedDependencies(List.of(new ArtifactDependency("org.atmosphere", "atmosphere-verifier", null,
                    "jar", System.getProperty("atmosphere.project.version"))))
            .withApplicationRoot(jar -> jar.addClasses(PlanPolicyBridgeTest.class, Policies.class))
            .overrideConfigKey("quarkus.http.test-port", "0");

    /** Two plan policies; the coordinators' is the one named orchestrationPolicy. */
    @ApplicationScoped
    public static class Policies {

        @Produces
        @Singleton
        @Named("governancePolicy")
        Policy governance() {
            return Policy.allowlist("governance");
        }

        @Produces
        @Singleton
        @Named("orchestrationPolicy")
        Policy orchestration() {
            return Policy.allowlist("quarkus-plans", "research.*").withControlFlow(ControlFlowMode.BRANCHING);
        }
    }

    @Test
    public void theNamedPolicyBeanIsTheCoordinatorsPlanPolicy() {
        var framework = LazyAtmosphereConfigurator.getFramework();
        assertNotNull(framework, "the Atmosphere framework must be initialized at startup");
        var bridged = assertInstanceOf(Policy.class,
                framework.getAtmosphereConfig().properties().get("org.atmosphere.verifier.policy"),
                "the plan policy bean is bridged before the framework initializes");
        assertEquals("quarkus-plans", bridged.name());
        assertEquals(ControlFlowMode.BRANCHING, bridged.controlFlow());
    }
}
