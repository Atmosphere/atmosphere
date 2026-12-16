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

import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code HumanDesk} question asked by a turn that already ended (from a
 * thread the turn left behind, after its {@code complete()}) is not asked:
 * the turn's deadline went with the turn, so the question would otherwise
 * wait its whole timeout with nobody able to see its card. It expires at
 * once, unseen, and a durable run records nothing for it; with parking
 * available it does not park either.
 */
class HumanDeskEndedTurnTest {

    private ParkTestSupport.LoggingJournal journal;
    private DurableEndpointHarness node;

    @BeforeEach
    void setUp() {
        ParkTestSupport.ParkingEndpoint.reset();
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.ASK_AFTER_END;
        journal = new ParkTestSupport.LoggingJournal();
        node = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5), true, Map.of());
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        node.close();
    }

    @Test
    void aQuestionAskedAfterItsTurnEndedExpiresAtOnceUnseenAndUnrecorded() throws Exception {
        assertEndsAtOnce(false);
    }

    @Test
    void aQuestionAskedAfterItsTurnEndedNeitherWaitsNorParksWhereParkingIsAvailable() throws Exception {
        assertEndsAtOnce(true);
    }

    private void assertEndsAtOnce(boolean parkingInstalled) throws Exception {
        var timers = parkingInstalled ? ParkTestSupport.installTimers(node) : null;
        var handler = ParkTestSupport.deployParking(node, 30_000L);
        var alice = node.connection("alice");

        assertTrue(handler.dispatchPrompt(alice, "order 1"));

        // Ten minutes is the question's timeout: a wait would outlast this bound.
        DurableEndpointHarness.awaitThat(() -> ParkTestSupport.ParkingEndpoint.ASK_MILLIS.get() != null,
                "the question asked after the turn ended must end at once, not wait its timeout");
        var outcome = ParkTestSupport.ParkingEndpoint.OUTCOMES.get(0);
        assertInstanceOf(HumanAnswer.Expired.class, outcome, "expired: " + outcome);
        assertTrue(ParkTestSupport.ParkingEndpoint.ASK_MILLIS.get() < 2_000,
                "no wait: " + ParkTestSupport.ParkingEndpoint.ASK_MILLIS.get() + " ms");
        assertTrue(node.written(alice).stream().noneMatch(f -> f.contains("\"human-input-required\"")),
                "no card for a turn that ended: " + node.written(alice));
        assertEquals(0, HumanInputs.of(node.config()).pendingCount(), "nothing waits");
        var runId = ParkTestSupport.runIdShownTo(node, alice);
        assertTrue(journal.fold(runId).stream().noneMatch(e -> e.kind() == EffectKind.HUMAN_INPUT),
                "an expiry nobody saw is not recorded: " + journal.fold(runId));
        assertEquals(0, DurableRuns.of(node.config()).parkedRuns().count(), "nothing parked");
        if (timers != null) {
            assertTrue(timers.calls.isEmpty(), "no park timer armed: " + timers.calls);
        }
    }
}
