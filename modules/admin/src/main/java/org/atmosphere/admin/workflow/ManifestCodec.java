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

import org.atmosphere.ai.human.HumanQuestion;
import org.atmosphere.coordinator.plan.PlanSupport;
import org.atmosphere.verifier.ast.ConditionalNode;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.SymRef;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Translates between a {@link WorkflowManifest} (the admin plane's node graph)
 * and the plan IR ({@link Workflow}) a fleet runs with
 * {@code AgentFleet.execute}. Only what both sides state the same way is
 * translated; anything else is refused with a {@link ManifestCodecException}
 * naming the node and the reason, never approximated.
 *
 * <h2>What translates</h2>
 * <ul>
 *   <li>An {@code agent} node is a {@link DelegateNode}: agent {@code agent}
 *       (default the node id), skill {@code skill} (default
 *       {@value WorkflowRunner#DEFAULT_SKILL}), the {@code args} map plus an
 *       {@code input} argument reading the upstream text, its result bound
 *       under the node id. The step's label is the node id.</li>
 *   <li>A {@code fan-out} node whose every branch is one {@code agent} node,
 *       all gathered by one {@code join} node that nothing else feeds, is a
 *       {@link FanOutNode} with {@link FanOutNode.Rule#all()}: labelled by the
 *       fan-out node id, bound under the join node id (a map of each branch
 *       node id to its text), each branch bound under its node id.</li>
 *   <li>An {@code approval} node is a {@link HumanGateNode}: its
 *       {@code message} (or the graph engine's default message) and its
 *       {@code timeoutSeconds} (default
 *       {@value WorkflowRunner#DEFAULT_APPROVAL_TIMEOUT_SECONDS}).</li>
 *   <li>An {@code output} node is no step: it names the text the run
 *       reports.</li>
 * </ul>
 * The manifest must be one chain from a single entry node; the run's
 * {@code input} text is the plan's {@code @input.input}.
 *
 * <h2>What is refused</h2>
 * A {@code condition} node and any edge condition (the graph's
 * {@code success}, {@code failure}, {@code contains:} and {@code default} have
 * no equivalent in the plan's condition language), an unknown node type, a
 * cycle, a second entry node, a node other than a fan-out with several
 * successors, a node other than a fan-out's join with several predecessors,
 * a fan-out branch of more than one node, a join that gathers more than one
 * fan-out's branches, and an agent or fan-out reading a join's text (the plan
 * hands the next step the gathered map, not the joined text). The plan IR
 * names also bound what translates: a node whose output is bound must have an
 * id starting with a letter or {@code _} other than {@code input}, and an
 * agent or skill name must hold no {@code .}. So does the run's size: a plan
 * whose agent nodes and fan-out branches add up to more than
 * {@link PlanSupport#MAX_DISPATCHES} calls is refused, as a fleet would stop
 * it at the call over that bound, after the calls before it ran.
 *
 * <p>A join's {@code separator} only shapes the reported text: the plan IR
 * has no field for it, so {@link #toManifest} writes joins without one.</p>
 */
public final class ManifestCodec {

    /** The argument a delegate receives the upstream text in. */
    static final String INPUT_ARGUMENT = "input";

    /** Appended to a fan-out step's label to name its fan-out node when the label is its binding. */
    static final String FAN_OUT_SUFFIX = "-fan-out";

    /** The reference the entry step's input reads: the run's {@code input} text. */
    static final String RUN_INPUT_REF = Workflow.INPUT_BINDING + "." + INPUT_ARGUMENT;

    private static final Pattern BINDING_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]*");
    private static final Pattern MANIFEST_ID = Pattern.compile("[A-Za-z0-9_\\-]+");
    private static final long MAX_GATE_SECONDS = Duration.ofDays(HumanGateNode.MAX_TIMEOUT_DAYS).toSeconds();

    private ManifestCodec() {
    }

    /**
     * The plan IR of {@code manifest}.
     *
     * @throws ManifestCodecException when the plan IR cannot express the
     *         manifest; it names the node and the reason
     */
    public static Workflow toPlan(WorkflowManifest manifest) {
        return compile(manifest).plan();
    }

    /**
     * The manifest of {@code plan}: the inverse of {@link #toPlan} for every
     * plan it can produce. The plan's goal is the manifest's description. A
     * fan-out step labelled with its own binding (what
     * {@code Workflow.Builder.fanOut} builds) becomes a fan-out node named
     * after the label with {@value #FAN_OUT_SUFFIX} appended, and a join node
     * named after the binding.
     *
     * @param id        the manifest id
     * @param name      the manifest name
     * @param plan      the plan
     * @param createdBy the author, or {@code null}
     * @throws ManifestCodecException when a manifest cannot express the
     *         plan; it names the step label and the reason
     */
    public static WorkflowManifest toManifest(String id, String name, Workflow plan, String createdBy) {
        Objects.requireNonNull(plan, "plan");
        return new Decompiler().decompile(id, name, plan, createdBy);
    }

    /** The plan of {@code manifest} and how each manifest node maps onto it. */
    static Compiled compile(WorkflowManifest manifest) {
        Objects.requireNonNull(manifest, "manifest");
        return new Compiler(manifest).compile();
    }

    /**
     * A manifest compiled to a plan.
     *
     * @param plan  the plan
     * @param slots every manifest node, in run order, with the step it maps to
     */
    record Compiled(Workflow plan, List<Slot> slots) {
    }

    /** Where a node's text comes from. */
    sealed interface Source {

        /** The run's input text. */
        Source RUN_INPUT = new RunInput();

        record RunInput() implements Source {
        }

        /** The text an agent node bound under its id. */
        record Bound(String binding) implements Source {
        }

        /** The text a join node concatenates. */
        record Joined(String join) implements Source {
        }
    }

    /** One manifest node and the step of the plan it maps to. */
    sealed interface Slot {

        WorkflowManifest.Node node();

        /** An agent node: the delegate step {@code step}. */
        record Agent(WorkflowManifest.Node node, int step) implements Slot {
        }

        /** An approval node: the human gate step {@code step}, passing {@code source} through. */
        record Gate(WorkflowManifest.Node node, int step, Source source) implements Slot {
        }

        /** A fan-out node: the fan-out step {@code step}, passing {@code source} to its branches. */
        record FanOut(WorkflowManifest.Node node, int step, Source source) implements Slot {
        }

        /** A branch of the fan-out step {@code step}, bound in the map under {@code gather}. */
        record Branch(WorkflowManifest.Node node, int step, String gather) implements Slot {
        }

        /** The join of the fan-out step {@code step}: the branch texts in {@code order}, joined by {@code separator}. */
        record Join(WorkflowManifest.Node node, int step, String separator, List<String> order) implements Slot {
        }

        /** An output node, reached once the {@code position} steps before it ran. */
        record Output(WorkflowManifest.Node node, int position, Source source) implements Slot {
        }
    }

    private static ManifestCodecException refuse(String node, String reason) {
        return new ManifestCodecException(node, reason);
    }

    /** Refuses an id the plan IR cannot bind a node's output under. */
    private static void requireBinding(String id) {
        if (Workflow.INPUT_BINDING.equals(id)) {
            throw refuse(id, "the id '" + Workflow.INPUT_BINDING + "' is the plan IR's binding for the "
                    + "run's input");
        }
        if (!BINDING_NAME.matcher(id).matches()) {
            throw refuse(id, "the plan IR binds this node's output under its id, which must start with a "
                    + "letter or '_'");
        }
    }

    /**
     * Refuses a plan that dispatches more than {@link PlanSupport#MAX_DISPATCHES}
     * calls, naming the step that goes over: a fleet would run the steps
     * before it and stop there.
     */
    private static void requireDispatchBound(List<WorkflowStep> steps) {
        int dispatches = 0;
        for (var step : steps) {
            dispatches += switch (step.node()) {
                case DelegateNode ignored -> 1;
                case FanOutNode fanOut -> fanOut.branches().size();
                default -> 0;
            };
            if (dispatches > PlanSupport.MAX_DISPATCHES) {
                throw refuse(step.label(), "the plan dispatches " + dispatches + " calls by this step, over the "
                        + PlanSupport.MAX_DISPATCHES + " a plan run dispatches: a fleet would stop the run here, "
                        + "after the steps before it ran");
            }
        }
    }

    /** Manifest to plan. */
    private static final class Compiler {

        private final WorkflowManifest manifest;
        private final Map<String, WorkflowManifest.Node> byId = new LinkedHashMap<>();
        private final Map<String, List<WorkflowManifest.Edge>> outgoing = new HashMap<>();
        private final Map<String, List<WorkflowManifest.Edge>> incoming = new HashMap<>();
        private final List<WorkflowStep> steps = new ArrayList<>();
        private final List<Slot> slots = new ArrayList<>();
        /** The node being translated, named by a refusal the plan IR raises. */
        private String current;

        Compiler(WorkflowManifest manifest) {
            this.manifest = manifest;
        }

        Compiled compile() {
            try {
                return translate();
            } catch (ManifestCodecException refused) {
                throw refused;
            } catch (IllegalArgumentException | NullPointerException invalid) {
                throw refuse(current, "the plan IR refuses it: " + invalid.getMessage());
            }
        }

        private Compiled translate() {
            for (var node : manifest.nodes()) {
                if (byId.putIfAbsent(node.id(), node) != null) {
                    throw refuse(node.id(), "two nodes share this id");
                }
                outgoing.put(node.id(), new ArrayList<>());
                incoming.put(node.id(), new ArrayList<>());
            }
            for (var edge : manifest.edges()) {
                outgoing.get(edge.from()).add(edge);
                incoming.get(edge.to()).add(edge);
            }
            for (var node : manifest.nodes()) {
                requireKnownType(node);
            }
            for (var edge : manifest.edges()) {
                if (edge.condition() != null && !edge.condition().isBlank()) {
                    throw refuse(edge.from(), "the edge to '" + edge.to() + "' carries the condition '"
                            + edge.condition() + "', which the plan IR's condition language cannot state");
                }
            }
            requireAcyclic();
            var goal = !manifest.description().isBlank() ? manifest.description() : manifest.name();
            if (byId.isEmpty()) {
                return new Compiled(new Workflow(goal, List.of()), List.of());
            }
            var entries = byId.values().stream().filter(n -> incoming.get(n.id()).isEmpty()).toList();
            if (entries.size() > 1) {
                throw refuse(entries.get(1).id(), "a second entry node (after '" + entries.get(0).id()
                        + "'): the plan IR runs one sequence of steps from a single entry node");
            }
            walk(entries.get(0));
            requireDispatchBound(steps);
            return new Compiled(new Workflow(goal, steps), List.copyOf(slots));
        }

        private void requireKnownType(WorkflowManifest.Node node) {
            switch (node.type()) {
                case WorkflowManifest.NodeType.AGENT, WorkflowManifest.NodeType.FAN_OUT,
                     WorkflowManifest.NodeType.JOIN, WorkflowManifest.NodeType.APPROVAL,
                     WorkflowManifest.NodeType.OUTPUT -> {
                    // translated by walk()
                }
                case WorkflowManifest.NodeType.CONDITION -> {
                    var conditions = new ArrayList<String>();
                    for (var edge : outgoing.get(node.id())) {
                        conditions.add(edge.condition() == null || edge.condition().isBlank()
                                ? "(always)" : edge.condition());
                    }
                    throw refuse(node.id(), "a condition node routes on " + conditions
                            + "; success, failure, contains: and default have no equivalent in the plan IR's "
                            + "condition language");
                }
                default -> throw refuse(node.id(), "unknown node type '" + node.type()
                        + "': the plan IR has no step for it");
            }
        }

        /** Kahn's algorithm, as the graph engine runs it; a cycle is refused. */
        private void requireAcyclic() {
            var inDegree = new HashMap<String, Integer>();
            for (var id : byId.keySet()) {
                inDegree.put(id, incoming.get(id).size());
            }
            var ready = new ArrayDeque<String>();
            inDegree.forEach((id, degree) -> {
                if (degree == 0) {
                    ready.add(id);
                }
            });
            var seen = new HashSet<String>();
            while (!ready.isEmpty()) {
                var id = ready.poll();
                seen.add(id);
                for (var edge : outgoing.get(id)) {
                    if (inDegree.merge(edge.to(), -1, Integer::sum) == 0) {
                        ready.add(edge.to());
                    }
                }
            }
            if (seen.size() != byId.size()) {
                var cyclic = new LinkedHashSet<>(byId.keySet());
                cyclic.removeAll(seen);
                throw refuse(cyclic.iterator().next(), "the workflow contains a cycle through nodes " + cyclic);
            }
        }

        private void walk(WorkflowManifest.Node entry) {
            var node = entry;
            Source source = Source.RUN_INPUT;
            while (node != null) {
                current = node.id();
                requireAtMostOneIncoming(node);
                switch (node.type()) {
                    case WorkflowManifest.NodeType.AGENT -> {
                        var next = soleSuccessor(node);
                        steps.add(new WorkflowStep(node.id(), delegate(node, source)));
                        slots.add(new Slot.Agent(node, steps.size() - 1));
                        source = new Source.Bound(node.id());
                        node = next;
                    }
                    case WorkflowManifest.NodeType.APPROVAL -> {
                        var next = soleSuccessor(node);
                        steps.add(new WorkflowStep(node.id(), gate(node)));
                        slots.add(new Slot.Gate(node, steps.size() - 1, source));
                        node = next;
                    }
                    case WorkflowManifest.NodeType.OUTPUT -> {
                        var next = soleSuccessor(node);
                        slots.add(new Slot.Output(node, steps.size(), source));
                        node = next;
                    }
                    case WorkflowManifest.NodeType.FAN_OUT -> {
                        var join = fanOut(node, source);
                        current = join.id();
                        source = new Source.Joined(join.id());
                        node = soleSuccessor(join);
                    }
                    case WorkflowManifest.NodeType.JOIN -> throw refuse(node.id(), "this join does not gather "
                            + "the branches of a fan-out node: the plan IR merges branches only as a fan-out's "
                            + "gather");
                    default -> throw new IllegalStateException("unchecked node type " + node.type());
                }
            }
        }

        /** Translates a fan-out, its branches and its join; returns the join. */
        private WorkflowManifest.Node fanOut(WorkflowManifest.Node node, Source source) {
            if (source instanceof Source.Joined joined) {
                throw refuse(node.id(), "fans out the text of join '" + joined.join() + "': the plan IR hands "
                        + "a fan-out's results to the next step as a map, not as the joined text");
            }
            var edges = outgoing.get(node.id());
            if (edges.isEmpty()) {
                throw refuse(node.id(), "a fan-out node with no branch");
            }
            WorkflowManifest.Node join = null;
            var branchNodes = new ArrayList<WorkflowManifest.Node>();
            for (var edge : edges) {
                var branch = byId.get(edge.to());
                if (!WorkflowManifest.NodeType.AGENT.equals(branch.type())) {
                    throw refuse(branch.id(), "a fan-out branch that starts with a '" + branch.type()
                            + "' node: a plan fan-out branch is a single agent call");
                }
                requireAtMostOneIncoming(branch);
                var after = outgoing.get(branch.id());
                if (after.isEmpty()) {
                    throw refuse(branch.id(), "a fan-out branch that reaches no join: the plan IR gathers "
                            + "every branch of a fan-out");
                }
                if (after.size() > 1) {
                    throw refuse(branch.id(), after.size() + " outgoing edges in a fan-out branch: a plan "
                            + "fan-out branch is a single agent call");
                }
                var target = byId.get(after.get(0).to());
                if (!WorkflowManifest.NodeType.JOIN.equals(target.type())) {
                    throw refuse(branch.id(), "a fan-out branch with more than one node (it continues to '"
                            + target.id() + "'): a plan fan-out branch is a single agent call");
                }
                if (join == null) {
                    join = target;
                } else if (!join.id().equals(target.id())) {
                    throw refuse(target.id(), "the branches of fan-out '" + node.id()
                            + "' end in different joins ('" + join.id() + "' and '" + target.id() + "')");
                }
                branchNodes.add(branch);
            }
            var gathered = incoming.get(join.id());
            if (gathered.size() != branchNodes.size()) {
                throw refuse(join.id(), "this join gathers " + gathered.size() + " edges, not just the "
                        + branchNodes.size() + " branches of fan-out '" + node.id()
                        + "': the plan IR's gather is a pure fan-out gather");
            }
            requireBinding(join.id());
            var branches = new ArrayList<DelegateNode>();
            for (var branch : branchNodes) {
                current = branch.id();
                branches.add(delegate(branch, source));
            }
            current = node.id();
            steps.add(new WorkflowStep(node.id(), new FanOutNode(branches, FanOutNode.Rule.all(), join.id())));
            var step = steps.size() - 1;
            slots.add(new Slot.FanOut(node, step, source));
            for (var branch : branchNodes) {
                slots.add(new Slot.Branch(branch, step, join.id()));
            }
            var order = gathered.stream().map(WorkflowManifest.Edge::from).toList();
            var separator = join.config().get("separator") instanceof String s ? s : "\n";
            slots.add(new Slot.Join(join, step, separator, order));
            return join;
        }

        private DelegateNode delegate(WorkflowManifest.Node node, Source source) {
            if (source instanceof Source.Joined joined) {
                throw refuse(node.id(), "reads the text of join '" + joined.join() + "': the plan IR hands a "
                        + "fan-out's results to the next step as a map, not as the joined text");
            }
            requireBinding(node.id());
            var config = node.config();
            var agent = config.get("agent") instanceof String s && !s.isBlank() ? s : node.id();
            var skill = config.get("skill") instanceof String s && !s.isBlank() ? s : WorkflowRunner.DEFAULT_SKILL;
            if (agent.indexOf('.') >= 0) {
                throw refuse(node.id(), "the agent name '" + agent + "' holds a '.', which a plan delegate "
                        + "cannot name");
            }
            if (skill.indexOf('.') >= 0) {
                throw refuse(node.id(), "the skill name '" + skill + "' holds a '.', which a plan delegate "
                        + "cannot name");
            }
            var arguments = new LinkedHashMap<String, Object>();
            if (config.get("args") instanceof Map<?, ?> configured) {
                for (var entry : configured.entrySet()) {
                    if (entry.getValue() == null) {
                        throw refuse(node.id(), "the argument '" + entry.getKey() + "' is null, which a plan "
                                + "delegate cannot hold");
                    }
                    arguments.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            arguments.put(INPUT_ARGUMENT, Workflow.ref(ref(source)));
            return new DelegateNode(agent, skill, arguments, node.id());
        }

        private HumanGateNode gate(WorkflowManifest.Node node) {
            var config = node.config();
            var message = config.get("message") instanceof String s && !s.isBlank()
                    ? s
                    : "Approve workflow step " + node.id() + " of " + manifest.name() + "?";
            if (message.getBytes(StandardCharsets.UTF_8).length > HumanQuestion.MAX_PROMPT_BYTES) {
                throw refuse(node.id(), "the approval message is over " + HumanQuestion.MAX_PROMPT_BYTES
                        + " bytes, the most a plan gate's question holds");
            }
            long seconds = config.get("timeoutSeconds") instanceof Number n
                    ? Math.max(1, n.intValue())
                    : WorkflowRunner.DEFAULT_APPROVAL_TIMEOUT_SECONDS;
            if (seconds > MAX_GATE_SECONDS) {
                throw refuse(node.id(), "timeoutSeconds " + seconds + " is over the plan gate's limit of "
                        + HumanGateNode.MAX_TIMEOUT_DAYS + " days");
            }
            return new HumanGateNode(message, Duration.ofSeconds(seconds), List.of());
        }

        private void requireAtMostOneIncoming(WorkflowManifest.Node node) {
            var edges = incoming.get(node.id());
            if (edges.size() > 1) {
                throw refuse(node.id(), edges.size() + " incoming edges: only a join that gathers a fan-out "
                        + "merges branches in the plan IR");
            }
        }

        private WorkflowManifest.Node soleSuccessor(WorkflowManifest.Node node) {
            var edges = outgoing.get(node.id());
            if (edges.size() > 1) {
                throw refuse(node.id(), edges.size() + " outgoing edges: only a fan-out node branches in the "
                        + "plan IR");
            }
            return edges.isEmpty() ? null : byId.get(edges.get(0).to());
        }

        private static String ref(Source source) {
            return switch (source) {
                case Source.RunInput ignored -> RUN_INPUT_REF;
                case Source.Bound bound -> bound.binding();
                case Source.Joined joined -> throw new IllegalStateException("a join's text is never read: "
                        + joined.join());
            };
        }
    }

    /** Plan to manifest. */
    private static final class Decompiler {

        private final List<WorkflowManifest.Node> nodes = new ArrayList<>();
        private final List<WorkflowManifest.Edge> edges = new ArrayList<>();
        private final Set<String> ids = new HashSet<>();

        WorkflowManifest decompile(String id, String name, Workflow plan, String createdBy) {
            // What toPlan refuses, a manifest made here never states.
            requireDispatchBound(plan.steps());
            String previous = null;
            String source = RUN_INPUT_REF;
            String gather = null;
            for (var step : plan.steps()) {
                var label = step.label();
                switch (step.node()) {
                    case DelegateNode delegate -> {
                        requireNoGather(label, gather);
                        nodes.add(agentNode(label, delegate, source));
                        link(previous, label);
                        previous = label;
                        source = label;
                    }
                    case FanOutNode fanOut -> {
                        requireNoGather(label, gather);
                        if (!(fanOut.rule() instanceof FanOutNode.Rule.All all) || all.deadline() != null) {
                            throw refuse(label, "the gather rule " + fanOut.rule() + " has no manifest form: a "
                                    + "manifest join waits for every branch, with no deadline");
                        }
                        var join = fanOut.resultBinding();
                        // Workflow.Builder.fanOut labels the step with its binding:
                        // the fan-out node then takes a name of its own.
                        var split = label.equals(join) ? label + FAN_OUT_SUFFIX : label;
                        requireNewId(split);
                        nodes.add(new WorkflowManifest.Node(split, WorkflowManifest.NodeType.FAN_OUT, split, Map.of()));
                        link(previous, split);
                        for (var branch : fanOut.branches()) {
                            nodes.add(agentNode(branch.resultBinding(), branch, source));
                            link(split, branch.resultBinding());
                        }
                        requireNewId(join);
                        requireBinding(join);
                        nodes.add(new WorkflowManifest.Node(join, WorkflowManifest.NodeType.JOIN, join, Map.of()));
                        for (var branch : fanOut.branches()) {
                            link(branch.resultBinding(), join);
                        }
                        previous = join;
                        gather = join;
                    }
                    case HumanGateNode gate -> {
                        if (!gate.reviewers().isEmpty()) {
                            throw refuse(label, "names the reviewers " + gate.reviewers()
                                    + ", which a manifest approval node cannot state");
                        }
                        requireNewId(label);
                        var config = new LinkedHashMap<String, Object>();
                        config.put("message", gate.prompt());
                        if (gate.timeout() != null) {
                            if (gate.timeout().getNano() != 0) {
                                throw refuse(label, "the timeout " + gate.timeout() + " is not a whole number "
                                        + "of seconds, which is all a manifest approval node states");
                            }
                            config.put("timeoutSeconds", (int) gate.timeout().toSeconds());
                        }
                        nodes.add(new WorkflowManifest.Node(label, WorkflowManifest.NodeType.APPROVAL, label, config));
                        link(previous, label);
                        previous = label;
                    }
                    case ConditionalNode conditional -> throw refuse(label, "the conditional '"
                            + conditional.predicate() + "' has no manifest form: a manifest condition node routes "
                            + "on success, failure, contains: and default, not on plan predicates");
                    case ToolCallNode call -> throw refuse(label, "calls the tool '" + call.toolName()
                            + "': a manifest agent node delegates to an agent of a fleet");
                }
            }
            return WorkflowManifest.create(id, name, plan.goal(), nodes, edges, createdBy);
        }

        private static void requireNoGather(String label, String gather) {
            if (gather != null) {
                throw refuse(label, "follows the gather '" + gather + "': a manifest node after a join receives "
                        + "the joined text, the plan's next step the gathered map");
            }
        }

        private WorkflowManifest.Node agentNode(String nodeId, DelegateNode delegate, String source) {
            requireNewId(nodeId);
            requireBinding(nodeId);
            if (!nodeId.equals(delegate.resultBinding())) {
                throw refuse(nodeId, "binds its result as '" + delegate.resultBinding() + "', not under its "
                        + "label: a manifest agent node's text is known by its node id");
            }
            if (delegate.outputType() != null) {
                throw refuse(nodeId, "declares the output type " + delegate.outputType()
                        + ", which a manifest agent node cannot state");
            }
            var arguments = new LinkedHashMap<>(delegate.arguments());
            var input = arguments.remove(INPUT_ARGUMENT);
            if (!(input instanceof SymRef ref) || !ref.ref().equals(source)) {
                throw refuse(nodeId, "its '" + INPUT_ARGUMENT + "' argument is not @" + source
                        + ": a manifest agent node receives the upstream text as its input");
            }
            for (var entry : arguments.entrySet()) {
                if (readsBinding(entry.getValue())) {
                    throw refuse(nodeId, "the argument '" + entry.getKey() + "' reads a binding: a manifest "
                            + "agent node's arguments are literals");
                }
            }
            var config = new LinkedHashMap<String, Object>();
            if (!delegate.agent().equals(nodeId)) {
                config.put("agent", delegate.agent());
            }
            if (!delegate.skill().equals(WorkflowRunner.DEFAULT_SKILL)) {
                config.put("skill", delegate.skill());
            }
            if (!arguments.isEmpty()) {
                config.put("args", Map.copyOf(arguments));
            }
            return new WorkflowManifest.Node(nodeId, WorkflowManifest.NodeType.AGENT, nodeId, config);
        }

        private void requireNewId(String nodeId) {
            if (!MANIFEST_ID.matcher(nodeId).matches()) {
                throw refuse(nodeId, "is not a manifest node id ([A-Za-z0-9_-]+)");
            }
            if (!ids.add(nodeId)) {
                throw refuse(nodeId, "two manifest nodes would share this id");
            }
        }

        private void link(String from, String to) {
            if (from != null) {
                edges.add(new WorkflowManifest.Edge(from, to, null));
            }
        }

        private static boolean readsBinding(Object value) {
            if (value instanceof SymRef) {
                return true;
            }
            if (value instanceof Map<?, ?> map) {
                for (var element : map.values()) {
                    if (readsBinding(element)) {
                        return true;
                    }
                }
            }
            if (value instanceof List<?> list) {
                for (var element : list) {
                    if (readsBinding(element)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }
}
