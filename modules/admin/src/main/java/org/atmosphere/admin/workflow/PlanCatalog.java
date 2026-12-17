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
package org.atmosphere.admin.workflow;

import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.coordinator.fleet.AgentProxy;
import org.atmosphere.verifier.ast.ConditionalNode;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;
import org.atmosphere.verifier.policy.ControlFlowMode;
import org.atmosphere.verifier.policy.Policy;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * The plan side of the admin workflow plane, shared by both engines: the
 * {@code @Orchestration} plans the application's fleets run by name, and the
 * plan verifier run over a manifest or a named plan without dispatching
 * anything. Everything is read from the live fleet roster of the
 * application, per call.
 */
final class PlanCatalog {

    private final Supplier<Map<String, AgentFleet>> fleetsSupplier;

    PlanCatalog(Supplier<Map<String, AgentFleet>> fleetsSupplier) {
        this.fleetsSupplier = fleetsSupplier != null ? fleetsSupplier : Map::of;
    }

    Map<String, AgentFleet> fleets() {
        var fleets = fleetsSupplier.get();
        return fleets != null ? fleets : Map.of();
    }

    AgentFleet fleet(String coordinatorName) {
        var fleets = fleets();
        var fleet = coordinatorName != null ? fleets.get(coordinatorName) : null;
        if (fleet == null) {
            throw new IllegalArgumentException("unknown coordinator: " + coordinatorName
                    + " (registered: " + fleets.keySet() + ")");
        }
        return fleet;
    }

    String defaultCoordinator() {
        var fleets = fleets();
        return fleets.size() == 1 ? fleets.keySet().iterator().next() : null;
    }

    /** The names of the fleet's agents, optional ones included: the roster a plan is verified against. */
    static Set<String> roster(AgentFleet fleet) {
        var names = new LinkedHashSet<String>();
        for (AgentProxy proxy : fleet.agents()) {
            names.add(proxy.name());
        }
        return names;
    }

    /**
     * The policy a manifest's plan runs under on {@code fleet}: the
     * application's plan policy (or every agent of the fleet allowed), in
     * {@link ControlFlowMode#BRANCHING}, as a fleet runs a named plan.
     */
    static Policy manifestPolicy(AgentFleet fleet) {
        return fleet.planSupport().policyFor(roster(fleet)).withControlFlow(ControlFlowMode.BRANCHING);
    }

    List<OrchestrationPlan> orchestrations() {
        var listed = new ArrayList<OrchestrationPlan>();
        for (var entry : new TreeMap<>(fleets()).entrySet()) {
            var support = entry.getValue().planSupport();
            for (var name : support.planNames()) {
                var named = support.plan(name);
                if (named.isEmpty()) {
                    continue;
                }
                var plan = named.get().plan();
                String refusal = null;
                try {
                    ManifestCodec.toManifest(safeId(name), name, plan, null);
                } catch (IllegalArgumentException e) {
                    refusal = e.getMessage();
                }
                var steps = new ArrayList<Map<String, String>>();
                describe(plan.steps(), "", steps);
                listed.add(new OrchestrationPlan(entry.getKey(), name, plan.goal(),
                        named.get().controlFlow().name(), steps, refusal));
            }
        }
        return listed;
    }

    /**
     * The plan verifier's findings on {@code manifest}'s plan.
     *
     * @throws IllegalArgumentException for a manifest of more than
     *         {@link WorkflowRunner#MAX_NODES} nodes (it is not translated nor
     *         verified), or a coordinator that cannot be resolved
     */
    PlanVerification verify(WorkflowManifest manifest, String coordinatorName) {
        if (manifest.nodes().size() > WorkflowRunner.MAX_NODES) {
            throw new IllegalArgumentException("workflow manifest has " + manifest.nodes().size()
                    + " nodes, limit is " + WorkflowRunner.MAX_NODES);
        }
        var coordinator = coordinatorName != null && !coordinatorName.isBlank()
                ? coordinatorName : defaultCoordinator();
        if (coordinator == null) {
            throw new IllegalArgumentException(
                    "coordinator must be specified — zero or multiple fleets are registered");
        }
        var fleet = fleet(coordinator);
        Workflow plan;
        try {
            plan = ManifestCodec.toPlan(manifest);
        } catch (ManifestCodecException unfit) {
            return new PlanVerification(false, coordinator, manifest.id(), List.of(unfit.getMessage()));
        }
        var findings = fleet.planSupport().refusals(plan, roster(fleet), manifestPolicy(fleet));
        return new PlanVerification(findings.isEmpty(), coordinator, manifest.id(), findings);
    }

    Optional<PlanVerification> verifyPlan(String coordinatorName, String planName) {
        var fleet = coordinatorName != null ? fleets().get(coordinatorName) : null;
        if (fleet == null) {
            return Optional.empty();
        }
        var support = fleet.planSupport();
        return support.plan(planName).map(named -> {
            var roster = roster(fleet);
            var findings = support.refusals(named.plan(), roster,
                    support.policyFor(roster).withControlFlow(named.controlFlow()));
            return new PlanVerification(findings.isEmpty(), coordinatorName, planName, findings);
        });
    }

    /** A manifest id for a plan name: its characters outside {@code [A-Za-z0-9_-]} replaced by {@code _}. */
    private static String safeId(String name) {
        var id = name.replaceAll("[^A-Za-z0-9_\\-]", "_");
        return id.isEmpty() ? "_" : id;
    }

    private static void describe(List<WorkflowStep> steps, String prefix, List<Map<String, String>> out) {
        for (var step : steps) {
            var path = prefix.isEmpty() ? step.label() : prefix + "/" + step.label();
            switch (step.node()) {
                case DelegateNode delegate -> out.add(Map.of("path", path, "kind", "delegate",
                        "detail", delegate.toolName()));
                case FanOutNode fanOut -> {
                    var branches = fanOut.branches().stream().map(DelegateNode::toolName).toList();
                    out.add(Map.of("path", path, "kind", "fan-out",
                            "detail", fanOut.rule() + " of " + branches));
                }
                case ConditionalNode conditional -> {
                    out.add(Map.of("path", path, "kind", "conditional", "detail", conditional.predicate()));
                    describe(conditional.thenSteps(), path + "/then", out);
                    describe(conditional.elseSteps(), path + "/else", out);
                }
                case HumanGateNode gate -> out.add(Map.of("path", path, "kind", "human-gate",
                        "detail", gate.prompt()));
                case ToolCallNode call -> out.add(Map.of("path", path, "kind", "tool-call",
                        "detail", call.toolName()));
            }
        }
    }
}
