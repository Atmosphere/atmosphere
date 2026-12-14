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
 * Typed human input asked from a {@code @Prompt} body: a
 * {@link org.atmosphere.ai.human.HumanDesk} asks a
 * {@link org.atmosphere.ai.human.HumanQuestion}, the client is shown it as a
 * {@code human-input-required} event, and the body receives a
 * {@link org.atmosphere.ai.human.HumanAnswer}. Pending questions live in the
 * application's {@link org.atmosphere.ai.human.HumanInputs}; a durable run
 * records each answer as a {@code HUMAN_INPUT} step.
 */
package org.atmosphere.ai.human;
