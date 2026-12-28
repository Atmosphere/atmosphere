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
package org.atmosphere.a2a.registry;

import org.atmosphere.a2a.annotation.AgentSkill;
import org.atmosphere.a2a.annotation.AgentSkillHandler;
import org.atmosphere.a2a.annotation.AgentSkillParam;
import org.atmosphere.a2a.runtime.TaskContext;
import org.atmosphere.a2a.types.AgentCapabilities;
import org.atmosphere.a2a.types.AgentCard;
import org.atmosphere.a2a.types.AgentExtension;
import org.atmosphere.a2a.types.AgentInterface;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Discovers {@link AgentSkill}-annotated methods and produces v1.0.0 spec-shaped
 * {@link AgentCard} documents. Pre-1.0 callers passing a single endpoint URL +
 * guardrails list are supported via convenience overloads — the URL is wrapped
 * as a JSON-RPC {@link AgentInterface}, and guardrails surface as an
 * {@link AgentExtension} on {@link AgentCapabilities#extensions()}.
 */
public final class A2aRegistry {

    private static final Logger logger = LoggerFactory.getLogger(A2aRegistry.class);

    /** A registered skill entry binding metadata, the reflective method handle, and its parameters. */
    public record SkillEntry(String id, String name, String description, List<String> tags,
                             Method method, Object instance, List<ParamEntry> params) {
    }

    /** Metadata for a single parameter of a skill handler method. */
    public record ParamEntry(String name, String description, boolean required, Class<?> type) {
    }

    private final Map<String, SkillEntry> skills = new LinkedHashMap<>();

    /** The AI tool gates an A2A call cannot pass; by name, atmosphere-ai is optional here. */
    private static final Map<String, String> AI_TOOL_GATES = Map.of(
            "org.atmosphere.ai.annotation.RequiresApproval", "RequiresApproval",
            "org.atmosphere.ai.annotation.Authorize", "Authorize");

    /** Skills whose handler declares a gate an A2A call cannot pass, with the gate's name. */
    private final Map<String, String> refusedSkills = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Scan {@code instance} for {@code @AgentSkill} + {@code @AgentSkillHandler}
     * methods.
     *
     * <p>A handler that also carries {@code @RequiresApproval} or
     * {@code @Authorize} stays on the agent card and every task for it is
     * failed ({@link #refusalOf}): invoking the method would apply neither,
     * an A2A call having nobody to ask and no role to present.</p>
     */
    public void scan(Object instance) {
        for (var method : instance.getClass().getDeclaredMethods()) {
            var skillAnn = method.getAnnotation(AgentSkill.class);
            var handlerAnn = method.getAnnotation(AgentSkillHandler.class);
            if (skillAnn != null && handlerAnn != null) {
                var params = extractParams(method);
                var entry = new SkillEntry(skillAnn.id(), skillAnn.name(),
                        skillAnn.description(), List.of(skillAnn.tags()),
                        method, instance, params);
                skills.put(skillAnn.id(), entry);
                refusedSkills.remove(skillAnn.id());
                for (var annotation : method.getAnnotations()) {
                    var gate = AI_TOOL_GATES.get(annotation.annotationType().getName());
                    if (gate != null) {
                        refusedSkills.put(skillAnn.id(), gate);
                        logger.warn("A2A skill {} ({}.{}) carries @{}, which an A2A call cannot satisfy: "
                                        + "every task for it is failed", skillAnn.id(),
                                method.getDeclaringClass().getSimpleName(), method.getName(), gate);
                        break;
                    }
                }
                logger.debug("Registered A2A skill: {} ({})", skillAnn.name(), skillAnn.id());
            }
        }
    }

    public Map<String, SkillEntry> skills() {
        return Collections.unmodifiableMap(skills);
    }

    public Optional<SkillEntry> skill(String id) {
        return Optional.ofNullable(skills.get(id));
    }

    /**
     * Why the skill {@code id} is not run for an A2A call: the name of the
     * gate its handler declares ({@code RequiresApproval} or
     * {@code Authorize}); empty for a skill that runs.
     */
    public Optional<String> refusalOf(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(refusedSkills.get(id));
    }

    public void registerSkill(String id, String name, String description, List<String> tags,
                              Method method, Object instance, List<ParamEntry> params) {
        var entry = new SkillEntry(id, name, description, tags, method, instance, params);
        skills.put(id, entry);
        // Registered by the application's own code, which decides what it exposes.
        refusedSkills.remove(id);
        logger.debug("Programmatically registered A2A skill: {} ({})", name, id);
    }

    public AgentCard buildAgentCard(String name, String description, String version, String url) {
        return buildAgentCard(name, description, version, url, null);
    }

    public AgentCard buildAgentCard(String name, String description, String version,
                                    String url, List<String> guardrails) {
        return buildAgentCard(name, description, version,
                List.of(new AgentInterface(url, AgentInterface.JSONRPC, "1.0")),
                guardrails);
    }

    public AgentCard buildAgentCard(String name, String description, String version,
                                    List<AgentInterface> interfaces,
                                    List<String> guardrails) {
        var skillList = skills.values().stream()
                .map(s -> new org.atmosphere.a2a.types.AgentSkill(
                        s.id(), s.name(), s.description(), s.tags()))
                .toList();
        List<AgentExtension> extensions = null;
        if (guardrails != null && !guardrails.isEmpty()) {
            extensions = List.of(new AgentExtension(
                    AgentExtension.GUARDRAILS_URI,
                    "Atmosphere agent guardrails",
                    false,
                    Map.of("guardrails", List.copyOf(guardrails))));
        }
        // Advertise streaming only when there is a skill to run: the SSE path
        // (SendStreamingMessage / SubscribeToTask) forwards a skill's artifact
        // frames live and replays them on resubscribe, so streaming genuinely
        // works whenever a skill is registered — but a skill-less card can
        // stream nothing, so it must not claim it (Correctness Invariant #5,
        // Runtime Truth). Previously hardcoded true regardless of skills.
        var streaming = !skills.isEmpty();
        var capabilities = new AgentCapabilities(streaming, false, extensions, true);
        return new AgentCard(name, description, interfaces,
                null, version, null, capabilities,
                null, null, null, null, skillList, null, null);
    }

    private List<ParamEntry> extractParams(Method method) {
        var params = new ArrayList<ParamEntry>();
        for (var param : method.getParameters()) {
            var ann = param.getAnnotation(AgentSkillParam.class);
            if (param.getType() == TaskContext.class) {
                continue;
            }
            if (ann != null) {
                params.add(new ParamEntry(ann.name(), ann.description(), ann.required(), param.getType()));
            }
        }
        return List.copyOf(params);
    }
}
