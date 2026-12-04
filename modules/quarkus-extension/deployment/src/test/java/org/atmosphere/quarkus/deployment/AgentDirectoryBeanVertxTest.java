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
package org.atmosphere.quarkus.deployment;

import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.invoke.AgentDirectory;
import org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The injected {@link AgentDirectory} is the framework's directory, which the
 * processors filled at startup, and it answers an {@code @AiEndpoint} in-process.
 */
public class AgentDirectoryBeanVertxTest {

    private static final String PATH = "/atmosphere/directory-probe";

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(AgentDirectoryBeanVertxTest.class, Probe.class))
            .overrideConfigKey("quarkus.atmosphere.container", "vertx")
            .overrideConfigKey("quarkus.http.test-port", "0");

    @AiEndpoint(path = PATH)
    @AgentScope(unrestricted = true, justification = "Test fixture: echoes any prompt.")
    public static class Probe {

        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            session.send("echo: " + message);
            session.complete();
        }
    }

    @Inject
    AgentDirectory directory;

    @Test
    public void theInjectedDirectoryIsTheFrameworksAndAnswersInProcess() {
        var framework = LazyAtmosphereConfigurator.getFramework();
        assertSame(AgentDirectory.of(framework.getAtmosphereConfig()), directory,
                "the bean must be the directory the processors register into");
        assertEquals("echo: hi", directory.agent(PATH).ask("hi"));
    }
}
