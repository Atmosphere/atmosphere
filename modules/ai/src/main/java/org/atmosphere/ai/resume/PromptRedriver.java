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

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.cpr.AtmosphereResource;

/**
 * Invokes the {@code @Prompt} body of a crashed durable run again, from its
 * recorded {@link EffectRecord.PromptSeed}, through the same sessions, memory,
 * guardrails and interceptors a first drive of the endpoint uses. The
 * {@link DurableRunResumer} calls it with the run's scope already held: the
 * redriver neither begins nor completes the run's drive, the resumer does,
 * once, from the outcome it reports.
 *
 * @since 4.0
 */
@FunctionalInterface
public interface PromptRedriver {

    /** How a re-drive of a {@code @Prompt} body ended. */
    enum Outcome {
        /**
         * Nothing was started: no connection to run it for, or none whose
         * request can still be read, and no run by that id registered here.
         * The run is untouched.
         */
        DECLINED,
        /** The body ran again and the run completed normally. */
        COMPLETED,
        /** The body ran again and the run ended in error, was cancelled or timed out. */
        FAILED,
        /**
         * Nothing was started: a run by that id is registered here and still
         * running (another resume of it got there first). Its own drive holds
         * the lease and completes it; the connection follows that run.
         */
        RUNNING,
        /**
         * Nothing was started: a run by that id is registered here and has
         * ended, its drive completed by whoever drove it; the connection is
         * replayed its end.
         */
        ENDED
    }

    /**
     * Invoke the body again and wait for the run's real end: when the body
     * returned, or, for a run the body left open, when its session ends.
     *
     * @param seed     the run's recorded {@code @Prompt} input
     * @param session  the output sink, carrying the run's id and replay-mode
     *                 scope ({@link DurableRunContext#of})
     * @param resource the connection the run is resumed for, or {@code null}
     *                 when none (an admin re-drive), which declines unless a
     *                 run by that id is registered here
     * @return how the re-drive ended; {@link Outcome#DECLINED},
     *         {@link Outcome#RUNNING} or {@link Outcome#ENDED} when nothing
     *         was started
     * @throws Exception when the run could not be started; the resumer then
     *                   finishes the run as failed
     */
    Outcome redrive(EffectRecord.PromptSeed seed, StreamingSession session, AtmosphereResource resource)
            throws Exception;
}
