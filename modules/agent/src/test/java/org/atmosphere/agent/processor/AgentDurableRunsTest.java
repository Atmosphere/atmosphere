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
package org.atmosphere.agent.processor;

import org.atmosphere.agent.annotation.Agent;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code @Agent}'s endpoint is registered for an admin re-drive with its
 * application at deploy, like a plain {@code @AiEndpoint}'s. The framework
 * initializes the {@code AgentHandler} it registered, which wraps the AI
 * endpoint; without the wrapper passing its initialization on, an
 * {@code @Agent}'s crashed durable run could not be re-driven by an admin.
 */
class AgentDurableRunsTest {

    @Agent(name = "durable-runs-agent")
    public static class DurableAgent {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.complete();
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void anAgentsEndpointIsResumableInItsApplication() {
        var framework = new AtmosphereFramework();
        framework.init();
        try {
            new AgentProcessor().handle(framework, (Class) DurableAgent.class);

            assertTrue(DurableRuns.of(framework.getAtmosphereConfig())
                            .endpoint("/atmosphere/agent/durable-runs-agent").isPresent(),
                    "the @Agent's endpoint is registered with its application");
        } finally {
            framework.destroy();
        }
    }
}
