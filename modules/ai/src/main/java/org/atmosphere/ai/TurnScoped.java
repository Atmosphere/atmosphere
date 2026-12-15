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
package org.atmosphere.ai;

/**
 * An injectable that the framework binds to the turn it is injected into: a
 * {@code @Prompt} method declaring its type receives {@link #forTurn} of the
 * registered instance, not the instance itself. A coordinator's
 * {@code AgentFleet} is one: the fleet a turn receives stops delegating once
 * that turn is cancelled.
 */
public interface TurnScoped {

    /**
     * The view of this injectable for one turn.
     *
     * @param session the turn's session
     * @return what the {@code @Prompt} method of that turn receives
     */
    Object forTurn(StreamingSession session);

    /**
     * The view of this injectable for the turn whose {@code @Prompt} method
     * declares it, bound on that method's own thread: what the framework's
     * {@code @Prompt} parameter binding passes. A view bound here may rely on
     * running on that thread, which a view handed to a tool call or another
     * thread ({@link #forTurn}) may not. {@link #forTurn} by default.
     *
     * @param session the turn's session
     * @return what the {@code @Prompt} method of that turn receives
     */
    default Object forPromptTurn(StreamingSession session) {
        return forTurn(session);
    }

    /**
     * The steps the view {@link #forTurn} returns records for a turn of a
     * durable run, beyond those the endpoint records itself; reported in the
     * application's startup log of its durable steps. None by default.
     *
     * @return the step kinds, never {@code null}
     */
    default java.util.Set<org.atmosphere.ai.resume.EffectKind> durableSteps() {
        return java.util.Set.of();
    }
}
