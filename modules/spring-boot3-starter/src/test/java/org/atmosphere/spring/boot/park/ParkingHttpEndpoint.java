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
package org.atmosphere.spring.boot.park;

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanQuestion;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The endpoint of {@code ParkedRunRestartTest}: a turn of {@value #TURN_MILLIS}
 * ms that asks a question for {@link #questionTimeout}, longer than the turn,
 * then sends how the question ended and completes. Top-level, in a package of
 * its own that {@code atmosphere.packages} names, so the annotation scan finds
 * it and nothing else of the starter's tests.
 */
@AiEndpoint(path = ParkingHttpEndpoint.PATH, timeout = ParkingHttpEndpoint.TURN_MILLIS)
public class ParkingHttpEndpoint {

    static final String PATH = "/atmosphere/park-e2e";
    static final long TURN_MILLIS = 4_000L;

    /** How long the question waits for its answer. */
    static volatile Duration questionTimeout = Duration.ofSeconds(60);
    /** How many times the body was invoked: its first drive, a restore, a wake. */
    static final AtomicInteger PROMPTS = new AtomicInteger();
    /** How each question ended, as the body saw it. */
    static final List<HumanAnswer<String>> OUTCOMES = new CopyOnWriteArrayList<>();

    static void reset(Duration timeout) {
        questionTimeout = timeout;
        PROMPTS.set(0);
        OUTCOMES.clear();
    }

    @Prompt
    public void onPrompt(String message, StreamingSession session, HumanDesk desk) {
        PROMPTS.incrementAndGet();
        session.send("asked ");
        var answer = desk.ask(HumanQuestion.of("confirm", "Ship " + message + "?", String.class)
                .timeout(questionTimeout));
        OUTCOMES.add(answer);
        var said = switch (answer) {
            case HumanAnswer.Given<String> given -> "given " + given.answer();
            case HumanAnswer.Expired<String> expired -> "expired";
            case HumanAnswer.Declined<String> declined -> "declined";
            case HumanAnswer.Withdrawn<String> withdrawn -> "withdrawn";
        };
        session.send("ended " + said);
        session.complete();
    }
}
