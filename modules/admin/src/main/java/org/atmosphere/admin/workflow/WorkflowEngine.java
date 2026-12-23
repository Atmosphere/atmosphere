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

import org.atmosphere.ai.approval.PendingApproval;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Runs saved {@link WorkflowManifest}s for the admin workflow plane. Two
 * engines ship, chosen per application by {@value #PROPERTY}:
 * <ul>
 *   <li>{@value #PLAN} (the default): {@link PlanWorkflowEngine} translates the
 *       manifest with {@link ManifestCodec} into the plan IR and runs it with
 *       {@code AgentFleet.execute}, verified before anything is dispatched. A
 *       manifest the plan IR cannot express is refused, on save and on run.</li>
 *   <li>{@value #GRAPH}: {@link WorkflowRunner}, the graph interpreter, which
 *       runs every manifest.</li>
 * </ul>
 * {@link WorkflowEngines#create} builds the configured one.
 *
 * <p>The signatures here name no coordinator or verifier type, so a
 * {@link WorkflowController} without an engine links without those
 * modules.</p>
 */
public sealed interface WorkflowEngine extends AutoCloseable permits WorkflowRunner, PlanWorkflowEngine {

    /** The property that selects the engine. */
    String PROPERTY = "atmosphere.admin.workflow.engine";

    /** {@value #PROPERTY} value of the plan engine, the default. */
    String PLAN = "plan";

    /** {@value #PROPERTY} value of the graph engine. */
    String GRAPH = "graph";

    /** {@link #PLAN} or {@link #GRAPH}. */
    String name();

    /**
     * Refuses a manifest this engine cannot run, before it is saved.
     *
     * @throws ManifestCodecException naming the node, the reason and how to
     *         select the other engine
     */
    void check(WorkflowManifest manifest);

    /**
     * Execute the manifest against the named coordinator's fleet.
     *
     * @param manifest        the saved workflow
     * @param coordinatorName a coordinator registered in the fleet roster
     * @param input           run input; {@code input.get("input")} is the
     *                        entry text
     * @return the completed run record, never {@code null}
     * @throws IllegalArgumentException for an unknown coordinator, a manifest
     *         this engine cannot run, or one larger than
     *         {@link WorkflowRunner#MAX_NODES}
     */
    WorkflowRun run(WorkflowManifest manifest, String coordinatorName, Map<String, Object> input);

    /**
     * The coordinator to run against when the caller names none: the single
     * registered fleet, or {@code null} when zero or several are registered.
     */
    String defaultCoordinator();

    /** Approval gates a run is waiting on, for the admin surface. */
    List<PendingApproval> pendingApprovals();

    /**
     * Resolve an approval gate a run is waiting on.
     *
     * @param approvalId id from {@link #pendingApprovals}
     * @param approve    {@code true} to open the gate, {@code false} to deny
     * @return {@code true} when a pending approval was resolved, {@code false}
     *         for an unknown or already resolved id
     */
    boolean resolveApproval(String approvalId, boolean approve);

    /**
     * The plans the application's coordinators declared with
     * {@code @Orchestration}, as their fleets run them: verified when each
     * coordinator registered.
     */
    List<OrchestrationPlan> orchestrations();

    /**
     * Run the plan verifier over {@code manifest}, translated to the plan IR,
     * against a coordinator's fleet and policy, without running it.
     *
     * @param manifest        the workflow
     * @param coordinatorName the coordinator, or {@code null} for the single
     *                        registered one
     * @return the findings; a manifest the plan IR cannot express is one
     *         finding naming the node
     * @throws IllegalArgumentException when the coordinator cannot be resolved,
     *         or for a manifest of more than {@link WorkflowRunner#MAX_NODES}
     *         nodes, which is not verified
     */
    PlanVerification verify(WorkflowManifest manifest, String coordinatorName);

    /**
     * Run the plan verifier over the plan {@code coordinatorName} declared
     * under {@code planName}, in the plan's control-flow mode, without
     * running it.
     *
     * @return the findings, or empty when no such coordinator or plan exists
     */
    Optional<PlanVerification> verifyPlan(String coordinatorName, String planName);

    /**
     * Ends what this engine owns: the approval gates still waiting fail
     * closed. Idempotent.
     */
    @Override
    void close();
}
