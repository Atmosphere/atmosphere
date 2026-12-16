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
package org.atmosphere.coordinator.plan;

import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.policy.ControlFlowMode;

import java.util.Objects;

/**
 * A plan a fleet runs by name ({@code AgentFleet.execute(String, ...)}): what
 * an {@code @Orchestration} method of a coordinator returned, with the
 * control-flow mode it is verified in.
 *
 * @param name        the plan's name, unique within its coordinator; non-blank
 * @param plan        the plan
 * @param controlFlow the control-flow mode the plan is verified in
 */
public record NamedPlan(String name, Workflow plan, ControlFlowMode controlFlow) {

    public NamedPlan {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(controlFlow, "controlFlow");
    }
}
