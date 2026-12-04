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
package org.atmosphere.agentdirectory;

import org.atmosphere.ai.invoke.AgentDirectory;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link AgentDirectory} bean is the directory the framework's agent
 * processor filled: a Spring bean calls an {@code @Agent} in-process by name,
 * and closing the application empties it.
 */
class AgentDirectoryBeanTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class Application {
    }

    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    @Test
    void theBeanIsTheApplicationsDirectoryAndAnswersInProcess() {
        var context = new SpringApplicationBuilder(Application.class)
                .properties("server.port=0", "atmosphere.packages=org.atmosphere.agentdirectory.agents")
                .run();
        AgentDirectory directory;
        try {
            directory = context.getBean(AgentDirectory.class);
            var framework = context.getBean(AtmosphereFramework.class);

            assertSame(AgentDirectory.of(framework.getAtmosphereConfig()), directory,
                    "the bean must be the directory the processors register into");
            assertTrue(directory.names().contains("echo"), directory.names().toString());
            assertEquals("echo: hi", directory.agent("echo").ask("hi"));
        } finally {
            context.close();
        }
        assertTrue(directory.isClosed(), "closing the application closes its directory");
        assertTrue(directory.names().isEmpty());
    }
}
