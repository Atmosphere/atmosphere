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
package org.atmosphere.ai.invoke;

/** How an in-process turn ended. */
public enum TurnStatus {
    /** The turn completed; a typed turn also produced its entity. */
    COMPLETED,
    /** The turn completed but its declared type could not be parsed from the answer. */
    UNPARSED,
    /** A guardrail or governance policy refused the turn. */
    DENIED,
    /** The caller cancelled the turn. */
    CANCELLED,
    /** The turn exceeded its bound and was cancelled. */
    TIMED_OUT,
    /** The runtime or a pipeline step failed. */
    FAILED
}
