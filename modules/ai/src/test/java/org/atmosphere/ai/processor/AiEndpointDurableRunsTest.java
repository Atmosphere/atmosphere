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

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.ResumableEndpointRegistry;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A deployed {@code @AiEndpoint} registers its re-drive context with its own
 * application at deploy, so an admin re-drive after a restart finds it before
 * any request, and only that application does. It used to register in a
 * JVM-wide map keyed by path, which another application's endpoint at the same
 * path overwrote and nothing ever emptied.
 */
class AiEndpointDurableRunsTest {

    private static final String PATH = "/atmosphere/durable-runs-endpoint";

    @AiEndpoint(path = PATH)
    public static class Endpoint {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.complete();
        }
    }

    /**
     * An endpoint destroyed while its application runs on (an undeploy, a
     * replaced handler) withdraws its re-drive context, so its runtime and
     * tools are not kept reachable for an admin re-drive.
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void aDestroyedEndpointWithdrawsItsReDriveContext() {
        var framework = new AtmosphereFramework();
        framework.init();
        try {
            new AiEndpointProcessor().handle(framework, (Class) Endpoint.class);
            var runs = DurableRuns.of(framework.getAtmosphereConfig());
            assertTrue(runs.endpoint(PATH).isPresent());

            framework.getAtmosphereHandlers().get(PATH).atmosphereHandler().destroy();

            assertTrue(runs.endpoint(PATH).isEmpty(),
                    "the destroyed endpoint withdrew its context from the live application");
        } finally {
            framework.destroy();
        }
    }

    @AfterEach
    void cleanup() {
        ResumableEndpointRegistry.clear();
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void aDeployedEndpointIsResumableInItsApplicationOnly() {
        var deployed = new AtmosphereFramework();
        deployed.init();
        var other = new AtmosphereFramework();
        other.init();
        try {
            new AiEndpointProcessor().handle(deployed, (Class) Endpoint.class);

            assertTrue(DurableRuns.of(deployed.getAtmosphereConfig()).endpoint(PATH).isPresent(),
                    "the endpoint is registered with its application at deploy");
            assertTrue(DurableRuns.of(other.getAtmosphereConfig()).endpoint(PATH).isEmpty(),
                    "another application does not see it");
            assertTrue(ResumableEndpointRegistry.lookup(PATH).isEmpty(),
                    "nothing is registered process-wide");
        } finally {
            deployed.destroy();
            other.destroy();
        }
        assertTrue(DurableRuns.of(deployed.getAtmosphereConfig()).endpoint(PATH).isEmpty(),
                "the application's shutdown removes it");
    }
}
