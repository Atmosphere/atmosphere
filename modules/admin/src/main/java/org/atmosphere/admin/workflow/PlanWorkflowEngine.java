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

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.approval.ApprovalRegistry;
import org.atmosphere.ai.approval.PendingApproval;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.coordinator.plan.PlanOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The plan engine ({@value WorkflowEngine#PROPERTY}={@value WorkflowEngine#PLAN},
 * the default): a manifest is translated by {@link ManifestCodec} into the
 * plan IR and run with {@code AgentFleet.execute}, which verifies the plan
 * against the fleet's roster and the application's plan policy before it
 * dispatches anything. A manifest the plan IR cannot express is refused (no
 * fallback to the graph engine) with a {@link ManifestCodecException} naming
 * the node, the reason and the property that selects the graph engine.
 *
 * <h2>Run semantics</h2>
 * The plan's steps run in order and the first step that fails stops the
 * plan: the nodes after it are {@code SKIPPED}. (The graph engine marks a
 * failed agent node {@code FAILED} and goes on.) A fan-out is one gather
 * that needs every branch; a branch that fails fails the fan-out node. A plan
 * the verifier refuses dispatches nothing: the run is {@code FAILED} and
 * every node is {@code SKIPPED} with the refusal as its error.
 *
 * <h2>Approval gates</h2>
 * The engine owns a {@link HumanInputs} registry of its own, of at most
 * {@value #MAX_PENDING_APPROVALS} questions, and asks each gate through a
 * {@link HumanDesk} on it, bound to the run. A gate waiting for its answer is
 * listed by {@link #pendingApprovals} and answered by
 * {@link #resolveApproval}; only an approval opens it, and a denial, its
 * timeout, or {@link #close} fail it closed. A fleet that keeps no plan
 * support ({@code AgentFleet.withPlanSupport} returns it unchanged) has no
 * desk: its gates fail closed.
 */
public final class PlanWorkflowEngine implements WorkflowEngine {

    private static final Logger logger = LoggerFactory.getLogger(PlanWorkflowEngine.class);

    /** The most approval gates this engine keeps waiting at once (Correctness Invariant #3). */
    public static final int MAX_PENDING_APPROVALS = 1_000;

    private static final Pattern APPROVAL_ID = Pattern.compile("[A-Za-z0-9_\\-]+");
    private static final String QUESTION_KEY_PREFIX = "plan.";

    private final PlanCatalog catalog;
    private final HumanInputs inputs = HumanInputs.create(MAX_PENDING_APPROVALS);
    private final HumanDesk desk = HumanDesk.of(inputs);
    /** The gates runs wait on, by request id; each run removes its own when it ends. */
    private final Map<String, PendingApproval> awaiting = new ConcurrentHashMap<>();

    /**
     * @param fleetsSupplier live view of the application's coordinator fleets,
     *                       read per run
     */
    public PlanWorkflowEngine(Supplier<Map<String, AgentFleet>> fleetsSupplier) {
        this.catalog = new PlanCatalog(fleetsSupplier);
    }

    @Override
    public String name() {
        return PLAN;
    }

    @Override
    public void check(WorkflowManifest manifest) {
        compile(manifest);
    }

    @Override
    public String defaultCoordinator() {
        return catalog.defaultCoordinator();
    }

    @Override
    public WorkflowRun run(WorkflowManifest manifest, String coordinatorName, Map<String, Object> input) {
        var fleet = catalog.fleet(coordinatorName);
        if (manifest.nodes().size() > WorkflowRunner.MAX_NODES) {
            throw new IllegalArgumentException("workflow has " + manifest.nodes().size()
                    + " nodes, limit is " + WorkflowRunner.MAX_NODES);
        }
        // Refused before anything is dispatched: no fallback to the graph engine.
        var compiled = compile(manifest);
        var startedAt = Instant.now();
        var runId = UUID.randomUUID().toString();
        var inputText = String.valueOf(input != null ? input.getOrDefault("input", "") : "");

        var session = new RunSession(runId, manifest);
        PlanOutcome outcome;
        try {
            var bound = fleet.withPlanSupport(fleet.planSupport().withTurnDesk(desk.forTurn(session)));
            outcome = bound.execute(compiled.plan(), Map.of(ManifestCodec.INPUT_ARGUMENT, inputText), null,
                    PlanCatalog.manifestPolicy(bound));
        } finally {
            session.close();
            awaiting.values().removeIf(pending -> runId.equals(pending.conversationId()));
        }
        return record(compiled, manifest, runId, coordinatorName, inputText, outcome, startedAt);
    }

    @Override
    public List<PendingApproval> pendingApprovals() {
        var pending = new ArrayList<PendingApproval>();
        for (var approval : awaiting.values()) {
            if (inputs.isPending(approval.approvalId())) {
                pending.add(approval);
            }
        }
        return List.copyOf(pending);
    }

    @Override
    public boolean resolveApproval(String approvalId, boolean approve) {
        if (approvalId == null || !APPROVAL_ID.matcher(approvalId).matches()
                || !awaiting.containsKey(approvalId)) {
            return false;
        }
        // The question was asked on a pipeline path for the anonymous principal
        // (the run's session declares none); the admin layer already authorized
        // the caller for workflow.approve.
        var message = ApprovalRegistry.APPROVAL_PREFIX + approvalId + (approve ? "/respond true" : "/deny");
        return inputs.answer(message, HumanInputs.Answerer.pipeline(null)) == HumanInputs.AnswerOutcome.ACCEPTED;
    }

    @Override
    public List<OrchestrationPlan> orchestrations() {
        return catalog.orchestrations();
    }

    @Override
    public PlanVerification verify(WorkflowManifest manifest, String coordinatorName) {
        return catalog.verify(manifest, coordinatorName);
    }

    @Override
    public Optional<PlanVerification> verifyPlan(String coordinatorName, String planName) {
        return catalog.verifyPlan(coordinatorName, planName);
    }

    /** Withdraws every gate still waiting (it fails closed) and asks nothing more. Idempotent. */
    @Override
    public void close() {
        inputs.close();
        awaiting.clear();
    }

    private static ManifestCodec.Compiled compile(WorkflowManifest manifest) {
        try {
            return ManifestCodec.compile(manifest);
        } catch (ManifestCodecException unfit) {
            throw unfit.withMessage("workflow '" + manifest.id() + "' cannot run on the plan engine ("
                    + PROPERTY + "=" + PLAN + ", the default): " + unfit.getMessage() + ". Set "
                    + PROPERTY + "=" + GRAPH + " to run it on the graph engine.");
        }
    }

    /** The run record of {@code outcome}: every manifest node, in run order. */
    private static WorkflowRun record(ManifestCodec.Compiled compiled, WorkflowManifest manifest, String runId,
                                      String coordinator, String inputText, PlanOutcome outcome,
                                      Instant startedAt) {
        var steps = compiled.plan().steps();
        var bindings = outcome.bindings() != null ? outcome.bindings() : Map.<String, Object>of();
        // How many steps ran to completion; the step at that index stopped the plan.
        int reached;
        String refusal = null;
        if (outcome.completed()) {
            reached = steps.size();
        } else {
            reached = stepIndex(steps, outcome.failedStep());
            if (reached < 0) {
                // Refused before the run (failedStep == null): nothing was dispatched.
                refusal = outcome.reason() != null ? outcome.reason() : "the plan did not run";
            }
        }
        var joins = new HashMap<String, ManifestCodec.Slot.Join>();
        for (var slot : compiled.slots()) {
            if (slot instanceof ManifestCodec.Slot.Join join) {
                joins.put(join.node().id(), join);
            }
        }
        var texts = new Texts(inputText, bindings, joins);
        var results = new ArrayList<WorkflowRun.NodeResult>();
        var outputs = new ArrayList<String>();
        var lastOutput = "";
        for (var slot : compiled.slots()) {
            var node = slot.node();
            WorkflowRun.NodeResult result;
            if (refusal != null) {
                result = skipped(node, refusal);
            } else {
                result = switch (slot) {
                    case ManifestCodec.Slot.Agent agent -> step(node, agent.step(), reached, outcome,
                            () -> texts.of(new ManifestCodec.Source.Bound(node.id())));
                    case ManifestCodec.Slot.Gate gate -> step(node, gate.step(), reached, outcome,
                            () -> texts.of(gate.source()));
                    case ManifestCodec.Slot.FanOut fanOut -> step(node, fanOut.step(), reached, outcome,
                            () -> texts.of(fanOut.source()));
                    case ManifestCodec.Slot.Branch branch -> gathered(node, branch.step(), reached, outcome,
                            () -> texts.branch(branch.gather(), node.id()));
                    case ManifestCodec.Slot.Join join -> gathered(node, join.step(), reached, outcome,
                            () -> texts.of(new ManifestCodec.Source.Joined(node.id())));
                    case ManifestCodec.Slot.Output output -> output.position() <= reached
                            ? succeeded(node, texts.of(output.source()))
                            : skipped(node, notReached(outcome));
                };
            }
            if (result.status() == WorkflowRun.NodeStatus.SUCCEEDED) {
                lastOutput = result.output();
                if (slot instanceof ManifestCodec.Slot.Output) {
                    outputs.add(result.output());
                }
            }
            results.add(result);
        }
        return new WorkflowRun(
                runId,
                manifest.id(),
                coordinator,
                outcome.completed() ? WorkflowRun.Status.SUCCEEDED : WorkflowRun.Status.FAILED,
                results,
                outputs.isEmpty() ? lastOutput : String.join("\n", outputs),
                startedAt,
                Instant.now());
    }

    /** The index of the top-level step {@code failedStep} (a label path) starts with, or -1. */
    private static int stepIndex(List<org.atmosphere.verifier.ast.WorkflowStep> steps, String failedStep) {
        if (failedStep == null) {
            return -1;
        }
        var slash = failedStep.indexOf('/');
        var label = slash < 0 ? failedStep : failedStep.substring(0, slash);
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i).label().equals(label)) {
                return i;
            }
        }
        return -1;
    }

    /** A node that is a step of its own: done before the stop, failed at it, skipped after it. */
    private static WorkflowRun.NodeResult step(WorkflowManifest.Node node, int step, int reached,
                                               PlanOutcome outcome, Supplier<String> text) {
        if (step < reached) {
            return succeeded(node, text.get());
        }
        if (step == reached) {
            return new WorkflowRun.NodeResult(node.id(), node.type(), WorkflowRun.NodeStatus.FAILED, "",
                    outcome.reason(), Duration.ZERO);
        }
        return skipped(node, notReached(outcome));
    }

    /** A branch or join of a fan-out step: done when the gather was satisfied, skipped otherwise. */
    private static WorkflowRun.NodeResult gathered(WorkflowManifest.Node node, int step, int reached,
                                                   PlanOutcome outcome, Supplier<String> text) {
        if (step < reached) {
            return succeeded(node, text.get());
        }
        if (step == reached) {
            return skipped(node, "the fan-out step '" + outcome.failedStep() + "' failed: " + outcome.reason());
        }
        return skipped(node, notReached(outcome));
    }

    private static String notReached(PlanOutcome outcome) {
        return "not reached: the plan stopped at step '" + outcome.failedStep() + "'";
    }

    private static WorkflowRun.NodeResult succeeded(WorkflowManifest.Node node, String output) {
        return new WorkflowRun.NodeResult(node.id(), node.type(), WorkflowRun.NodeStatus.SUCCEEDED, output, null,
                Duration.ZERO);
    }

    private static WorkflowRun.NodeResult skipped(WorkflowManifest.Node node, String reason) {
        return new WorkflowRun.NodeResult(node.id(), node.type(), WorkflowRun.NodeStatus.SKIPPED, "", reason,
                Duration.ZERO);
    }

    /** The text of each source, read from the plan's bindings. */
    private record Texts(String input, Map<String, Object> bindings, Map<String, ManifestCodec.Slot.Join> joins) {

        String of(ManifestCodec.Source source) {
            return switch (source) {
                case ManifestCodec.Source.RunInput ignored -> input;
                case ManifestCodec.Source.Bound bound -> textOf(bindings.get(bound.binding()));
                case ManifestCodec.Source.Joined joined -> {
                    var join = joins.get(joined.join());
                    var parts = new ArrayList<String>();
                    for (var branch : join.order()) {
                        parts.add(branch(joined.join(), branch));
                    }
                    yield String.join(join.separator(), parts);
                }
            };
        }

        String branch(String gather, String branch) {
            return bindings.get(gather) instanceof Map<?, ?> map ? textOf(map.get(branch)) : "";
        }

        private static String textOf(Object value) {
            return value != null ? String.valueOf(value) : "";
        }
    }

    /**
     * The session a run's gates are asked on: it records each question the
     * desk asks as a pending approval of the run, and ends with the run.
     */
    private final class RunSession implements StreamingSession {

        private final String runId;
        private final WorkflowManifest manifest;
        private final AtomicBoolean closed = new AtomicBoolean();

        RunSession(String runId, WorkflowManifest manifest) {
            this.runId = runId;
            this.manifest = manifest;
        }

        @Override
        public String sessionId() {
            return "admin-workflow-" + runId;
        }

        @Override
        public void emit(AiEvent event) {
            if (!(event instanceof AiEvent.HumanInputRequired asked)) {
                logger.trace("workflow {} run {}: {} not relayed", manifest.id(), runId, event.eventType());
                return;
            }
            var nodeId = gateOf(asked.questionKey());
            var arguments = new LinkedHashMap<String, Object>();
            arguments.put("workflowId", manifest.id());
            if (nodeId != null) {
                arguments.put("nodeId", nodeId);
            }
            arguments.put("runId", runId);
            // Registered by the desk before it emits; the registry's capacity bounds these.
            awaiting.put(asked.requestId(), new PendingApproval(
                    asked.requestId(),
                    "workflow:" + manifest.id() + (nodeId != null ? ":" + nodeId : ""),
                    arguments,
                    asked.prompt(),
                    runId,
                    Instant.now().plusSeconds(asked.expiresIn())));
            if (closed.get()) {
                // The run ended while the gate was being asked: nothing waits for it.
                awaiting.remove(asked.requestId());
            }
        }

        /** The approval node a question key names: {@code plan.<label>}, the label a gate node's id. */
        private String gateOf(String questionKey) {
            if (questionKey == null || !questionKey.startsWith(QUESTION_KEY_PREFIX)) {
                return null;
            }
            var label = questionKey.substring(QUESTION_KEY_PREFIX.length());
            for (var node : manifest.nodes()) {
                if (node.id().equals(label) && WorkflowManifest.NodeType.APPROVAL.equals(node.type())) {
                    return label;
                }
            }
            return null;
        }

        @Override
        public void send(String text) {
            logger.trace("workflow {} run {}: text not relayed", manifest.id(), runId);
        }

        @Override
        public void sendMetadata(String key, Object value) {
            logger.trace("workflow {} run {}: metadata {} not relayed", manifest.id(), runId, key);
        }

        @Override
        public void progress(String message) {
            logger.trace("workflow {} run {}: progress not relayed", manifest.id(), runId);
        }

        @Override
        public void complete() {
            close();
        }

        @Override
        public void complete(String summary) {
            close();
        }

        @Override
        public void error(Throwable t) {
            logger.debug("workflow {} run {}: {}", manifest.id(), runId, t.toString());
        }

        @Override
        public boolean isClosed() {
            return closed.get();
        }

        @Override
        public Optional<Instant> turnDeadline() {
            return Optional.empty();
        }

        @Override
        public boolean isTurnCancelled() {
            return false;
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }
}
