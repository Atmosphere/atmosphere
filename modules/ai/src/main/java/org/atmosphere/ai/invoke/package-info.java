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
 * Typed, governed calls to an agent from Java code in the same JVM.
 *
 * <p>An {@link org.atmosphere.ai.invoke.InProcessAgent} runs a turn through
 * the application's own {@link org.atmosphere.ai.AiPipeline}: admission
 * (guardrails, scope, governance policies, intent routing), then the dispatch
 * chain (memory, lineage, metrics, cost, budget, guardrails, structured output,
 * confidence). A turn is read three ways that share one dispatch and one
 * classification of how it ended: {@link org.atmosphere.ai.invoke.TurnSpec#call()}
 * waits for its {@link org.atmosphere.ai.invoke.TurnOutcome},
 * {@link org.atmosphere.ai.invoke.TurnSpec#submit()} returns it as a future,
 * and {@link org.atmosphere.ai.invoke.TurnSpec#open()} hands back an
 * {@link org.atmosphere.ai.invoke.AiEventCursor} that pulls its events.</p>
 *
 * <p>This is the governance of the A2A, AG-UI and OpenAI-compatible pipeline
 * surfaces, not of an {@code @AiEndpoint}'s WebSocket path: interceptors that
 * need an {@code AtmosphereResource} do not run.</p>
 */
package org.atmosphere.ai.invoke;
