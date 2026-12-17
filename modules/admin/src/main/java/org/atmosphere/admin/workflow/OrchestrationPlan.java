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
package org.atmosphere.admin.workflow;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A plan a coordinator declared with {@code @Orchestration}, as the admin
 * plane lists it.
 *
 * @param coordinator      the coordinator that declared it
 * @param name             the plan's name
 * @param goal             the plan's goal
 * @param controlFlow      the control-flow mode it is verified in
 *                         ({@code LINEAR_ONLY} or {@code BRANCHING})
 * @param steps            each step, nested arms included: {@code path} (labels
 *                         joined by {@code /}), {@code kind} ({@code delegate},
 *                         {@code fan-out}, {@code conditional},
 *                         {@code human-gate}, {@code tool-call}) and
 *                         {@code detail}
 * @param manifestRefusal  why {@link ManifestCodec#toManifest} cannot express
 *                         it as a manifest, or {@code null} when it can
 */
public record OrchestrationPlan(String coordinator, String name, String goal, String controlFlow,
                                List<Map<String, String>> steps, String manifestRefusal) {

    public OrchestrationPlan {
        Objects.requireNonNull(coordinator, "coordinator");
        Objects.requireNonNull(name, "name");
        steps = steps != null ? List.copyOf(steps) : List.of();
    }
}
