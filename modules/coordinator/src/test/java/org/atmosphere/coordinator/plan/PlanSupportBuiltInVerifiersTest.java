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
package org.atmosphere.coordinator.plan;

import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.spi.PlanVerifier;
import org.atmosphere.verifier.spi.VerificationResult;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When {@code ServiceLoader} finds no {@link PlanVerifier} (a native image
 * built without the verifier module's service file), the verifier chain is
 * the verifier module's built-in one, not an empty chain that refuses every
 * plan; it is empty only when even the built-ins cannot be built.
 */
class PlanSupportBuiltInVerifiersTest {

    private static final String SERVICE_FILE = "META-INF/services/" + PlanVerifier.class.getName();

    @Test
    void theBuiltInsAreTheVerifiersTheModuleRegisters() throws Exception {
        var registered = new java.util.LinkedHashSet<String>();
        try (var in = PlanVerifier.class.getClassLoader().getResourceAsStream(SERVICE_FILE)) {
            assertNotNull(in, "the verifier module's service file");
            try (var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                reader.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#"))
                        .forEach(registered::add);
            }
        }
        var builtIns = PlanSupport.builtInVerifiers().stream()
                .map(v -> v.getClass().getName()).collect(Collectors.toSet());
        assertEquals(registered, builtIns, "the built-in chain is the one the service file registers");
    }

    @Test
    void anEmptyServiceLoaderFallsBackToTheBuiltInsInPriorityOrder() {
        var chain = PlanSupport.withBuiltInFallback(List.of(), PlanSupport::builtInVerifiers);
        assertEquals(7, chain.size());
        for (int i = 1; i < chain.size(); i++) {
            assertTrue(chain.get(i - 1).priority() <= chain.get(i).priority(), "sorted by priority: " + chain);
        }

        // The fallback chain verifies: an off-roster delegate is refused by it, a roster one passes.
        var support = PlanSupport.none().withVerifiers(chain);
        var roster = Set.of("worker");
        var ok = Workflow.of("Ok").delegate("worker", "go", Map.of(), "done").build();
        assertEquals(List.of(), support.refusals(ok, roster, support.policyFor(roster)));
        var ghost = Workflow.of("Ghost").delegate("ghost", "haunt", Map.of(), "boo").build();
        var refusals = support.refusals(ghost, roster, support.policyFor(roster));
        assertTrue(refusals.stream().anyMatch(r -> r.startsWith("allowlist") || r.contains("ghost")), refusals.toString());
        assertTrue(refusals.size() > 1, "the verifiers refuse it, not only the roster check: " + refusals);
    }

    @Test
    void verifiersTheServiceLoaderFoundAreKept() {
        PlanVerifier only = new PlanVerifier() {
            @Override
            public String name() {
                return "only";
            }

            @Override
            public VerificationResult verify(Workflow workflow, org.atmosphere.verifier.policy.Policy policy,
                                             org.atmosphere.ai.tool.ToolRegistry registry) {
                return VerificationResult.ok();
            }
        };
        var chain = PlanSupport.withBuiltInFallback(List.of(only), () -> {
            throw new AssertionError("the built-ins are not built when verifiers were found");
        });
        assertEquals(1, chain.size());
        assertSame(only, chain.get(0));
    }

    @Test
    void theChainIsEmptyOnlyWhenTheBuiltInsCannotBeBuilt() {
        var chain = PlanSupport.withBuiltInFallback(List.of(), () -> {
            throw new NoClassDefFoundError("org/atmosphere/verifier/checks/SmtVerifier");
        });
        assertTrue(chain.isEmpty());
        var support = PlanSupport.none().withVerifiers(chain);
        var plan = Workflow.of("Any").delegate("worker", "go", Map.of(), "done").build();
        var refusals = support.refusals(plan, Set.of("worker"), support.policyFor(Set.of("worker")));
        assertTrue(refusals.stream().anyMatch(r -> r.contains("the verifier chain is empty")), refusals.toString());
    }
}
