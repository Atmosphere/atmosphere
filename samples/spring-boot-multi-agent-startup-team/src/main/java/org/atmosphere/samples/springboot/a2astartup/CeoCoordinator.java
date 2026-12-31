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
package org.atmosphere.samples.springboot.a2astartup;

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiRequest;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.PolicyAdmissionGate;
import org.atmosphere.ai.governance.TurnAdmission;
import org.atmosphere.config.service.Disconnect;
import org.atmosphere.config.service.Ready;
import org.atmosphere.coordinator.annotation.AgentRef;
import org.atmosphere.coordinator.annotation.Coordinator;
import org.atmosphere.coordinator.annotation.Fleet;
import org.atmosphere.coordinator.commitment.CommitmentSigner;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.coordinator.fleet.GovernanceFleetInterceptor;
import org.atmosphere.coordinator.fleet.StreamingActivityListener;
import org.atmosphere.coordinator.journal.JournalFormat;
import org.atmosphere.coordinator.journal.JournalingAgentFleet;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.ai.tool.ToolRegistry;
import org.atmosphere.verifier.PlanAndVerify;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.execute.ApprovalDeniedException;
import org.atmosphere.verifier.execute.ApprovalGate;
import org.atmosphere.verifier.execute.GatedToolDispatcher;
import org.atmosphere.verifier.execute.RegistryToolDispatcher;
import org.atmosphere.verifier.execute.ToolDispatchException;
import org.atmosphere.verifier.spi.VerificationResult;
import org.atmosphere.verifier.spi.Violation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;

/**
 * CEO Coordinator — the orchestrator of a multi-agent startup advisory team.
 *
 * <h2>What this class demonstrates</h2>
 * <ul>
 *   <li>{@code @Coordinator} — registers this class as a fleet manager with a
 *       WebSocket endpoint at {@code /atmosphere/agent/ceo}</li>
 *   <li>{@code @Fleet} — declares the 4 specialist agents this coordinator manages</li>
 *   <li>{@code AgentFleet} — injected into {@code @Prompt}, provides
 *       {@code agent().call()} for sequential and {@code parallel()} for concurrent dispatch</li>
 *   <li>{@code CoordinationJournal} — records every dispatch/completion event for observability</li>
 *   <li>{@code session.emit(AiEvent.ToolStart/ToolResult/ToolError)} — renders agent
 *       results as expandable tool cards in the Atmosphere AI Console (a search that
 *       did not run ends its card as failed)</li>
 *   <li>{@code session.stream()} — delegates to the active {@code AgentRuntime}
 *       (ADK, Embabel, Spring AI, or LangChain4j) for the final LLM synthesis</li>
 * </ul>
 *
 * <h2>Execution flow</h2>
 * <pre>
 *   User message (WebSocket)
 *     |
 *     v
 *   Step 1: Research Agent (sequential — web search via the built-in web_search tool)
 *     |
 *   Step 2: Strategy + Finance agents (parallel — both use research results)
 *     |
 *   Step 3: Writer Agent (sequential — synthesizes all findings)
 *     |
 *   Step 4: Coordination Journal (query all events, display in console)
 *     |
 *   Step 5: CEO LLM synthesis (stream executive briefing to browser)
 * </pre>
 *
 * <h2>How specialist agents are discovered</h2>
 * <p>The {@code @Fleet} annotation lists agent classes. At startup, the
 * {@code CoordinatorProcessor} resolves each class to its {@code @Agent} name
 * and transport (local or A2A). Local agents are invoked directly in-JVM;
 * remote agents use A2A JSON-RPC over HTTP.</p>
 *
 * <h2>Skill files</h2>
 * <p>The {@code skillFile} attribute points to a Markdown file in
 * {@code src/main/resources/prompts/} that defines the agent's persona,
 * capabilities ({@code ## Skills}), and boundaries ({@code ## Guardrails}).
 * This file becomes the system prompt for the coordinator's LLM calls.</p>
 */
