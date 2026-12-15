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
package org.atmosphere.ai.human;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A parked question in the application's registry: answerable with no thread
 * waiting, ended only through the application's settler, and dropped, not
 * ended, when the application shuts down.
 */
class HumanInputsParkedTest {

    private static final String ID = "hin_0123456789abcdef01234567";
    private final HumanInputs inputs = HumanInputs.create(10);

    @AfterEach
    void tearDown() {
        inputs.close();
    }

    private HumanInputs.Pending<String> park(Instant deadline) {
        return inputs.registerParked(HumanQuestion.of("confirm", "Ship it?", String.class),
                new HumanInputs.Asker("alice", uuid -> false),
                new HumanInputs.ParkedQuestion(ID, "run-1", "step-1", deadline));
    }

    private static HumanInputs.Answerer alice() {
        return new HumanInputs.Answerer("alice", "conn-1", Set.of());
    }

    @Test
    void withNoSettlerAnAnswerIsNotAcceptedAndTheQuestionStaysParked() {
        var entry = park(Instant.now().plus(Duration.ofMinutes(10)));
        assertTrue(inputs.isParked(ID));
        assertEquals(HumanInputs.AnswerOutcome.UNKNOWN, inputs.answer(HumanDeskTestSupport.respond(ID, "\"yes\""),
                alice()));
        assertTrue(inputs.isParked(ID), "still parked");
        assertFalse(entry.answer.isDone(), "nothing was acknowledged");
    }

    @Test
    void theSettlerReceivesTheAnswerOfTheAuthorizedAnswererOnly() {
        List<HumanAnswer<?>> settled = new CopyOnWriteArrayList<>();
        inputs.parkedSettler((question, answer) -> {
            assertEquals(new HumanInputs.ParkedQuestion(ID, "run-1", "step-1", question.deadline()), question);
            settled.add(answer);
            return HumanInputs.AnswerOutcome.ACCEPTED;
        });
        park(Instant.now().plus(Duration.ofMinutes(10)));

        assertEquals(HumanInputs.AnswerOutcome.REFUSED, inputs.answer(HumanDeskTestSupport.respond(ID, "\"no\""),
                new HumanInputs.Answerer("mallory", "conn-2", Set.of())));
        assertTrue(settled.isEmpty(), "a refused answer never reaches the settler");
        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED, inputs.answer(HumanDeskTestSupport.respond(ID, "\"yes\""),
                alice()));
        assertEquals(List.of(new HumanAnswer.Given<>("yes", "alice")), settled);
    }

    @Test
    void anAnswerPastTheParkedDeadlineIsNotAccepted() {
        List<HumanAnswer<?>> settled = new CopyOnWriteArrayList<>();
        inputs.parkedSettler((question, answer) -> {
            settled.add(answer);
            return HumanInputs.AnswerOutcome.ACCEPTED;
        });
        park(Instant.now().minusSeconds(1));
        assertEquals(HumanInputs.AnswerOutcome.UNKNOWN, inputs.answer(HumanDeskTestSupport.respond(ID, "\"yes\""),
                alice()));
        assertTrue(settled.isEmpty());
    }

    @Test
    void endingOrDroppingAParkedQuestionRemovesIt() {
        var entry = park(Instant.now().plus(Duration.ofMinutes(10)));
        assertTrue(inputs.endParked(ID, new HumanAnswer.Given<>("yes", "alice")));
        assertEquals(new HumanAnswer.Given<>("yes", "alice"), entry.answer.getNow(null));
        assertFalse(inputs.isPending(ID));
        assertFalse(inputs.endParked(ID, new HumanAnswer.Given<>("again", "alice")), "ended once");

        park(Instant.now().plus(Duration.ofMinutes(10)));
        assertTrue(inputs.dropParked(ID));
        assertFalse(inputs.isPending(ID));
    }

    @Test
    void shuttingDownDropsAParkedQuestionWithoutEndingIt() {
        var entry = park(Instant.now().plus(Duration.ofMinutes(10)));
        inputs.close();
        assertFalse(inputs.isPending(ID), "dropped");
        assertFalse(entry.answer.isDone(), "not withdrawn: the journal still holds the question");
        assertThrows(IllegalStateException.class, () -> park(Instant.now().plus(Duration.ofMinutes(10))),
                "a closed registry parks nothing more");
    }
}
