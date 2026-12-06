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
package org.atmosphere.agent.annotation;

/**
 * A protocol surface of an {@code @Agent} (or an {@code @Coordinator}, through
 * its own {@code responseAsOn}) that can answer with the agent's
 * {@link Agent#responseAs()} type. The agent's WebSocket path and in-process
 * calls through {@code AgentDirectory} always do; these surfaces do only when
 * listed in {@link Agent#responseAsOn()}, because their clients would otherwise
 * start receiving JSON where they received prose.
 */
public enum ProtocolSurface {

    /**
     * The A2A endpoint: the model is asked for the type's JSON, the task's
     * text is that JSON, and the parsed object is added to the task as an
     * artifact with a data part, which a streaming call sends whole before its
     * final status.
     */
    A2A,

    /**
     * The AG-UI endpoint: the model is asked for the type's JSON; each parsed
     * field reaches the client as a state delta and the parsed object as a
     * state snapshot.
     */
    AG_UI,

    /**
     * The OpenAI-compatible chat completions endpoint: the model is asked for
     * the type's JSON, which is the completion's content. An {@code @Agent}
     * only: a coordinator serves no OpenAI-compatible surface.
     */
    OPENAI
}