@Coordinator(name = "ceo",
        skillFile = "skill:startup-ceo",
        description = "Startup CEO that coordinates specialist A2A agents for market analysis",
        // Uncomment to get structured JSON output parsed into MarketAssessment fields:
        // responseAs = MarketAssessment.class,
        journalFormat = JournalFormat.Markdown.class)
@Fleet({
        @AgentRef(type = ResearchAgent.class),
        @AgentRef(type = StrategyAgent.class),
        @AgentRef(type = FinanceAgent.class),
        // maxTurns=3 caps the evaluator-driven refineUntil supervisor loop below:
        // the writer is re-dispatched with evaluator feedback up to 3 times.
        @AgentRef(type = WriterAgent.class, maxTurns = 3)
})
@AgentScope(
        purpose = "Startup CEO advisory: market analysis, competitive strategy, "
                + "financial modeling, executive briefings. The coordinator dispatches "
                + "to Research / Strategy / Finance / Writer specialist agents for "
                + "business-oriented questions about markets, go-to-market plans, and "
                + "financial projections.",
        // RULE_BASED matches each topic on word boundaries, so a topic is a
        // request for the off-limits activity, not a single word: "code" would
        // also turn away "no-code website builders" and "AI programming
        // assistants", which are markets this advisor analyzes. Requests to
        // write code are caught by the tier's built-in code probe as well.
        forbiddenTopics = {"coding help", "programming help", "debug my code",
                "medical advice", "legal advice", "personal therapy"},
        onBreach = AgentScope.Breach.POLITE_REDIRECT,
        redirectMessage = "I can only help with startup advisory — market analysis, "
                + "strategy, financial modeling. What would you like to analyze?",
        tier = AgentScope.Tier.RULE_BASED)
public class CeoCoordinator {

    private static final Logger logger = LoggerFactory.getLogger(CeoCoordinator.class);

    /**
     * Governance policies published by {@link GovernanceConfig}. Used to
     * build a {@link GovernanceFleetInterceptor} that evaluates every
     * dispatch to a specialist agent against the policy chain —
     * governance at the agent-to-agent boundary — and to admit the
     * {@code commit_budget} tool call.
     */
    @Autowired(required = false)
    private List<GovernancePolicy> policies = List.of();

    /**
     * Ed25519 signer for commitment records. When present, every
     * cross-agent dispatch emits a signed VC-subtype record on the
     * coordination journal ({@code CommitmentRecordsFlag} must also be
     * on — {@link GovernanceConfig} flips it at boot).
     */
    @Autowired(required = false)
    private CommitmentSigner commitmentSigner;

    /**
     * Plan-and-verify chain ({@link StartupVerifierConfig}). When present, the
     * coordinator statically verifies the team's plan against the startup-team
     * {@code Policy} BEFORE dispatching any specialist agent — a plan that would
     * leak confidential financials to the board, over-commit the budget, or
     * model finances before research is refused here.
     */
    @Autowired(required = false)
    private PlanAndVerify planAndVerify;

    /** Tools backing the consequential action gated below. */
    @Autowired(required = false)
    private ToolRegistry teamToolRegistry;

    /** Fail-closed human-in-the-loop gate for the CEO's consequential action. */
    @Autowired(required = false)
    private ApprovalGate budgetApprovalGate;

    /** Called when a browser client connects via WebSocket. */
    @Ready
    public void onReady(AtmosphereResource resource) {
        logger.info("Client {} connected to CEO", resource.uuid());
    }

    /** Called when a browser client disconnects. */
    @Disconnect
    public void onDisconnect(AtmosphereResourceEvent event) {
        logger.info("Client {} disconnected", event.getResource().uuid());
    }

    /**
     * Truncates text to avoid exceeding LLM context limits.
     * Agent results can be large; the CEO only needs summaries for synthesis.
     */
    private static String truncate(String text, int maxLen) {
        return text != null && text.length() > maxLen
                ? text.substring(0, maxLen) + "..." : (text != null ? text : "");
    }

