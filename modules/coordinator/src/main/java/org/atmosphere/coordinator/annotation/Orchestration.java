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
package org.atmosphere.coordinator.annotation;

import org.atmosphere.verifier.policy.ControlFlowMode;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares a plan a {@link Coordinator} runs on its fleet. The method takes no
 * parameter, may be static or not, and returns an
 * {@link org.atmosphere.verifier.ast.Workflow}:
 *
 * <pre>{@code
 * @Orchestration(controlFlow = ControlFlowMode.BRANCHING)
 * Workflow assess() {
 *     return Workflow.of("Assess a company")
 *             .delegate("research", "search", Map.of("q", Workflow.ref("input.company")), "findings")
 *             .when("input.depth == full", then -> then.delegate("finance", "audit",
 *                     Map.of("findings", Workflow.ref("findings")), "audit"))
 *             .build();
 * }
 * }</pre>
 *
 * <p>When the coordinator registers, the method is called once on the
 * coordinator instance and the plan is verified against the application's
 * plan policy, whose allowlist narrows the coordinator's roster (a delegate
 * needs the policy to allow {@code agent.skill} or {@code agent.*}, and the
 * agent to be an {@link AgentRef}), or against the roster alone
 * ({@code agent.*} for every {@link AgentRef}, an optional agent included)
 * when the application published none, in the mode
 * {@link #controlFlow()} names. A method of another shape, a plan that is
 * refused, or two orchestrations of one name fail the registration. The
 * {@code @Prompt} method runs a verified plan by name with
 * {@code fleet.execute(name, input, session)}.</p>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Orchestration {

    /** The plan's name, unique within the coordinator; the method's name when empty. */
    String name() default "";

    /**
     * The control-flow mode the plan is verified and run in. It replaces the
     * mode of the application's plan policy for this plan: the default
     * {@link ControlFlowMode#LINEAR_ONLY} refuses a plan with a conditional
     * even when the application's policy admits branching.
     */
    ControlFlowMode controlFlow() default ControlFlowMode.LINEAR_ONLY;
}
