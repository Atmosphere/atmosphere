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

/**
 * Verified-plan execution.
 *
 * <p>{@link org.atmosphere.verifier.execute.WorkflowExecutor} walks the
 * verified {@link org.atmosphere.verifier.ast.Workflow} step-by-step,
 * resolving {@link org.atmosphere.verifier.ast.SymRef} arguments (at any
 * depth) against an environment of bound results, evaluating
 * {@link org.atmosphere.verifier.ast.ConditionalNode} predicates to pick a
 * branch, and dispatching each
 * {@link org.atmosphere.verifier.ast.ToolCallNode} through a pluggable
 * {@link org.atmosphere.verifier.execute.ToolDispatcher}.</p>
 *
 * <p>Delegates, fan-outs and human gates are fleet-only: they run through
 * {@code AgentFleet.execute} in {@code atmosphere-coordinator}, and
 * {@code WorkflowExecutor} refuses a plan holding one before dispatching
 * anything.</p>
 *
 * <p>The default dispatcher
 * ({@link org.atmosphere.verifier.execute.RegistryToolDispatcher}) runs the
 * registry's tool through the gates a tool call passes outside a model's
 * turn: argument validation, {@code @Authorize}, the tool permission policy,
 * {@code @RequiresApproval} and the execution time limit. A plan has no
 * caller and no approver, so a tool that requires a role is refused, and a
 * tool that needs an approval runs only behind a
 * {@link org.atmosphere.verifier.execute.GatedToolDispatcher}, which wraps any
 * dispatcher with a human-in-the-loop
 * {@link org.atmosphere.verifier.execute.ApprovalGate} that fails closed.
 * Governance policies admit a plan's tool calls when they are given to the
 * dispatcher's constructor.</p>
 *
 * <p><strong>Terminal-path completeness (correctness invariant #2):</strong>
 * on any tool failure, {@code WorkflowExecutor} throws
 * {@link org.atmosphere.verifier.execute.WorkflowExecutionException} carrying
 * an immutable snapshot of the partial environment built up to (but not
 * including) the failing step. Callers that need to recover or audit can
 * inspect {@code partialEnv()} and {@code failedAtBinding()}.</p>
 */
package org.atmosphere.verifier.execute;