    /**
     * Main orchestration method — called when a user sends a message via WebSocket.
     *
     * <p>The three parameters are injected by Atmosphere's type-based resolution:</p>
     * <ul>
     *   <li>{@code message} — the user's raw text from the WebSocket frame</li>
     *   <li>{@code fleet} — the {@link AgentFleet} wired from the {@code @Fleet}
     *       annotation, pre-configured with transport for each agent</li>
     *   <li>{@code session} — the {@link StreamingSession} for sending real-time
     *       events (tool cards, progress, streaming text) back to the browser</li>
     * </ul>
     *
     * @param message the user prompt (e.g., "Analyze the market for AI fitness apps")
     * @param fleet   the agent fleet with 4 specialist agents
     * @param session the streaming session for real-time browser updates
     */
    @Prompt
    public void onPrompt(String message, AgentFleet fleet, StreamingSession session,
                          AtmosphereResource resource) {
        logger.info("CEO received: {}", message);

        // Governance admission on user input. On the web path the
        // coordinator's scope (the class @AgentScope, which beats the scope the
        // skill's instruction-only ## Guardrails would derive) already admitted
        // this message before @Prompt ran — an off-topic
        // prompt is redirected without reaching this method. PolicyAdmissionGate then runs the
        // installed GovernancePolicy chain (kill switch, rate limit, ...)
        // BEFORE any dispatch decision; a denial short-circuits here, so the
        // specialist agents never see that traffic.
        // The synthesis below is the turn that counts for a concurrency limit.
        var admission = PolicyAdmissionGate.admit(resource, new AiRequest(message), TurnAdmission.NONE);
        if (admission instanceof PolicyAdmissionGate.Result.Denied denied) {
            logger.info("Admission denied by {}: {}", denied.policyName(), denied.reason());
            session.error(new SecurityException(
                    "Request denied by policy '" + denied.policyName()
                            + "': " + denied.reason()));
            return;
        }

        // Plan-and-verify (Approach 1): statically verify the team's plan against
        // the startup-team Policy BEFORE dispatching any specialist agent. A plan
        // that would leak confidential financials to the board, over-commit the
        // budget, or model finances before research is refused here — no agent runs.
        if (!verifyTeamPlan(message, session)) {
            return;
        }

        // Wire per-session activity streaming — clients see agent-step events in real time
        fleet = fleet.withActivityListener(new StreamingActivityListener(session));

        // Link every specialist's tape run to this coordinator's run id, so the
        // whole team session — CEO + the 4 specialists — reconstructs as one
        // tree from the session tape (TapeReplay#reconstructTree). No-op when the
        // tape is disabled or no run id is bound.
        fleet = fleet.withParentRun(session.runId().orElse(null));

        // Dispatch-edge governance — evaluate each cross-agent call against
        // the governance policy chain before it leaves the coordinator.
        // Denies become synthetic failed AgentResults; transforms rewrite
        // the call's args before the specialist runs.
        if (!policies.isEmpty()) {
            fleet = fleet.withInterceptor(new GovernanceFleetInterceptor(policies));
        }

        // Install the Ed25519 signer + principal on the journaling fleet
        // so every dispatch emits a signed CommitmentRecord. The flag is
        // flipped on by GovernanceConfig.enableCommitmentRecords().
        if (commitmentSigner != null && fleet instanceof JournalingAgentFleet journaling) {
            var principal = "user:" + resource.uuid();
            journaling.signer(commitmentSigner).principal(principal);
            logger.info("Commitment records armed for principal {}", principal);
        }

        // --- Step 1: Research (sequential — other agents need these results) ---
        // ToolStart/ToolResult events render as expandable cards in the console.
        // A search that did not run (no engine configured, the engine failed, the
        // dispatch was denied) comes back as a failed AgentResult: its card ends
        // with ToolError, while the text the next steps read stays the same.
        var researchArgs = Map.<String, Object>of("query", message, "num_results", "3");
        session.emit(new AiEvent.ToolStart("web_search", Map.<String, Object>of("query", message)));
        var research = fleet.agent("research-agent").call("web_search", researchArgs);
        session.emit(research.success()
                ? new AiEvent.ToolResult("web_search", research.text())
                : new AiEvent.ToolError("web_search", research.text()));

        // --- Step 2: Strategy + Finance in parallel ---
        // fleet.parallel() dispatches both agents concurrently and blocks until
        // both complete. Results are keyed by agent name.
        var strategyArgs = Map.<String, Object>of("market", message,
                "research_findings", research.text(), "focus_area", "market entry");
        var financeArgs = Map.<String, Object>of("market", message,
                "tam_estimate", "15", "growth_rate", "35",
                "pricing_model", "SaaS $29/mo per seat");
        session.emit(new AiEvent.ToolStart("analyze_strategy",
                Map.<String, Object>of("market", message)));
        session.emit(new AiEvent.ToolStart("financial_model",
                Map.<String, Object>of("market", message)));
        var results = fleet.parallel(
                fleet.call("strategy-agent", "analyze_strategy", strategyArgs),
                fleet.call("finance-agent", "financial_model", financeArgs)
        );
        session.emit(new AiEvent.ToolResult("analyze_strategy",
                results.get("strategy-agent").text()));
        session.emit(new AiEvent.ToolResult("financial_model",
                results.get("finance-agent").text()));

        // --- Step 3: Writer synthesizes all findings into a report ---
        var writerArgs = Map.<String, Object>of("title", message + " — Market Analysis",
                "key_findings", research.text() + "\n"
                        + results.get("strategy-agent").text(),
                "recommendation", "Comprehensive analysis with financial projections");
        session.emit(new AiEvent.ToolStart("write_report",
                Map.<String, Object>of("title", message)));
        // fleet.refineUntil() is the evaluator-driven supervisor loop: it
        // dispatches the writer, runs the registered ResultEvaluators
        // (SanityCheckEvaluator / LlmResultEvaluator, wired via ServiceLoader),
        // and re-dispatches with their aggregated feedback (under
        // AgentFleet.REFINE_FEEDBACK_KEY) until one passes or the writer's
        // @AgentRef(maxTurns=3) budget is exhausted — bounded, cancellation-aware,
        // and journaled per turn through the wrapped fleet. With no evaluator on
        // the classpath it degenerates to a single dispatch.
        var report = fleet.refineUntil(fleet.call("writer-agent", "write_report", writerArgs));
        session.emit(new AiEvent.ToolResult("write_report", report.text()));

        // --- Step 3b: Conditional routing — choose synthesis path based on finance result ---
        // fleet.route() evaluates conditions in order, first match wins.
        // Every routing decision is recorded in the CoordinationJournal.
        // Its own card: the route may dispatch the writer a second time, and
        // a result with no start of its own showed as one card while lineage
        // recorded two calls.
        session.emit(new AiEvent.ToolStart("route_synthesis",
                Map.<String, Object>of("title", message)));
        var synthesisInput = fleet.route(results.get("finance-agent"), route -> route
                .when(r -> r.success() && r.text().contains("GO"),
                        f -> f.agent("writer-agent").call("write_report", writerArgs))
                .when(r -> r.success(),
                        f -> f.agent("writer-agent").call("write_report",
                                Map.<String, Object>of("title", message + " — Risk Assessment",
                                        "key_findings", research.text(),
                                        "recommendation", "Conservative analysis")))
                .otherwise(f -> report)
        );
        var finalReport = synthesisInput.success() ? synthesisInput : report;
        session.emit(new AiEvent.ToolResult("route_synthesis", finalReport.text()));

        // --- Step 3c: Result evaluation (when configured) ---
        // fleet.evaluate(result, call) runs ResultEvaluator SPIs (async, non-blocking, journaled).
        // This demonstrates the API — production use would provide a real evaluator via ServiceLoader.
        logger.info("Report ready for evaluation: {} chars", finalReport.text().length());

        // Journal is auto-emitted by the framework via journalFormat = Markdown.class
        // (PostPromptHook fires after @Prompt returns, before async LLM streaming completes)

        // --- Consequential action (Approach 2): commit the recommended budget
        // through a fail-closed human-in-the-loop gate. The plan already passed
        // static verification; the GatedToolDispatcher still consults the
        // ApprovalGate before commit_budget fires — defense in depth. ---
        commitRecommendedBudget(session);

        // --- Step 4: CEO synthesis via LLM ---
        // Trim agent results to fit within the LLM context window, then stream
        // the executive briefing to the browser in real-time via session.stream().
        // Delegates to whichever AgentRuntime the resolver picks — real (ADK,
        // Embabel, Spring AI, LangChain4j) when LLM_API_KEY is set, or the
        // built-in DemoAgentRuntime when not.
        var researchSummary = truncate(research.text(), 800);
        var strategySummary = truncate(results.get("strategy-agent").text(), 800);
        var financeSummary = truncate(results.get("finance-agent").text(), 800);

        session.stream(String.format(
                "Based on team findings, write an executive briefing. Include: "
                + "Executive Summary (3 bullets), GO/NO-GO recommendation with rationale, "
                + "4 key risks, and 4 next steps. Research: %s Strategy: %s Finance: %s",
                researchSummary, strategySummary, financeSummary));
    }

