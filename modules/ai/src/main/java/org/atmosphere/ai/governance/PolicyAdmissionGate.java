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
package org.atmosphere.ai.governance;

import org.atmosphere.ai.AiEnvironment;
import org.atmosphere.ai.AiRequest;
import org.atmosphere.ai.governance.scope.ScopePolicy;
import org.atmosphere.ai.governance.scope.ScopePolicyInstaller;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Applies the framework's installed {@link GovernancePolicy} chain to an
 * {@link AiRequest} without invoking an {@link org.atmosphere.ai.AgentRuntime}.
 * Same pre-admission semantics as {@link org.atmosphere.ai.AiPipeline} — exists
 * for code paths that produce responses locally (demo responders, canned
 * replies, in-process simulators) and therefore never reach the pipeline.
 *
 * <p>Without this gate, any {@code @Prompt} handler that writes directly to
 * {@link org.atmosphere.ai.StreamingSession#send(String)} bypasses the policy
 * plane — the sample's demo fallback was the first victim. The gate makes
 * "reach for governance" a one-liner: read the framework's
 * {@linkplain GovernancePolicies#installed installed policies}, evaluate the chain, return
 * the {@link Result} so the caller decides how to render denial / redaction.</p>
 *
 * <p>Fail-closed: a policy that throws during evaluation denies the turn.
 * Same contract as {@link org.atmosphere.ai.AiPipeline#execute} (Correctness
 * Invariant #2).</p>
 */
public final class PolicyAdmissionGate {

    private static final Logger logger = LoggerFactory.getLogger(PolicyAdmissionGate.class);

    private PolicyAdmissionGate() { }

    /** Outcome of the admission pass: possibly-rewritten request or a denial. */
    public sealed interface Result {
        /** Admitted unchanged or with a non-material transform — forward {@link #request()} to the responder. */
        record Admitted(AiRequest request) implements Result { }

        /** Denied by {@link #policyName()} for {@link #reason()}. Caller emits an error on the session. */
        record Denied(String policyName, String reason) implements Result { }
    }

    /**
     * Run the admission chain against the message and return the outcome.
     * The policies are those of {@link GovernancePolicies#installed}, as for
     * the endpoints. An empty list is treated as implicit admit.
     *
     * <p>The caller has to call {@link #postResponse} once, whatever ends the turn, a
     * denial included. With a {@link ConcurrencyLimitPolicy}, use
     * {@link #admit(AtmosphereFramework, AiRequest, TurnAdmission)}: after a denial by
     * the limit itself, the response phase frees the slot of another turn.</p>
     */
    public static Result admit(AtmosphereFramework framework, AiRequest request) {
        return admit(framework, request, null);
    }

    /**
     * Run the admission chain for a turn whose end closes {@code admission}, admitted
     * or not. {@link TurnAdmission#NONE} for what is not a turn of its own.
     */
    public static Result admit(AtmosphereFramework framework, AiRequest request, TurnAdmission admission) {
        if (framework == null || request == null) {
            return new Result.Admitted(request);
        }
        var config = framework.getAtmosphereConfig();
        if (config == null) {
            return new Result.Admitted(request);
        }

        // Consume any per-request ScopePolicy install before iterating the
        // framework-scoped policy chain. Mirrors AiPipeline / AiStreamingSession
        // so direct admission-gate callers (demo responders, in-process
        // simulators, channel bridges that bypass AiPipeline) honour the same
        // per-request scope contract the streaming path does.
        var current = request;
        var mutableMeta = new java.util.HashMap<String, Object>(
                current.metadata() != null ? current.metadata() : Map.of());
        // The request scope's guardrail is the framework's application's, so
        // it screens with that application's embedding runtime or decision
        // model. A framework with none yet gets its own (AiEnvironment.of),
        // never the one the static API would read: with one other
        // application open that is the other application's. A destroyed
        // framework gets the process default and opens nothing, since its
        // shutdown hooks already ran. Resolved only when a scope is
        // installed, so a request without one opens nothing.
        var requestScope = mutableMeta.containsKey(ScopePolicy.REQUEST_SCOPE_METADATA_KEY)
                ? ScopePolicyInstaller.extract(mutableMeta, AiEnvironment.of(config))
                : null;
        if (requestScope != null) {
            current = new AiRequest(current.message(), current.systemPrompt(),
                    current.model(), current.userId(), current.sessionId(),
                    current.agentId(), current.conversationId(),
                    Map.copyOf(mutableMeta), current.history());
        }
        var installedPolicies = GovernancePolicies.installed(framework);
        if (requestScope == null && installedPolicies.isEmpty()) {
            return new Result.Admitted(current);
        }
        var effectiveChain = new ArrayList<GovernancePolicy>(installedPolicies.size() + 1);
        if (requestScope != null) {
            effectiveChain.add(requestScope);
        }
        effectiveChain.addAll(installedPolicies);
        return runChain(effectiveChain, current, admission);
    }

    /**
     * Evaluate an explicit, already-composed policy chain against a request and
     * record every decision to {@link GovernanceDecisionLog}. Shared by
     * {@link #admit(AtmosphereFramework, AiRequest)} (which resolves the chain
     * off the framework config) and the explicit-chain tool-call overload used
     * by the resource-free {@code AiPipeline} dispatch paths. Fail-closed: a
     * policy that throws denies.
     */
    private static Result runChain(List<GovernancePolicy> effectiveChain, AiRequest request,
                                   TurnAdmission admission) {
        var current = request;
        for (var policy : effectiveChain) {
            var ctx = PolicyContext.preAdmission(current, admission);
            var tracer = GovernanceTracer.start(policy, ctx);
            var startNs = System.nanoTime();
            try {
                var decision = policy.evaluate(ctx);
                var evalMs = (System.nanoTime() - startNs) / 1_000_000.0;
                switch (decision) {
                    case PolicyDecision.Deny deny -> {
                        logger.warn("Request denied by policy {} (source={}, version={}): {}",
                                policy.name(), policy.source(), policy.version(), deny.reason());
                        GovernanceDecisionLog.installed().record(
                                GovernanceDecisionLog.entry(policy, ctx, "deny", deny.reason(), evalMs));
                        tracer.end("deny", deny.reason());
                        return new Result.Denied(policy.name(), deny.reason());
                    }
                    case PolicyDecision.Transform transform -> {
                        GovernanceDecisionLog.installed().record(
                                GovernanceDecisionLog.entry(policy, ctx, "transform",
                                        "request rewritten", evalMs));
                        tracer.end("transform", "request rewritten");
                        current = transform.modifiedRequest();
                    }
                    case PolicyDecision.Prefer prefer -> {
                        // Soft governance: admit unchanged, record the preferred path.
                        GovernanceDecisionLog.installed().record(
                                GovernanceDecisionLog.preferEntry(policy, ctx,
                                        prefer.preferred(), prefer.reason(), evalMs));
                        tracer.end("prefer", prefer.reason());
                    }
                    case PolicyDecision.Admit ignored -> {
                        GovernanceDecisionLog.installed().record(
                                GovernanceDecisionLog.entry(policy, ctx, "admit", "", evalMs));
                        tracer.end("admit", "");
                    }
                }
            } catch (Exception e) {
                var evalMs = (System.nanoTime() - startNs) / 1_000_000.0;
                logger.error("GovernancePolicy.evaluate failed (policy={}): fail-closed",
                        policy.name(), e);
                GovernanceDecisionLog.installed().record(
                        GovernanceDecisionLog.entry(policy, ctx, "error",
                                "evaluate threw: " + e.getMessage(), evalMs));
                tracer.end("error", e.getMessage(), e);
                return new Result.Denied(policy.name(),
                        "policy evaluation failed: " + e.getMessage());
            }
        }
        return new Result.Admitted(current);
    }

    /** Convenience overload that pulls the framework off an {@link AtmosphereResource}. */
    public static Result admit(AtmosphereResource resource, AiRequest request) {
        if (resource == null) {
            return new Result.Admitted(request);
        }
        var config = resource.getAtmosphereConfig();
        return admit(config == null ? null : config.framework(), request);
    }

    /** {@link #admit(AtmosphereFramework, AiRequest, TurnAdmission)} for the framework of the resource. */
    public static Result admit(AtmosphereResource resource, AiRequest request, TurnAdmission admission) {
        var config = resource == null ? null : resource.getAtmosphereConfig();
        return admit(config == null ? null : config.framework(), request, admission);
    }

    /**
     * Run the {@link PolicyContext.Phase#POST_RESPONSE} phase across the
     * published policy chain — the terminal half of
     * {@link #admit(AtmosphereFramework, AiRequest)}. Stateful policies pair
     * their pre-admission acquire with a release here (e.g.
     * {@link ConcurrencyLimitPolicy}'s in-flight slot); response-inspecting
     * policies see the accumulated text.
     *
     * <p>Callers of {@link #admit(AtmosphereFramework, AiRequest)} MUST invoke this once
     * on EVERY terminal path — success, error, cancel, denial — or acquired state leaks
     * (Correctness Invariant #2: after three leaked slots a 3-max concurrency
     * policy denies the subject forever). The streaming pipeline runs this
     * phase itself, and a caller that passes a {@link TurnAdmission} closes that instead,
     * as one with a {@link ConcurrencyLimitPolicy} has to: called after a denial by the
     * limit itself, this frees the slot of another turn.</p>
     *
     * <p>Denials are recorded and logged, not returned: by this phase the
     * response has already been delivered, so the value of a deny is the
     * audit record — and the chain always runs to the end so every stateful
     * policy gets its release regardless of earlier outcomes.</p>
     */
    public static void postResponse(AtmosphereFramework framework, AiRequest request,
                                    String accumulatedResponse) {
        if (framework == null || request == null) {
            return;
        }
        if (framework.getAtmosphereConfig() == null) {
            return;
        }
        var installedPolicies = GovernancePolicies.installed(framework);
        if (installedPolicies.isEmpty()) {
            return;
        }
        var ctx = PolicyContext.postResponse(request,
                accumulatedResponse == null ? "" : accumulatedResponse);
        for (var policy : installedPolicies) {
            var startNs = System.nanoTime();
            try {
                var decision = policy.evaluate(ctx);
                if (decision instanceof PolicyDecision.Deny deny) {
                    var evalMs = (System.nanoTime() - startNs) / 1_000_000.0;
                    logger.warn("Post-response deny by policy {} (source={}, version={}): {}",
                            policy.name(), policy.source(), policy.version(), deny.reason());
                    GovernanceDecisionLog.installed().record(
                            GovernanceDecisionLog.entry(policy, ctx, "deny", deny.reason(), evalMs));
                }
            } catch (Exception e) {
                logger.warn("GovernancePolicy.evaluate failed in post-response phase "
                        + "(policy={}): continuing so remaining policies release state",
                        policy.name(), e);
            }
        }
    }

    /** Resource-aware overload — reads the framework off the resource. */
    public static void postResponse(AtmosphereResource resource, AiRequest request,
                                    String accumulatedResponse) {
        if (resource == null) {
            return;
        }
        var config = resource.getAtmosphereConfig();
        postResponse(config == null ? null : config.framework(), request, accumulatedResponse);
    }

    /**
     * Run the admission chain against a tool-call intent. Builds a synthetic
     * {@link AiRequest} whose metadata carries {@code tool_name}, {@code action},
     * and (when present) a preview of the tool arguments so MS-schema rules like
     * {@code {field: tool_name, operator: eq, value: delete_database, action: deny}}
     * fire before the tool executes.
     *
     * <p>This is the admission seam for <b>OWASP Agentic Top-10 #A02 Tool Misuse</b>.
     * A {@link org.atmosphere.ai.tool.ToolExecutionHelper} call site consults this
     * gate before invoking the tool's executor when governance is in play.</p>
     */
    public static Result admitToolCall(AtmosphereFramework framework, String toolName,
                                        Map<String, Object> args) {
        if (toolName == null || toolName.isBlank()) {
            return new Result.Admitted(new AiRequest(""));
        }
        return admit(framework, toolCallRequest(toolName, args), TurnAdmission.NONE);
    }

    /** Resource-aware overload — reads the framework off the resource. */
    public static Result admitToolCall(AtmosphereResource resource, String toolName,
                                        Map<String, Object> args) {
        if (resource == null) {
            return new Result.Admitted(new AiRequest(""));
        }
        var config = resource.getAtmosphereConfig();
        return admitToolCall(config == null ? null : config.framework(), toolName, args);
    }

    /**
     * Explicit-chain overload — admits a tool call against an already-composed
     * policy chain rather than resolving policies off a framework or resource.
     * Used by the resource-free {@code AiPipeline} dispatch paths (channel
     * bridges, A2A, AG-UI, coordinator-local) where no
     * {@link AtmosphereResource} is in scope, so per-tool-call admission would
     * otherwise be skipped entirely (Correctness Invariant #6 Security and #7
     * Mode Parity). The chain is the pipeline's effective policy list, which has
     * already had any per-request {@code ScopePolicy} composed in, so this path
     * does not re-extract scope.
     */
    public static Result admitToolCall(List<GovernancePolicy> policies, String toolName,
                                        Map<String, Object> args) {
        if (toolName == null || toolName.isBlank()
                || policies == null || policies.isEmpty()) {
            return new Result.Admitted(new AiRequest(
                    toolName == null ? "" : "call_tool:" + toolName));
        }
        return runChain(List.copyOf(policies), toolCallRequest(toolName, args), TurnAdmission.NONE);
    }

    /**
     * Build the synthetic {@link AiRequest} whose metadata carries
     * {@code tool_name}, {@code action}, and (when present) a preview of the
     * tool arguments so MS-schema rules like
     * {@code {field: tool_name, operator: eq, value: delete_database, action: deny}}
     * fire before the tool executes.
     */
    private static AiRequest toolCallRequest(String toolName, Map<String, Object> args) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("tool_name", toolName);
        metadata.put("action", "call_tool");
        if (args != null && !args.isEmpty()) {
            metadata.put("tool_args_preview", previewArgs(args));
            // Full argument map for policies that evaluate structured tool
            // args (ACS pre_tool_call policy_target kind tool_args) — the
            // preview above stays for MS-schema string matching.
            metadata.put("tool_args", Map.copyOf(args));
        }
        return new AiRequest(
                "call_tool:" + toolName,
                "", null, null, null, null, null,
                Map.copyOf(metadata), List.of());
    }

    private static String previewArgs(Map<String, Object> args) {
        var rendered = args.toString();
        return rendered.length() > 200 ? rendered.substring(0, 200) + "…" : rendered;
    }
}
