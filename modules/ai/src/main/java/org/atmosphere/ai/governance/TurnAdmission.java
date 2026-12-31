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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * What the policies hold for one turn. Who asks them to admit a turn opens one,
 * hands it to them in the {@link PolicyContext}, and closes it when the turn ends,
 * whatever ends it: a reply, an error, a cancel, or a later policy that denies it.
 *
 * <pre>{@code
 * try (var admission = new TurnAdmission()) {
 *     var result = PolicyAdmissionGate.admit(framework, request, admission);
 *     if (result instanceof PolicyAdmissionGate.Result.Admitted admitted) {
 *         answer(admitted.request());
 *     }
 * }
 * }</pre>
 *
 * <p>A policy that takes something for the turn says with {@link #onEnd(Runnable)}
 * how to give it back, which then happens exactly once.</p>
 *
 * @since 4.0.86
 */
public final class TurnAdmission implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(TurnAdmission.class);

    /**
     * For what is not a turn of its own: a tool call, a dispatch to another agent, a
     * subtask, the check of a reply. A policy holds nothing for it.
     */
    public static final TurnAdmission NONE = new TurnAdmission();

    static {
        NONE.close();
    }

    private final List<Runnable> releases = new ArrayList<>();
    private boolean ended;

    /** Runs {@code release} when the turn ends, or now if it has. */
    public void onEnd(Runnable release) {
        synchronized (releases) {
            if (!ended) {
                releases.add(release);
                return;
            }
        }
        run(release);
    }

    /** The turn ended. Only the first call has an effect. */
    @Override
    public void close() {
        List<Runnable> all;
        synchronized (releases) {
            ended = true;
            all = List.copyOf(releases);
            releases.clear();
        }
        all.forEach(TurnAdmission::run);
    }

    private static void run(Runnable release) {
        try {
            release.run();
        } catch (RuntimeException e) {
            // The others still have to be released.
            logger.error("A policy failed to release what it held for a turn", e);
        }
    }
}
