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
package org.atmosphere.ai.processor;

import org.atmosphere.ai.AiInterceptor;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.invoke.AgentDirectory;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code @AiEndpoint} is reachable in-process by its path through its
 * application's {@link AgentDirectory}: the turn runs its {@code @Prompt}
 * method, and the interceptors its WebSocket path runs are reported as skipped.
 */
class AiEndpointDirectoryTest {

    static final List<Object> SEEN = new CopyOnWriteArrayList<>();

    /** Needs an AtmosphereResource on the WebSocket path; not run in-process. */
    public static class MarkerInterceptor implements AiInterceptor {
    }

    @AiEndpoint(path = "/atmosphere/directory-endpoint", interceptors = MarkerInterceptor.class)
    public static class EchoEndpoint {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            SEEN.add(message);
            session.send("echo: " + message);
            session.complete();
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void anEndpointAnswersInProcessByItsPathAndReportsItsSkippedInterceptors() throws Exception {
        SEEN.clear();
        var framework = new AtmosphereFramework();
        framework.init();
        AgentDirectory directory;
        try {
            new AiEndpointProcessor().handle(framework, (Class) EchoEndpoint.class);
            directory = AgentDirectory.of(framework.getAtmosphereConfig());

            var endpoint = directory.agent("/atmosphere/directory-endpoint");
            assertEquals("echo: hi", endpoint.ask("hi"));
            assertEquals(List.of("hi"), SEEN, "the endpoint's own @Prompt method ran");
            assertEquals(List.of(MarkerInterceptor.class.getName()), endpoint.skippedLayers(),
                    "the interceptors the in-process path does not run are reported, not hidden");
        } finally {
            framework.destroy();
        }
        assertTrue(directory.names().isEmpty(), "the application's shutdown removes its endpoints");
    }
}
