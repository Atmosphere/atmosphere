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

import java.util.Objects;

/**
 * Where the run of one turn may park on a human's question: what the endpoint
 * that dispatched the turn's {@code @Prompt} method hands its session
 * ({@code AiStreamingSession.allowParking}) for a first drive it can park.
 * A turn with no site never parks; its questions wait live.
 *
 * @param runs         the durable-run state of the run's application: its
 *                     park timers, its parked runs and its spine
 * @param endpointPath the {@code @AiEndpoint} path the run's body is driven
 *                     on again
 * @param memoryKey    the conversation memory key the run's body uses, kept
 *                     while the run is parked; {@code null} for none
 * @param detach       lets go of the endpoint's own hold on the parked turn
 *                     (its started runs, its reattach grace); {@code null}
 *                     for none
 * @since 4.0
 */
public record ParkSite(DurableRuns runs, String endpointPath, String memoryKey, Runnable detach) {

    public ParkSite {
        Objects.requireNonNull(runs, "runs");
        Objects.requireNonNull(endpointPath, "endpointPath");
    }
}
