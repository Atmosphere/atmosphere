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
package org.atmosphere.verifier.prompt;

import org.atmosphere.ai.StructuredOutputParser;
import org.atmosphere.verifier.ast.ConditionalNode;
import org.atmosphere.verifier.ast.DelegateNode;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.HumanGateNode;
import org.atmosphere.verifier.ast.SymRef;
import org.atmosphere.verifier.ast.ToolCallNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.ast.WorkflowStep;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Parses LLM-emitted JSON into a {@link Workflow} AST.
 *
 * <p>Wire format is intentionally flat (no JSON polymorphism, no Jackson
 * type-id discriminator) so the verifier module need not annotate its AST
 * records. The parser reads into a small intermediate
 * {@link PlanJsonRecord} via the {@link StructuredOutputParser} resolved on
 * the classpath (delegates to {@code atmosphere-ai}'s Jackson-backed
 * implementation by default), then walks the result rebuilding the immutable
 * AST and converting {@code "@binding-name"} strings into {@link SymRef}
 * instances.</p>
 *
 * <p>The {@code @}-prefix convention matches the Python reference
 * implementation of <em>"Guardians of the Agents"</em>. It is intentionally
 * obvious to a human reading the JSON what is a literal versus a
 * symbolic reference. A literal string that happens to start with
 * {@code @} can be escaped as {@code @@}.</p>
 *
 * <h2>Step shapes</h2>
 * <p>The fields a step sets select its shape; a step that sets the fields of
 * two shapes is refused rather than guessed. Every field of a shape counts,
 * not only the one that names it: a tool step that also sets
 * {@code timeoutSeconds} or {@code then} is refused. A field counts as set
 * when it is a non-blank string, a non-empty list, or a present number or
 * object, so a model that fills unused fields with {@code null}, {@code ""}
 * or {@code []} still parses.</p>
 * <ul>
 *   <li>{@code agent} + {@code skill}: a {@link DelegateNode}
 *       ({@code arguments}, {@code resultBinding}, {@code outputType});</li>
 *   <li>{@code branches}: a {@link FanOutNode}; each branch is
 *       {@code {agent, skill, arguments, resultBinding, outputType}} and the
 *       optional {@code gather} is
 *       {@code {kind: all|first|firstWhere|atLeast, condition, n, deadlineSeconds}}
 *       ({@code all} when absent);</li>
 *   <li>{@code approvalPrompt}: a {@link HumanGateNode}
 *       ({@code timeoutSeconds}, {@code reviewers});</li>
 *   <li>{@code condition}: a {@link ConditionalNode} ({@code then},
 *       {@code otherwise});</li>
 *   <li>{@code toolName}: a {@link ToolCallNode}.</li>
 * </ul>
 * <p>A step the AST refuses (a dotted agent name, duplicate branch bindings,
 * a malformed {@code firstWhere} condition, ...) surfaces as a
 * {@link StructuredOutputParser.StructuredOutputException}.</p>
 */
public final class WorkflowJsonParser {

    static final String SYM_REF_PREFIX = "@";

    private final StructuredOutputParser delegate;

    public WorkflowJsonParser() {
        this(StructuredOutputParser.resolve());
    }

