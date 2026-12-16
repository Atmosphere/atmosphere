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
package org.atmosphere.agent.annotation;

import org.atmosphere.ai.preset.Harness;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a class as an Atmosphere Agent. An agent is a unified abstraction that
 * desugars to an AI endpoint with command routing and multi-protocol exposure
 * (A2A, MCP, AG-UI) based on classpath detection.
 *
 * <p>Everything is derived from the skill file or sensible defaults:</p>
 * <ul>
 *   <li>System prompt comes from the skill file verbatim</li>
 *   <li>Conversation memory is enabled by default</li>
 *   <li>{@code @Prompt} is optional — auto-generates {@code session.stream(message)}</li>
 *   <li>Protocol exposure is automatic based on classpath</li>
 * </ul>
 *
 * <p>Full-stack agent with WebSocket UI:</p>
 * <pre>{@code
 * @Agent(name = "devops", skillFile = "devops-skill.md")
 * public class DevOpsAgent {
 *
 *     @Prompt
 *     public void onMessage(String msg, StreamingSession session) {
 *         session.stream(msg);
 *     }
 *
 *     @Command(value = "/status", description = "Show service status")
 *     public String status() { return "All systems operational."; }
 * }
 * }</pre>
 *
 * <p>Headless agent (no WebSocket UI, A2A protocol only):</p>
 * <pre>{@code
 * @Agent(name = "research", endpoint = "/atmosphere/a2a/research",
 *        description = "Web research agent")
 * public class ResearchAgent {
 *
 *     @AgentSkill(id = "search", name = "Search", description = "Search the web")
 *     @AgentSkillHandler
 *     public void search(TaskContext task, @AgentSkillParam(name="query") String query) {
 *         task.addArtifact(Artifact.text("Results for: " + query));
 *         task.complete("Search complete");
 *     }
 * }
 * }</pre>
 *
 * <p>Headless mode is auto-detected when a class has {@code @Skill} methods
 * but no {@code @Prompt} method, or can be forced with {@code headless = true}.</p>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Agent {

    /**
     * Agent name. Used in the registration path ({@code /atmosphere/agent/{name}})
     * and in protocol metadata (A2A Agent Card).
     */
    String name();

    /**
     * Classpath resource path to the skill file (typically {@code .md}).
     * The entire file becomes the system prompt verbatim. Sections within the
     * file are also extracted for protocol metadata:
     * <ul>
     *   <li>{@code ## Skills} — A2A Agent Card skills</li>
     *   <li>{@code ## Tools} — cross-referenced with {@code @AiTool} methods</li>
     *   <li>{@code ## Channels} — included in system prompt (routing validation planned)</li>
     *   <li>{@code ## Guardrails} — included in the system prompt AND enforced as an
     *       admission {@code ScopePolicy}: the section's presence pins the agent to its
     *       declared purpose (the frontmatter {@code description}, else
     *       {@link #description()}), explicit topic prohibitions become forbidden
     *       topics, and instruction-style lines stay prompt-only guidance. Tier comes
     *       from an optional {@code scopeTier} frontmatter hint; {@code none} (or
     *       {@code off} / {@code disabled}) opts the skill out of admission scope,
     *       with or without {@code ## Guardrails}, but a valid restrictive
     *       {@code @AgentScope} on the class is stricter and is enforced as
     *       written (logged as a WARN at registration). Without a
     *       {@code scopeTier} this scope is only derived, so an explicit
     *       {@code @AgentScope} on the class overrides it:
     *       {@code unrestricted = true} (with a justification) installs no
     *       admission policy, and a restrictive annotation installs its own policy
     *       with the skill's topic prohibitions added to its forbidden topics. With
     *       any other {@code scopeTier} the skill's scope is explicit too, so the
     *       stricter wins: a restrictive annotation is enforced beside it as a
     *       second leg of the same policy, and a request must pass both (forbidden
     *       topics of both, {@code DENY} over a redirect, the annotation's
     *       redirect, the post-response check on both legs when either asks for
     *       it); an {@code unrestricted = true} annotation is overridden. Both are
     *       logged at registration. When the skill declares no
     *       {@code ## Guardrails} and does not opt out, an {@code @AgentScope}
     *       annotation on the class is honored instead.</li>
     * </ul>
     */
    String skillFile() default "";

    /**
     * Optional human-readable description of the agent. Used in protocol
     * metadata (A2A Agent Card description).
     */
    String description() default "";

    /**
     * Custom endpoint path for the agent's A2A protocol endpoint.
     * When non-empty, overrides the default {@code /atmosphere/agent/{name}/a2a}.
     * This is primarily useful for headless agents that only expose A2A.
     *
     * <p>Example: {@code endpoint = "/atmosphere/a2a/research"}</p>
     */
    String endpoint() default "";

    /**
     * Agent version, used in Agent Card metadata and protocol responses.
     */
    String version() default "1.0.0";

    /**
     * When {@code true}, no WebSocket UI handler is registered — the agent
     * operates as a headless A2A/MCP service only.
     *
     * <p>Headless mode is also auto-detected: if the class has
     * {@code @Skill}/{@code @AgentSkillHandler} methods but no
     * {@code @Prompt} method, it is treated as headless.</p>
     */
    boolean headless() default false;

    /**
     * The harness features attached to this agent — the deep-agent category
     * of primitives, batteries-included by default: {@link Harness#ALL}
     * expands to long-term memory (+ compaction), prompt-cache default
     * seeding, the delegation primitive, the plan surface and the
     * conversation-scoped file workspace. Narrow the set to pick individual
     * features (e.g. {@code harness = {Harness.MEMORY}}), or declare
     * {@code harness = {}} to opt this agent down to a bare loop.
     *
     * <p>The app-wide {@code org.atmosphere.ai.harness.enabled} init-param
     * (Spring: {@code atmosphere.ai.harness.enabled}) refines this:
     * {@code false} is the kill switch that beats every annotation, and
     * {@code org.atmosphere.ai.harness.exclude-paths} opts individual paths
     * out. See {@code HarnessPreset.featuresFor} for the exact precedence.</p>
     */
    Harness[] harness() default {Harness.ALL};

    /**
     * Target Java type for structured output from this agent.
     * See {@link org.atmosphere.ai.annotation.AiEndpoint#responseAs()} for details.
     *
     * <p>The agent's WebSocket path and in-process calls answer with this
     * type. Its A2A, AG-UI and OpenAI-compatible surfaces keep answering with
     * text unless {@link #responseAsOn()} lists them.</p>
     */
    Class<?> responseAs() default Void.class;

    /**
     * The protocol surfaces that also answer with {@link #responseAs()}, on
     * top of the WebSocket path and in-process calls. Empty by default, so an
     * agent's A2A, AG-UI and OpenAI-compatible clients receive text. Listing a
     * surface without declaring {@link #responseAs()} fails the agent's
     * registration.
     *
     * <p>Example: {@code @Agent(name = "cities", responseAs = CityInfo.class,
     * responseAsOn = {ProtocolSurface.A2A, ProtocolSurface.OPENAI})}</p>
     */
    ProtocolSurface[] responseAsOn() default {};

    /**
     * Offer the model the built-in {@code ask_human} tool
     * ({@link org.atmosphere.ai.human.AskHumanTool}): the model asks the person
     * a question in its own words and receives the answer as text. The
     * question waits live, bounded by its timeout and the turn's deadline; it
     * never parks the run. It is answered over the same wire as a question a
     * {@code @Prompt} body asks through {@link org.atmosphere.ai.human.HumanDesk}
     * ({@code /__approval/<requestId>/respond} or {@code .../deny}), by the run's
     * principal. A headless agent and the agent's MCP surface do not offer it:
     * they have no turn to ask a person in. The agent's OpenAI-compatible, batch
     * and channel surfaces carry no answer, so there the tool answers at once
     * that nobody can be asked.
     *
     * <p>Defaults to {@code false}: the tool is not offered.</p>
     */
    boolean humanInput() default false;
}
