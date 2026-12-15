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

import java.util.function.Consumer;

/**
 * Drives the {@code @Prompt} body of a run parked on a human's question again,
 * with no client connected, on the endpoint the run was prompted on. Each
 * {@code @AiEndpoint} of an application registers its own
 * ({@link DurableRuns#registerParkDriver}); the application's
 * {@link ParkWakes} calls it once the run's question ended, or once the node
 * restarted, holding the run's lease.
 *
 * @since 4.0
 */
public interface ParkDriver {

    /** How a drive of a parked run's body ended. */
    enum DriveEnd {
        /** It parked again, on its next question; its lease was given back. */
        PARKED,
        /** It completed; the run is finished. */
        COMPLETED,
        /** It failed or timed out; the run is finished, failed. */
        FAILED
    }

    /**
     * Drive the body of the run {@code context} names again.
     *
     * @param context   the run's replay-mode scope, holding its lease
     *                  ({@link DurableRunSpine#beginWake}); the drive ends it
     * @param seed      the run's recorded {@code @Prompt} input
     * @param requestId the question whose ending woke the run, or {@code null}
     *                  for a run restored after a restart
     * @param restore   whether the run's turn is not kept on this node (it
     *                  parked before a restart): its body runs into a fresh
     *                  replay buffer
     * @param ended     told how the drive ended, exactly once, when this
     *                  returns {@code true}
     * @return {@code false} when nothing was started (a run by that id is
     *         driven here already): the caller gives the lease back
     */
    boolean drive(DurableRunContext context, EffectRecord.PromptSeed seed, String requestId, boolean restore,
                  Consumer<DriveEnd> ended);

    /**
     * Whether a drive of {@code runId} is live on this endpoint already, which
     * a drive of it now would not adopt: for a restore, a run by that id is
     * registered here at all. A wake ({@code restore = false}) adopts the turn
     * its run's drive kept as it parked, or, that turn gone with an endpoint
     * destroyed since, takes over the registration that drive left: a
     * registration alone is not a live drive. The caller then takes no lease
     * and starts nothing.
     */
    boolean drivenElsewhere(String runId, boolean restore);

    /**
     * The parked run {@code runId} ended without a drive of this endpoint (an
     * operator cancelled it, or its wake was given up): what the endpoint
     * keeps for it is dropped. Idempotent.
     */
    void forget(String runId);
}
