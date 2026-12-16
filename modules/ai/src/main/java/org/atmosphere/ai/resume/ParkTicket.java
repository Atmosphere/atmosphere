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

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The park of one drive of a durable run on a human's question: what it
 * waits for, and the once-only end of the drive that parked. The drive's
 * {@code @Prompt} thread ends it when it unwinds; the endpoint's watchdog ends
 * it when a body that swallowed the park keeps its thread busy. Whichever
 * comes first gives the run's lease back; the other does nothing.
 *
 * @since 4.0
 */
public final class ParkTicket {

    private final String runId;
    private final String requestId;
    private final Instant deadline;
    private final AtomicBoolean finished = new AtomicBoolean();

    /**
     * @param runId     the parked run
     * @param requestId the id of the question it waits on ({@code hin_…})
     * @param deadline  when the question expires
     */
    public ParkTicket(String runId, String requestId, Instant deadline) {
        this.runId = Objects.requireNonNull(runId, "runId");
        this.requestId = Objects.requireNonNull(requestId, "requestId");
        this.deadline = Objects.requireNonNull(deadline, "deadline");
    }

    /** The parked run. */
    public String runId() {
        return runId;
    }

    /** The id of the question the run waits on. */
    public String requestId() {
        return requestId;
    }

    /** When the question expires. */
    public Instant deadline() {
        return deadline;
    }

    /**
     * End the parked drive with {@code finish}, unless it was ended already:
     * of every call, concurrent or not, exactly one runs it.
     *
     * @return whether this call ran {@code finish}
     */
    public boolean finishOnce(Runnable finish) {
        Objects.requireNonNull(finish, "finish");
        if (!finished.compareAndSet(false, true)) {
            return false;
        }
        finish.run();
        return true;
    }

    /** Whether the parked drive was ended ({@link #finishOnce}). */
    public boolean finished() {
        return finished.get();
    }
}
