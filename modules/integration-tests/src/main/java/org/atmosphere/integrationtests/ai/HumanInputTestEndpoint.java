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
package org.atmosphere.integrationtests.ai;

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanQuestion;

import java.time.Duration;
import java.util.Map;

/**
 * The {@code HumanDesk} e2e: a real annotated endpoint, registered through
 * {@code AiEndpointProcessor} and served by {@code AiEndpointHandler}, whose
 * {@code @Prompt} body asks the person a typed question and streams what it
 * does with the answer. The client answers on its own connection with
 * {@code /__approval/<requestId>/respond <json>} or declines with
 * {@code /__approval/<requestId>/deny <reason>}.
 */
@AiEndpoint(path = HumanInputTestEndpoint.PATH, systemPrompt = "You publish posts.")
public class HumanInputTestEndpoint {

    /** Where the endpoint is served. */
    public static final String PATH = "/ai/human-input";

    /** The answer the question asks for. */
    public record Plan(String channel, boolean publish) {
    }

    @Prompt
    public void onPrompt(String message, StreamingSession session, HumanDesk desk) {
        var answer = desk.ask(HumanQuestion.of("plan", "Where should \"" + message + "\" be published?", Plan.class)
                .context(Map.of("post", message))
                .timeout(Duration.ofSeconds(30)));
        var reply = switch (answer) {
            case HumanAnswer.Given<Plan> given -> given.answer().publish()
                    ? "publishing to " + given.answer().channel()
                    : "keeping it as a draft for " + given.answer().channel();
            case HumanAnswer.Declined<Plan> declined -> "not publishing: "
                    + (declined.reason() == null || declined.reason().isBlank() ? "declined" : declined.reason());
            case HumanAnswer.Expired<Plan> expired -> "no answer before " + expired.deadline();
            case HumanAnswer.Withdrawn<Plan> withdrawn -> "the question was withdrawn";
        };
        session.send(reply);
        session.complete();
    }
}
