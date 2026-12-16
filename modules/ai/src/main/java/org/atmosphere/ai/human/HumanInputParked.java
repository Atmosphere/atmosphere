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
package org.atmosphere.ai.human;

/**
 * Thrown by {@link HumanDesk#ask} on the {@code @Prompt} thread of a durable
 * run that parked on its question: the question outlives the turn, so the run
 * was recorded as waiting for its answer, its lease was given back, and the
 * thread unwinds. The body is invoked again from the top once the question
 * ends, and that drive replays the recorded answer.
 *
 * <p>It is an {@link Error}, so a {@code catch (Exception)} in the body lets
 * it through. A body that catches it anyway changes nothing: once the run
 * parked, what the body sends is dropped, what it records in the run's
 * journal is refused (with this signal again), and any further question
 * parks at once. Code that runs after {@code ask} returns must therefore be
 * safe to run again, as every step of a re-driven body is.</p>
 *
 * <p>One instance, with no stack trace: the signal carries no information
 * beyond itself.</p>
 *
 * @since 4.0
 */
public final class HumanInputParked extends Error {

    private static final long serialVersionUID = 1L;

    private static final HumanInputParked SIGNAL = new HumanInputParked();

    private HumanInputParked() {
        super("The durable run parked on a question that outlives its turn", null, false, false);
    }

    /** The park signal. */
    public static HumanInputParked signal() {
        return SIGNAL;
    }
}