    /**
     * (Approach 1) Plan the team's work for {@code message} and run it through
     * the {@link PlanAndVerify} chain before any agent is dispatched. Emits a
     * verification card to the console and returns {@code false} — blocking the
     * run — when the plan is refused. When the verifier is not on the classpath
     * the coordinator runs unguarded (returns {@code true}).
     */
    private boolean verifyTeamPlan(String message, StreamingSession session) {
        if (planAndVerify == null) {
            return true;
        }
        Workflow plan = planAndVerify.plan(message);
        session.emit(new AiEvent.ToolStart("verify_plan",
                Map.of("steps", plan.steps().size())));
        VerificationResult verdict = planAndVerify.verify(plan);
        if (verdict.isOk()) {
            session.emit(new AiEvent.ToolResult("verify_plan",
                    "VERIFIED — " + plan.steps().size() + " steps cleared the chain"));
            return true;
        }
        List<String> reasons = verdict.violations().stream().map(Violation::message).toList();
        session.emit(new AiEvent.ToolResult("verify_plan",
                "REFUSED — no agent will run:\n- " + String.join("\n- ", reasons)));
        logger.warn("Team plan refused by verifier: {}", reasons);
        session.error(new SecurityException("Plan refused by verifier: " + reasons));
        return false;
    }

