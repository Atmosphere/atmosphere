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
package org.atmosphere.verifier.ast;

/**
 * Sealed root of the workflow plan AST.
 *
 * <p>Five concrete shapes:</p>
 * <ul>
 *   <li>{@link ToolCallNode}: a single tool invocation;</li>
 *   <li>{@link ConditionalNode}: a data-dependent branch, admitted only under
 *       {@link org.atmosphere.verifier.policy.ControlFlowMode#BRANCHING};</li>
 *   <li>{@link DelegateNode}: one skill delegated to a fleet agent;</li>
 *   <li>{@link FanOutNode}: delegates run concurrently and gathered under one
 *       binding;</li>
 *   <li>{@link HumanGateNode}: an approve/deny gate that fails closed.</li>
 * </ul>
 *
 * <p>Every verifier, the executor and the admin renderer match on this
 * interface with an exhaustive {@code switch} that has no {@code default}
 * branch, so adding a node kind is a compile error at each of them until it
 * decides how to handle the new kind.</p>
 */
public sealed interface PlanNode
        permits ToolCallNode, ConditionalNode, DelegateNode, FanOutNode, HumanGateNode {
}
