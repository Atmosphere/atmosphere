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
package org.atmosphere.coordinator.fleet;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Outcome of {@link AgentFleet#parallel(Gather, AgentCall...)}. Every branch is
 * settled when it is returned: each one either returned a result, failed, or
 * was cancelled.
 *
 * @param satisfied  whether the {@link Gather} rule was met; {@code false} when
 *                   it became unsatisfiable, its deadline expired, the run was
 *                   cancelled or the calling thread was interrupted
 * @param accepted   the results that counted toward the rule, in completion order
 * @param settled    every branch's result in call order, keyed by the calls as given ({@code agent}, {@code agent#2}, ...)
 *                   ({@code agent}, then {@code agent#2}, ... for repeats), in call
 *                   order; a superseded branch maps to a failed result
 * @param superseded the keys of the branches the gather cancelled while they were
 *                   still running (the cancel reached them); never a branch that
 *                   had already finished
 */
public record Gathered(boolean satisfied,
                       List<AgentResult> accepted,
                       Map<String, AgentResult> settled,
                       Set<String> superseded) {

    public Gathered {
        accepted = List.copyOf(accepted);
        settled = Collections.unmodifiableMap(new LinkedHashMap<>(settled));
        superseded = Collections.unmodifiableSet(new LinkedHashSet<>(superseded));
    }
}