    /**
     * (Approach 2) Execute the CEO's consequential {@code commit_budget} action
     * through a {@link GatedToolDispatcher} wrapping the registry dispatcher, so
     * a fail-closed {@link ApprovalGate} clears the call before the tool fires.
     * A denied (or throwing) gate blocks the commit; the tool never runs. Nor
     * does it when a governance policy denies the approved call, such as a kill
     * switch armed since the prompt was admitted.
     */
    private void commitRecommendedBudget(StreamingSession session) {
        if (teamToolRegistry == null || budgetApprovalGate == null) {
            return;
        }
        // A cancelled run (operator cancel, the user's cancel, the client gone)
        // is denied before the gate is asked, and after it if the cancel lands
        // while the approver decides.
        var gated = new GatedToolDispatcher(
                new RegistryToolDispatcher(teamToolRegistry, policies), budgetApprovalGate,
                session::isTurnCancelled);
        var args = Map.<String, Object>of("amount", "50000");
        session.emit(new AiEvent.ToolStart("commit_budget", args));
        try {
            String receipt = gated.dispatch("commit_budget", args);
            session.emit(new AiEvent.ToolResult("commit_budget", receipt));
        } catch (ApprovalDeniedException denied) {
            session.emit(new AiEvent.ToolResult("commit_budget",
                    "BLOCKED by approval gate — " + denied.getMessage()));
            logger.info("Budget commit blocked by gate: {}", denied.getMessage());
        } catch (ToolDispatchException refused) {
            session.emit(new AiEvent.ToolError("commit_budget", refused.getMessage()));
            logger.info("Budget commit did not run: {}", refused.getMessage());
        }
    }
}
