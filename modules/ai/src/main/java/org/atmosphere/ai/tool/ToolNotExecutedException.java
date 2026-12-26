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
package org.atmosphere.ai.tool;

/**
 * A tool call that did not run to its end: a gate refused it, its arguments
 * were invalid, or it ran past its execution time limit. The message says
 * which.
 *
 * @see ToolExecutionHelper#executeOutsideTurn(ToolDefinition, java.util.Map)
 */
public class ToolNotExecutedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ToolNotExecutedException(String message) {
        super(message);
    }
}
