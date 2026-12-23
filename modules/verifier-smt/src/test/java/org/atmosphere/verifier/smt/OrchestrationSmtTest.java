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
package org.atmosphere.verifier.smt;

import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.SymRef;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;
import org.atmosphere.verifier.policy.NumericInvariant;
import org.atmosphere.verifier.policy.Policy;
import org.atmosphere.verifier.spi.VerificationResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Numeric invariants over delegates, fan-out branches and reference paths,
 * proven by SMTInterpol.
 */
class OrchestrationSmtTest {

    private final SmtInterpolChecker checker = new SmtInterpolChecker();

    /** {@code payments.transfer.amount <= ref(limits.max)}. */
    private static Policy policy() {
        return new Policy("smt", Set.of(), List.of(), List.of())
                .withNumericInvariants(List.of(new NumericInvariant("payments.transfer", "amount",
                        NumericInvariant.Op.LE, new NumericInvariant.RefBound("limits.max"))));
    }

    private static Workflow plan(WorkflowStep... steps) {
        return new Workflow("g", List.of(steps));
    }

    @Test
    void delegateMatchesAnInvariantNamedAgentDotSkill() {
        var safe = plan(new WorkflowStep("pay", new DelegateNode("payments", "transfer",
                Map.of("amount", new SymRef("limits.max")), null)));
        assertTrue(checker.check(safe, policy()).isOk());

        var unsafe = plan(new WorkflowStep("pay", new DelegateNode("payments", "transfer",
                Map.of("amount", 1_000_000), null)));
        assertEquals(1, checker.check(unsafe, policy()).violations().size());
    }

    /**
     * Two paths into the same binding are two unknowns: a variable keyed on
     * the head would make {@code limits.min <= limits.max} look provable.
     */
    @Test
    void pathsIntoOneBindingAreDistinctVariables() {
        var plan = plan(new WorkflowStep("pay", new DelegateNode("payments", "transfer",
                Map.of("amount", new SymRef("limits.min")), null)));
        VerificationResult result = checker.check(plan, policy());
        assertEquals(1, result.violations().size(), () -> "expected a counterexample: " + result);
        assertEquals("payments.transfer.amount", result.violations().get(0).astPath());
    }

    /** An invariant keyed {@code agent.*} constrains every delegate of the agent, never a tool call. */
    @Test
    void anInvariantKeyedOnAnAgentWildcardIsProven() {
        var wildcard = new Policy("smt", Set.of(), List.of(), List.of())
                .withNumericInvariants(List.of(new NumericInvariant("payments.*", "amount",
                        NumericInvariant.Op.LE, new NumericInvariant.RefBound("limits.max"))));
        var unsafe = plan(new WorkflowStep("pay", new DelegateNode("payments", "transfer",
                Map.of("amount", 1_000_000), null)));
        assertEquals(1, checker.check(unsafe, wildcard).violations().size());

        var tool = plan(new WorkflowStep("pay", new ToolCallNode("payments.transfer",
                Map.of("amount", 1_000_000), null)));
        assertTrue(checker.check(tool, wildcard).isOk(), "a wildcard names an agent's delegates only");
    }

    @Test
    void everyFanOutBranchIsProven() {
        var plan = plan(
                new WorkflowStep("gate", new HumanGateNode("pay?", null, null)),
                new WorkflowStep("fan", new FanOutNode(List.of(
                        new DelegateNode("payments", "transfer", Map.of("amount", new SymRef("limits.max")), "a"),
                        new DelegateNode("payments", "transfer", Map.of("amount", 5_000_000), "b")),
                        FanOutNode.Rule.all(), "paid")));
        assertEquals(1, checker.check(plan, policy()).violations().size());
    }
}
