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
package org.atmosphere.ai.resume;

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.approval.ApprovalStrategy;
import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.ai.tool.ToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The production consumer that turns {@link DurableRunSpine#beginResume} into a
 * real re-drive. A run whose {@code @Prompt} input was recorded is resumed by
 * invoking the body again through the endpoint's {@link PromptRedriver}, on
 * every runtime. Otherwise it reconstructs an {@link AgentExecutionContext} from the
 * recorded run seed plus the endpoint's <em>live</em> tool set and dispatches it
 * through the same {@link AgentRuntime} a fresh run uses, with a replay-mode
 * scope installed. Committed rounds and tool calls replay from the journal (zero
 * provider HTTP, side effects run at most once); only the uncommitted tail
 * executes live. The terminal path always {@linkplain DurableRunSpine#completeDrive
 * finalizes} the run so the lease is released.
 *
 * <p>Both the reconnect-triggered path (a client returning with an
 * {@code X-Atmosphere-Run-Id} for a run no longer live) and the admin re-drive
 * endpoint call this one orchestrator, so a crashed run resumes identically
 * however it is triggered (Correctness Invariant #7, Mode Parity), but for the
 * {@code @Prompt} body: an admin re-drive has no connection to run it for, so
 * it re-drives only a recorded runtime request.</p>
 *
 * @since 4.0
 */
public final class DurableRunResumer {

    private static final Logger logger = LoggerFactory.getLogger(DurableRunResumer.class);

    /** The outcome of a resume attempt, mirroring {@link DurableRunSpine.ResumeOutcome}. */
    public enum Status {
        /** The run was re-driven to completion (or its tail failed but was finalized). */
        RESUMED,
        /** The requester is not the run's principal — refused (Inv #6). */
        REFUSED,
        /**
         * No resumable run for that id (disabled, no seed, or still leased), or
         * nothing here can drive it: such a run is left resumable. Also a run
         * already driven here, by another resume or its first drive: that
         * drive keeps it.
         */
        NOT_FOUND
    }

    private final DurableRunSpine spine;
    private final java.util.function.Function<String, java.util.Optional<ResumableEndpointRegistry.EndpointContext>>
            endpoints;
    private final java.util.function.Consumer<String> parked;

    /**
     * A resumer whose admin re-drive resolves endpoints in the process
     * default ({@link ResumableEndpointRegistry}). Framework code uses its
     * application's, {@link DurableRuns#resumer()}.
     */
    public DurableRunResumer(DurableRunSpine spine) {
        this(spine, ResumableEndpointRegistry::lookup);
    }

    /**
     * @param spine     the spine the runs are resumed through
     * @param endpoints the live re-drive context of an endpoint path, for an
     *                  admin re-drive
     */
    public DurableRunResumer(DurableRunSpine spine,
                             java.util.function.Function<String,
                                     java.util.Optional<ResumableEndpointRegistry.EndpointContext>> endpoints) {
        this(spine, endpoints, runId -> { });
    }

    /**
     * @param spine     the spine the runs are resumed through
     * @param endpoints the live re-drive context of an endpoint path, for an
     *                  admin re-drive
     * @param parked    told the id of a run that is not resumed because a park
     *                  holds it ({@link DurableRunSpine.ResumeOutcome.None#parked()}),
     *                  so what wakes parked runs can make sure it will be
     */
    public DurableRunResumer(DurableRunSpine spine,
                             java.util.function.Function<String,
                                     java.util.Optional<ResumableEndpointRegistry.EndpointContext>> endpoints,
                             java.util.function.Consumer<String> parked) {
        this.spine = Objects.requireNonNull(spine, "spine");
        this.endpoints = Objects.requireNonNull(endpoints, "endpoints");
        this.parked = Objects.requireNonNull(parked, "parked");
    }

    /** Tell {@link #parked} about {@code runId} when a park holds it, then hand {@code outcome} back. */
    private DurableRunSpine.ResumeOutcome noteParked(String runId, DurableRunSpine.ResumeOutcome outcome) {
        if (outcome instanceof DurableRunSpine.ResumeOutcome.None none && none.isParked()) {
            try {
                parked.accept(runId);
            } catch (RuntimeException e) {
                logger.warn("Resume of run {}: its park could not be looked at ({})", runId, e.toString(), e);
            }
        }
        return outcome;
    }

    /**
     * Re-drive a crashed run. The {@code freshSession} MUST report
     * {@code runId() == runId} so the journaled seams resolve the replay scope;
     * the caller streams the re-driven output to wherever the session points (a
     * reconnected client, an admin sink). This call blocks until the run reaches
     * its terminal state.
     *
     * @param runId              the run to resume
     * @param requesterPrincipal the principal requesting the resume (Inv #6)
     * @param liveTools          the endpoint's live tool set, re-attached so the
     *                           uncommitted tail can execute and committed tools
     *                           can be resolved by name on replay
     * @param approvalStrategy   the strategy for any approval gate the tail hits
     *                           (committed approvals replay without it); may be null
     * @param runtime            the runtime to dispatch through
     * @param freshSession       the output sink, carrying {@code runId}
     */
    public Status resume(String runId, String requesterPrincipal,
                         List<ToolDefinition> liveTools, ApprovalStrategy approvalStrategy,
                         AgentRuntime runtime, StreamingSession freshSession) {
        return resume(runId, requesterPrincipal, liveTools, approvalStrategy, runtime, freshSession, null, null);
    }

    /**
     * {@link #resume(String, String, List, ApprovalStrategy, AgentRuntime, StreamingSession)}
     * for an endpoint whose {@code @Prompt} body {@code redriver} invokes again:
     * a run with a recorded prompt input is resumed through its body, on every
     * runtime, which is preferred to re-driving the runtime from its recorded
     * request; the runtime is re-driven when the redriver declines.
     *
     * @param redriver the endpoint's body re-driver, or {@code null}
     * @param resource the connection the run is resumed for, handed to
     *                 {@code redriver}; may be {@code null}
     */
    public Status resume(String runId, String requesterPrincipal,
                         List<ToolDefinition> liveTools, ApprovalStrategy approvalStrategy,
                         AgentRuntime runtime, StreamingSession freshSession,
                         PromptRedriver redriver, org.atmosphere.cpr.AtmosphereResource resource) {
        Objects.requireNonNull(freshSession, "freshSession");
        return drive(noteParked(runId, spine.beginResume(runId, requesterPrincipal)),
                liveTools, approvalStrategy, runtime, freshSession, redriver, resource);
    }

    /**
     * Admin re-drive: take over the run regardless of its owner (the caller is
     * authorized by an admin role at the endpoint's authz gate, not run
     * ownership). The endpoint's live runtime and tool set are resolved from the
     * run's recorded endpoint path through
     * this resumer's endpoints; a run whose endpoint is no longer
     * registered cannot be re-driven and is finalized as failed. An admin
     * re-drive has no connection, so a {@code @Prompt} body is not invoked
     * again: a run with no recorded runtime request is left resumable by its
     * owner, and a run registered on this node is left to the drive that holds
     * it.
     *
     * @param runId        the run to resume
     * @param freshSession the output sink, carrying {@code runId}
     */
    public Status resumeAsAdmin(String runId, StreamingSession freshSession) {
        Objects.requireNonNull(freshSession, "freshSession");
        var outcome = noteParked(runId, spine.beginResumeAsAdmin(runId));
        if (outcome instanceof DurableRunSpine.ResumeOutcome.Resume resume) {
            java.util.Optional<ResumableEndpointRegistry.EndpointContext> endpoint;
            List<ToolDefinition> tools;
            try {
                endpoint = endpoints.apply(resume.context().endpointPath());
                tools = endpoint.isPresent() ? endpoint.get().tools().get() : List.of();
            } catch (RuntimeException e) {
                // The resume holds the run's lease and renews it: an endpoint
                // that cannot be resolved gives it back, the run stays resumable.
                spine.releaseDrive(resume.context());
                throw e;
            }
            if (endpoint.isEmpty()) {
                logger.warn("Admin resume of run {}: endpoint '{}' is not registered; cannot re-drive",
                        resume.context().runId(), resume.context().endpointPath());
                if (resume.seed() == null) {
                    // Only the @Prompt input was recorded: the run stays resumable by its owner.
                    spine.releaseDrive(resume.context());
                } else {
                    spine.completeDrive(resume.context(), false);
                }
                return Status.NOT_FOUND;
            }
            return drive(outcome, tools, null,
                    endpoint.get().runtime(), freshSession, endpoint.get().redriver(), null);
        }
        return drive(outcome, List.of(), null, null, freshSession, null, null);
    }

    private Status drive(DurableRunSpine.ResumeOutcome outcome, List<ToolDefinition> liveTools,
                         ApprovalStrategy approvalStrategy, AgentRuntime runtime,
                         StreamingSession freshSession, PromptRedriver redriver,
                         org.atmosphere.cpr.AtmosphereResource resource) {
        if (outcome instanceof DurableRunSpine.ResumeOutcome.None none) {
            logger.debug("Resume not possible: {}", none.reason());
            return Status.NOT_FOUND;
        }
        if (outcome instanceof DurableRunSpine.ResumeOutcome.Refused) {
            return Status.REFUSED;
        }
        var resume = (DurableRunSpine.ResumeOutcome.Resume) outcome;
        var context = resume.context();
        if (resume.prompt() != null && redriver != null) {
            switch (redriveBody(resume, redriver, freshSession, resource)) {
                case COMPLETED, FAILED -> {
                    return Status.RESUMED;
                }
                case RUNNING -> {
                    // Another drive of the run is live here and holds the lease
                    // (claimed re-entrantly by this node): neither the runtime
                    // nor a release may touch it, that drive completes it.
                    logger.info("Resume of run {}: it is being driven here already", context.runId());
                    // This scope drives nothing: its own lease renewal stops,
                    // the live drive renews the lease.
                    context.markEnded();
                    return Status.NOT_FOUND;
                }
                case ENDED -> {
                    // The run ran here and its drive was completed: only the
                    // lease this resume took is given back.
                    logger.info("Resume of run {}: it already ran here and ended", context.runId());
                    spine.releaseDrive(context);
                    return Status.NOT_FOUND;
                }
                case DECLINED -> logger.debug("Resume of run {}: the @Prompt body re-driver declined",
                        context.runId());
            }
        }
        if (resume.seed() == null) {
            // Only the @Prompt input was recorded (a runtime other than BuiltIn
            // records no request): rebuilding the runtime request from the
            // message alone would drop the system prompt and the history, so it
            // is not passed off as a resume (Invariant #5). Nothing ran: the
            // lease is given back and the run is left resumable.
            logger.info("Resume of run {}: no runtime request recorded and no @Prompt body to invoke here; "
                    + "the run stays resumable", context.runId());
            spine.releaseDrive(context);
            return Status.NOT_FOUND;
        }
        ScopedRunSession scoped = null;
        var ok = false;
        try {
            // The re-drive's session carries the run's scope, so its journaled
            // seams replay against it whichever runtime drives it.
            scoped = new ScopedRunSession(freshSession, context);
            freshSession = scoped;
            // The rounds are keyed under the model turn the seed was recorded in,
            // which a runtime re-driven from it does not begin again.
            context.resumeModelTurn(resume.seed().modelTurn());
            var execContext = reconstruct(resume.seed(), liveTools, approvalStrategy,
                    freshSession.sessionId());
            Objects.requireNonNull(runtime, "runtime").execute(execContext, freshSession);
            ok = true;
        } catch (RuntimeException e) {
            logger.warn("Resume of run {} failed during re-drive", context.runId(), e);
            if (!freshSession.isClosed()) {
                freshSession.error(e);
            }
        } finally {
            if (scoped != null) {
                scoped.end();
            }
            spine.completeDrive(context, ok);
        }
        return Status.RESUMED;
    }

    /**
     * Invoke the run's {@code @Prompt} body again through {@code redriver}. The
     * drive is completed here exactly once on every path the body took —
     * completed, failed, cancelled, timed out, left open until its session
     * ended, or a redriver that threw — and not at all when nothing was
     * started (the redriver declined, or a run by that id is registered here):
     * the caller decides what becomes of the lease.
     *
     * @return how the re-drive ended
     */
    private PromptRedriver.Outcome redriveBody(DurableRunSpine.ResumeOutcome.Resume resume, PromptRedriver redriver,
                                StreamingSession freshSession, org.atmosphere.cpr.AtmosphereResource resource) {
        var context = resume.context();
        ScopedRunSession scoped = null;
        // What a redriver that throws ends the run with.
        var outcome = PromptRedriver.Outcome.FAILED;
        try {
            scoped = new ScopedRunSession(freshSession, context);
            outcome = redriver.redrive(resume.prompt(), scoped, resource);
            if (outcome == null) {
                outcome = PromptRedriver.Outcome.FAILED;
            }
        } catch (Exception e) {
            logger.warn("Resume of run {} failed invoking its @Prompt body again", context.runId(), e);
            try {
                var sink = scoped != null ? scoped : freshSession;
                if (!sink.isClosed()) {
                    sink.error(e);
                }
            } catch (RuntimeException writeFailure) {
                logger.debug("Could not send the failure of run {}", context.runId(), writeFailure);
            }
        } finally {
            if (outcome == PromptRedriver.Outcome.COMPLETED || outcome == PromptRedriver.Outcome.FAILED) {
                if (scoped != null) {
                    scoped.end();
                }
                spine.completeDrive(context, outcome == PromptRedriver.Outcome.COMPLETED);
            }
        }
        return outcome;
    }

    /**
     * Rebuild the runtime dispatch context from a recorded seed: the trailing
     * user turn becomes the message, system turns the system prompt, and the rest
     * the prior history — the same shape the original run assembled.
     */
    private AgentExecutionContext reconstruct(EffectRecord.RunSeed seed,
                                              List<ToolDefinition> liveTools,
                                              ApprovalStrategy approvalStrategy,
                                              String sessionId) {
        var messages = seed.messages();
        var systemPrompt = new StringBuilder();
        String message = "";
        var history = new ArrayList<ChatMessage>();
        // The last user-role message is the turn that drove the run; everything
        // before it (minus system turns) is prior history.
        int lastUser = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("user".equals(messages.get(i).role())) {
                lastUser = i;
                break;
            }
        }
        for (int i = 0; i < messages.size(); i++) {
            var m = messages.get(i);
            if ("system".equals(m.role())) {
                if (systemPrompt.length() > 0) {
                    systemPrompt.append('\n');
                }
                systemPrompt.append(m.content() != null ? m.content() : "");
            } else if (i == lastUser) {
                message = m.content() != null ? m.content() : "";
            } else {
                history.add(m);
            }
        }
        return new AgentExecutionContext(
                message, systemPrompt.toString(), seed.model(),
                null, sessionId, seed.userId(), seed.conversationId(),
                liveTools != null ? liveTools : List.of(), null, null,
                List.of(), java.util.Map.of(), history, null, approvalStrategy);
    }
}
