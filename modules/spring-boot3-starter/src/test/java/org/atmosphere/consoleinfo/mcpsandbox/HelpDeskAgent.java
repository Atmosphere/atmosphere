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
package org.atmosphere.consoleinfo.mcpsandbox;

import org.atmosphere.agent.annotation.Agent;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.annotation.Prompt;

/** An agent with an MCP endpoint, which is what gives the Console its MCP Apps tab. */
@Agent(name = "help-desk", description = "Echoes the message")
@AgentScope(unrestricted = true, justification = "Test agent")
public class HelpDeskAgent {

    @Prompt
    public void onPrompt(String message, StreamingSession session) {
        session.send(message);
        session.complete();
    }
}
