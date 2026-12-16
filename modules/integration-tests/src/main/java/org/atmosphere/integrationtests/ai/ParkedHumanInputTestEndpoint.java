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
 * The parked-run e2e: the question outlives the turn (a 60 second question on
 * an endpoint whose turns last 5 seconds), so the durable run parks on it
 * instead of holding a thread. The client gets the question and the
 * {@code ai.run.parked} frame, may leave, reattaches with the run id, answers,
 * and the woken run streams what it does with the answer. A run parks only for
 * a resolved, non-anonymous principal: {@link TestPrincipalInterceptor} names
 * it from the connection's {@code X-Test-Principal} header.
 */
@AiEndpoint(path = ParkedHumanInputTestEndpoint.PATH, timeout = 5_000L, systemPrompt = "You publish posts.")
public class ParkedHumanInputTestEndpoint {

    /** Where the endpoint is served. */
    public static final String PATH = "/ai/human-input-parked";

    /** What the body sends before it asks; a woken drive does not send it again. */
    public static final String PREFACE = "Checking where to publish. ";

    @Prompt
    public void onPrompt(String message, StreamingSession session, HumanDesk desk) {
        session.send(PREFACE);
        var answer = desk.ask(HumanQuestion.of("plan", "Where should \"" + message + "\" be published?",
                        HumanInputTestEndpoint.Plan.class)
                .context(Map.of("post", message))
                .timeout(Duration.ofSeconds(60)));
        var reply = switch (answer) {
            case HumanAnswer.Given<HumanInputTestEndpoint.Plan> given -> given.answer().publish()
                    ? "publishing to " + given.answer().channel()
                    : "keeping it as a draft for " + given.answer().channel();
            case HumanAnswer.Declined<HumanInputTestEndpoint.Plan> declined -> "not publishing: "
                    + (declined.reason() == null || declined.reason().isBlank() ? "declined" : declined.reason());
            case HumanAnswer.Expired<HumanInputTestEndpoint.Plan> expired -> "no answer before " + expired.deadline();
            case HumanAnswer.Withdrawn<HumanInputTestEndpoint.Plan> withdrawn -> "the question was withdrawn";
        };
        session.send(reply);
        session.complete();
    }
}