    public WorkflowJsonParser(StructuredOutputParser delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    /**
     * @return JSON-Schema-style schema instructions for tool-call and
     *         conditional steps, to embed in the system prompt so the LLM
     *         produces conformant output. Same as
     *         {@code schemaInstructions(false)}.
     */
    public String schemaInstructions() {
        return schemaInstructions(false);
    }

    /**
     * @param fleetSteps whether the schema also describes delegate, fan-out
     *                   and human-gate steps; a prompt that offers no agent
     *                   skills leaves them out.
     * @return JSON-Schema-style schema instructions. Built directly from the
     *         wire-format records so the schema and the parser can never
     *         drift.
     */
    public String schemaInstructions(boolean fleetSteps) {
        return delegate.schemaInstructions(fleetSteps ? PlanJsonRecord.class : ToolPlanJsonRecord.class);
    }

    /**
     * Parse the LLM's raw JSON output into a {@link Workflow}.
     *
     * @throws StructuredOutputParser.StructuredOutputException on malformed
     *         JSON or schema mismatch.
     */
    public Workflow parse(String json) {
        PlanJsonRecord raw = delegate.parse(json, PlanJsonRecord.class);
        return toWorkflow(raw);
    }

    private Workflow toWorkflow(PlanJsonRecord raw) {
        if (raw == null || raw.goal() == null) {
            throw new StructuredOutputParser.StructuredOutputException(
                    "Workflow JSON missing required 'goal' field");
        }
        List<WorkflowStep> steps = new ArrayList<>();
        if (raw.steps() != null) {
            for (var stepJson : raw.steps()) {
                steps.add(toStep(stepJson));
            }
        }
        try {
            return new Workflow(raw.goal(), steps);
        } catch (IllegalArgumentException ex) {
            throw new StructuredOutputParser.StructuredOutputException(
                    "Workflow JSON is not a valid plan: " + ex.getMessage(), ex);
        }
    }

    private WorkflowStep toStep(StepJsonRecord step) {
        if (step == null) {
            throw new StructuredOutputParser.StructuredOutputException(
                    "Workflow JSON step is null");
        }
        boolean delegateShape = present(step.agent()) || present(step.skill());
        boolean fanOutShape = present(step.branches()) || step.gather() != null;
        boolean gateShape = present(step.approvalPrompt()) || step.timeoutSeconds() != null
                || present(step.reviewers());
        boolean conditionalShape = present(step.condition()) || present(step.then())
                || present(step.otherwise());
        boolean toolShape = present(step.toolName());
        int shapes = (delegateShape ? 1 : 0) + (fanOutShape ? 1 : 0) + (gateShape ? 1 : 0)
                + (conditionalShape ? 1 : 0) + (toolShape ? 1 : 0);
        if (shapes > 1) {
            throw new StructuredOutputParser.StructuredOutputException(
                    "Workflow step '" + step.label() + "' sets the fields of more than one step "
                            + "shape (toolName; agent/skill; branches/gather; "
                            + "approvalPrompt/timeoutSeconds/reviewers; condition/then/otherwise)");
        }
        if (shapes == 0) {
            throw new StructuredOutputParser.StructuredOutputException(
                    "Workflow step '" + step.label()
                            + "' missing required 'toolName' field");
        }
        try {
            if (delegateShape) {
                return new WorkflowStep(step.label(), new DelegateNode(step.agent(), step.skill(),
                        convertArguments(step.arguments()), step.resultBinding(), step.outputType()));
            }
            if (fanOutShape) {
                if (!present(step.branches())) {
                    throw new IllegalArgumentException("a fan-out needs at least one branch");
                }
                var branches = new ArrayList<DelegateNode>(step.branches().size());
                for (BranchJsonRecord branch : step.branches()) {
                    if (branch == null) {
                        throw new IllegalArgumentException("fan-out branch is null");
                    }
                    branches.add(new DelegateNode(branch.agent(), branch.skill(),
                            convertArguments(branch.arguments()), branch.resultBinding(),
                            branch.outputType()));
                }
                return new WorkflowStep(step.label(),
                        new FanOutNode(branches, toRule(step.gather()), step.resultBinding()));
            }
            if (gateShape) {
                if (!present(step.approvalPrompt())) {
                    throw new IllegalArgumentException("a human gate needs an approvalPrompt");
                }
                return new WorkflowStep(step.label(), new HumanGateNode(step.approvalPrompt(),
                        seconds(step.timeoutSeconds()), step.reviewers()));
            }
            if (conditionalShape) {
                if (!present(step.condition())) {
                    throw new IllegalArgumentException("a conditional needs a condition");
                }
                return new WorkflowStep(step.label(), new ConditionalNode(
                        step.condition(), toSteps(step.then()), toSteps(step.otherwise())));
            }
            return new WorkflowStep(step.label(), new ToolCallNode(
                    step.toolName(), convertArguments(step.arguments()), step.resultBinding()));
        } catch (IllegalArgumentException | NullPointerException ex) {
            // The AST constructors validate every node; bad model output is a
            // typed parse failure, not a bare runtime exception.
            throw new StructuredOutputParser.StructuredOutputException(
                    "Workflow step '" + step.label() + "' is invalid: " + ex.getMessage(), ex);
        }
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean present(List<?> value) {
        return value != null && !value.isEmpty();
    }

    private static Duration seconds(Long seconds) {
        return seconds == null ? null : Duration.ofSeconds(seconds);
    }

    private static FanOutNode.Rule toRule(GatherJsonRecord gather) {
        if (gather == null || !present(gather.kind())) {
            return withDeadline(FanOutNode.Rule.all(), gather);
        }
        FanOutNode.Rule rule = switch (gather.kind().strip().toLowerCase(Locale.ROOT)) {
            case "all" -> FanOutNode.Rule.all();
            case "first", "firstsuccess" -> FanOutNode.Rule.first();
            case "firstwhere" -> FanOutNode.Rule.firstWhere(
                    Objects.requireNonNull(gather.condition(), "gather.condition"));
            case "atleast" -> FanOutNode.Rule.atLeast(
                    Objects.requireNonNull(gather.n(), "gather.n"));
            default -> throw new IllegalArgumentException("unknown gather kind '" + gather.kind()
                    + "' (expected all, first, firstWhere or atLeast)");
        };
        return withDeadline(rule, gather);
    }

    private static FanOutNode.Rule withDeadline(FanOutNode.Rule rule, GatherJsonRecord gather) {
        return gather == null || gather.deadlineSeconds() == null
                ? rule
                : rule.within(Duration.ofSeconds(gather.deadlineSeconds()));
    }

    private List<WorkflowStep> toSteps(List<StepJsonRecord> raw) {
        if (raw == null) {
            return List.of();
        }
        var out = new ArrayList<WorkflowStep>(raw.size());
        for (StepJsonRecord s : raw) {
            out.add(toStep(s));
        }
        return out;
    }

    private Map<String, Object> convertArguments(Map<String, Object> arguments) {
        Map<String, Object> args = new LinkedHashMap<>();
        if (arguments != null) {
            for (var entry : arguments.entrySet()) {
                args.put(entry.getKey(), convertValue(entry.getValue()));
            }
        }
        return args;
    }

    /**
     * Convert {@code "@name"} string markers into {@link SymRef}, recursing
     * into nested lists and maps so a reference at any depth is rebuilt as a
     * {@code SymRef}. Literal {@code "@@..."} strings are unescaped to
     * {@code "@..."}; every other leaf passes through untouched.
     */
    private Object convertValue(Object value) {
        if (value instanceof String s) {
            if (s.startsWith(SYM_REF_PREFIX + SYM_REF_PREFIX)) {
                return s.substring(1);
            }
            if (s.startsWith(SYM_REF_PREFIX) && s.length() > 1) {
                return new SymRef(s.substring(1));
            }
            return s;
        }
        if (value instanceof Map<?, ?> map) {
            var out = new LinkedHashMap<String, Object>(map.size());
            for (var entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), convertValue(entry.getValue()));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            var out = new ArrayList<Object>(list.size());
            for (Object element : list) {
                out.add(convertValue(element));
            }
            return out;
        }
        return value;
    }

    /**
     * Wire-format JSON record. Flat shape, no JSON polymorphism: the fields a
     * step sets select its shape (see {@link StepJsonRecord}).
     */
    public record PlanJsonRecord(String goal, List<StepJsonRecord> steps) {
    }

    /**
     * Wire-format step record. A tool-call step sets {@code toolName} (and
     * optionally {@code arguments} / {@code resultBinding}); a conditional
     * step sets {@code condition} plus {@code then} and (optionally)
     * {@code otherwise} sub-step lists; a delegate sets {@code agent} and
     * {@code skill}; a fan-out sets {@code branches} (and optionally
     * {@code gather}) and binds its gathered map to {@code resultBinding}; a
     * human gate sets {@code approvalPrompt} (and optionally
     * {@code timeoutSeconds} / {@code reviewers}). The forms are mutually
     * exclusive.
     */
    public record StepJsonRecord(String label,
                                  String toolName,
                                  Map<String, Object> arguments,
                                  String resultBinding,
                                  String condition,
                                  List<StepJsonRecord> then,
                                  List<StepJsonRecord> otherwise,
                                  String agent,
                                  String skill,
                                  String outputType,
                                  List<BranchJsonRecord> branches,
                                  GatherJsonRecord gather,
                                  String approvalPrompt,
                                  Long timeoutSeconds,
                                  List<String> reviewers) {

        /** A tool-call or conditional step. */
        public StepJsonRecord(String label,
                              String toolName,
                              Map<String, Object> arguments,
                              String resultBinding,
                              String condition,
                              List<StepJsonRecord> then,
                              List<StepJsonRecord> otherwise) {
            this(label, toolName, arguments, resultBinding, condition, then, otherwise,
                    null, null, null, null, null, null, null, null);
        }
    }

    /** Wire-format fan-out branch: one delegate keyed by its {@code resultBinding}. */
    public record BranchJsonRecord(String agent,
                                   String skill,
                                   Map<String, Object> arguments,
                                   String resultBinding,
                                   String outputType) {
    }

    /**
     * Wire-format gather rule of a fan-out: {@code kind} is {@code all},
     * {@code first}, {@code firstWhere} (with {@code condition}) or
     * {@code atLeast} (with {@code n}); {@code deadlineSeconds} is optional.
     */
    public record GatherJsonRecord(String kind, String condition, Integer n, Long deadlineSeconds) {
    }

    /** Schema-only shape of a plan without fleet steps. */
    record ToolPlanJsonRecord(String goal, List<ToolStepJsonRecord> steps) {
    }

    /** Schema-only shape of a tool-call or conditional step. */
    record ToolStepJsonRecord(String label,
                              String toolName,
                              Map<String, Object> arguments,
                              String resultBinding,
                              String condition,
                              List<ToolStepJsonRecord> then,
                              List<ToolStepJsonRecord> otherwise) {
    }
}
