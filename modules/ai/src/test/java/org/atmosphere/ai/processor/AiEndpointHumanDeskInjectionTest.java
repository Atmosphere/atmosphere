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

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.human.HumanQuestion;
import org.atmosphere.ai.invoke.AgentDirectory;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code @AiEndpoint} processor hands a {@code @Prompt} method that
 * declares a {@link HumanDesk} the desk of its turn, asking through its
 * application's pending questions ({@link HumanInputs#of}), with nothing
 * registered by the application itself.
 */
class AiEndpointHumanDeskInjectionTest {

    static final BlockingQueue<HumanAnswer<Boolean>> ENDINGS = new LinkedBlockingQueue<>();

    @AiEndpoint(path = "/atmosphere/human-desk-endpoint")
    public static class AskingEndpoint {
        @Prompt
        public void onPrompt(String message, StreamingSession session, HumanDesk desk) {
            var answer = desk.ask(HumanQuestion.of("ship", "Ship " + message + "?", Boolean.class)
                    .timeout(Duration.ofSeconds(20)));
            ENDINGS.add(answer);
            session.send("ended");
            session.complete();
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void aPromptMethodDeclaringAHumanDeskAsksThroughItsApplicationsQuestions() throws Exception {
        ENDINGS.clear();
        var framework = new AtmosphereFramework();
        framework.init();
        try {
            new AiEndpointProcessor().handle(framework, (Class) AskingEndpoint.class);
            var endpoint = AgentDirectory.of(framework.getAtmosphereConfig()).agent("/atmosphere/human-desk-endpoint");
            var inputs = HumanInputs.of(framework.getAtmosphereConfig());

            try (var cursor = endpoint.turn("order 5").principal("alice").open()) {
                String id = null;
                while (id == null) {
                    var event = cursor.poll(Duration.ofSeconds(10));
                    assertTrue(event.isPresent(), "the turn must have shown its question");
                    if (event.get() instanceof AiEvent.HumanInputRequired question) {
                        id = question.requestId();
                    }
                }
                assertTrue(inputs.isPending(id), "the question waits in the application's registry");

                endpoint.turn("/__approval/" + id + "/respond true").principal("alice").call();

                assertEquals(new HumanAnswer.Given<>(true, "alice"), ENDINGS.poll(10, TimeUnit.SECONDS));
                assertEquals(0, inputs.pendingCount());
            }
        } finally {
            framework.destroy();
        }
    }
}
