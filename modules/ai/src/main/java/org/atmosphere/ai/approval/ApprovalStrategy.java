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
package org.atmosphere.ai.approval;

import org.atmosphere.ai.StreamingSession;

/**
 * Strategy for handling human-in-the-loop approval of tool executions.
 *
 * <p>The default implementation ({@link VirtualThreadApprovalStrategy}) parks
 * the virtual thread on a {@code CompletableFuture} — cheap and stateless.
 * The durable alternative serializes state to survive restarts.</p>
 */
public interface ApprovalStrategy {

    /**
     * Wait for human approval of a pending tool execution.
     *
     * @param approval the pending approval details
     * @param session  the streaming session (for emitting events to the client)
     * @return the outcome (approved, denied, or timed out)
     */
    ApprovalOutcome awaitApproval(PendingApproval approval, StreamingSession session);

    /**
     * Wait for the rich {@link ApprovalResolution} — the approve/deny/timeout
     * decision plus the reviewer's optional edited arguments or substitute
     * response payload.
     *
     * <p>The default adapts {@link #awaitApproval} (no payload), so existing
     * strategies keep working unchanged. Strategies that support rich payloads
     * (e.g. {@link VirtualThreadApprovalStrategy}) override this.</p>
     */
    default ApprovalResolution awaitApprovalDetailed(PendingApproval approval,
                                                     StreamingSession session) {
        return new ApprovalResolution(awaitApproval(approval, session), null, null);
    }

    /**
     * The default strategy: park the virtual thread.
     */
    static ApprovalStrategy virtualThread(ApprovalRegistry registry) {
        return new VirtualThreadApprovalStrategy(registry, null);
    }

    /**
     * {@link #virtualThread(ApprovalRegistry)} whose approvals belong to
     * {@code owner}: {@link ApprovalRegistry#resolve(String, String)} answers
     * them only for the same owner.
     *
     * @param owner who may answer, or {@code null} for none
     */
    static ApprovalStrategy virtualThread(ApprovalRegistry registry, String owner) {
        return new VirtualThreadApprovalStrategy(registry, owner);
    }

    /**
     * Outcome of an approval request.
     */
    enum ApprovalOutcome {
        APPROVED,
        DENIED,
        TIMED_OUT
    }
}
