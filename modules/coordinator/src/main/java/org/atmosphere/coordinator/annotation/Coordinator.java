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
package org.atmosphere.coordinator.annotation;

import org.atmosphere.agent.annotation.ProtocolSurface;
import org.atmosphere.ai.preset.Harness;
import org.atmosphere.coordinator.journal.JournalFormat;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a class as an Atmosphere Coordinator — an agent that manages a
 * {@link Fleet} of other agents. Subsumes {@code @Agent}: the
 * {@link CoordinatorProcessor} handles base agent setup internally,
 * then adds fleet wiring.
 *
 * <pre>{@code
 * @Coordinator(name = "ceo", skillFile = "prompts/ceo-skill.md")
 * @Fleet({
 *     @AgentRef(type = ResearchAgent.class),
 *     @AgentRef(value = "finance", version = "2.0.0")
 * })
 * public class CeoCoordinator {
 *
 *     @Prompt
 *     public void onPrompt(String message, AgentFleet fleet, StreamingSession session) {
 *         var research = fleet.agent("research").call("web_search", Map.of("query", message));
 *         session.stream("Synthesize: " + research.text());
 *     }
 * }
 * }</pre>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Coordinator {

    /** Coordinator name. Used in the registration path and protocol metadata. */
    String name();

    /**
     * Classpath resource path to the skill file (.md). The entire file becomes
     * the system prompt. A {@code ## Guardrails} section is also enforced as an
     * admission {@code ScopePolicy} with the same precedence as on
     * {@code @Agent}: a {@code scopeTier: none} frontmatter hint opts the skill
     * out, with or without {@code ## Guardrails}, but a valid restrictive
     * {@code @AgentScope} on the class is stricter and is enforced as written;
     * any other {@code scopeTier} picks the tier of the skill's scope, and a
     * restrictive class annotation is enforced beside it as a second leg of the
     * same policy that a request must also pass (both logged at registration);
     * otherwise an explicit {@code @AgentScope} on the class
     * overrides the scope the guardrails alone would derive
     * ({@code unrestricted = true} with a justification installs none, a
     * restrictive one installs its own policy plus the skill's topic
     * prohibitions); otherwise the guardrails-derived scope applies, and a
     * {@code @AgentScope} annotation on the class applies when the skill declares
     * no guardrails and does not opt out. The skill scope's purpose is the skill frontmatter
     * {@code description}, else {@link #description()}; a {@code skill:}
     * reference keeps its frontmatter for both.
     */
    String skillFile() default "";

    /** Human-readable description. Used in Agent Card metadata. */
    String description() default "";

    /** Coordinator version for Agent Card metadata. */
    String version() default "1.0.0";

    /**
     * Harness features attached to this coordinator. Like {@code @Agent} —
     * which this annotation subsumes — a coordinator is batteries-included
     * by default: a declared fleet almost always wants the
     * {@code delegate_task} tool and the governed dispatch edge, so
     * {@link Harness#ALL} is the default. Opt down with {@code harness = {}}
     * (bare loop) or narrow to specific features
     * ({@code harness = {Harness.DELEGATION}}). The app-wide kill switch
     * ({@code org.atmosphere.ai.harness.enabled=false}) and
     * {@code exclude-paths} beat this attribute.
     */
    Harness[] harness() default {Harness.ALL};

    /**
     * Target Java type for structured output from the coordinator's LLM synthesis.
     * When set to a type other than {@code Void.class}, the framework wraps the
     * streaming session with a {@code StructuredOutputCapturingSession} that
     * parses the LLM JSON response into the specified type and emits
     * {@code EntityStart}, {@code StructuredField}, and {@code EntityComplete} events.
     *
     * <p>The coordinator's WebSocket path and in-process calls answer with
     * this type. Its A2A and AG-UI surfaces keep answering with text unless
     * {@link #responseAsOn()} lists them.</p>
     *
     * @see org.atmosphere.ai.annotation.AiEndpoint#responseAs()
     */
    Class<?> responseAs() default Void.class;

    /**
     * The protocol surfaces that also answer with {@link #responseAs()}, on
     * top of the WebSocket path and in-process calls: {@link ProtocolSurface#A2A}
     * and {@link ProtocolSurface#AG_UI}. Empty by default, so the coordinator's
     * A2A and AG-UI clients receive text. A coordinator serves no
     * OpenAI-compatible surface (its turns run its {@code @Prompt} and fleet),
     * so listing {@link ProtocolSurface#OPENAI} fails its registration, as
     * does listing a surface without declaring {@link #responseAs()}.
     */
    ProtocolSurface[] responseAsOn() default {};

    /**
     * Journal format to auto-emit as a tool card after the {@code @Prompt} method completes.
     * When set, the framework renders the coordination journal using the specified format
     * and emits it as a {@code ToolStart}/{@code ToolResult} event pair.
     *
     * <p>Defaults to {@code JournalFormat.class} (disabled). Use
     * {@code JournalFormat.Markdown.class} or a custom implementation.</p>
     */
    Class<? extends JournalFormat> journalFormat() default JournalFormat.class;

    /**
     * Offer the model the built-in {@code ask_human} tool
     * ({@link org.atmosphere.ai.human.AskHumanTool}): the model asks the person
     * a question in its own words and receives the answer as text. The
     * question waits live, bounded by its timeout and the turn's deadline; it
     * never parks the run. It is answered over the same wire as a question a
     * {@code @Prompt} body asks through {@link org.atmosphere.ai.human.HumanDesk}
     * ({@code /__approval/<requestId>/respond} or {@code .../deny}), by the run's
     * principal. The coordinator's MCP surface does not offer it: an MCP call
     * has no turn to ask a person in. Its channel surface carries no answer, so
     * there the tool answers at once that nobody can be asked.
     *
     * <p>Defaults to {@code false}: the tool is not offered.</p>
     */
    boolean humanInput() default false;
}
