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
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.human.HumanAnswer;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.human.HumanQuestion;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.cpr.AtmosphereResource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The roles of a run parked before a restart. Its request's roles
 * ({@code ai.userRoles}) are never replayed: the drives that restore and wake
 * it on another node see none, so a role check in its body fails closed. Who
 * may answer its question is decided as on a live question, by the
 * answerer's own principal and roles against the question the re-driven body
 * asked again: its owner may answer, a holder of one of the question's
 * reviewer roles may answer, and a caller with neither is refused. A run woken
 * on the node it parked on does not see its roles either.
 */
class ParkRolesAfterRestartTest {

    private static final Class<?>[] PARAMETERS =
            {String.class, StreamingSession.class, HumanDesk.class, AtmosphereResource.class};

    private ParkTestSupport.LoggingJournal journal;
    private DurableEndpointHarness first;
    private DurableEndpointHarness second;

    /** Records the roles each drive's request carries, then asks a question reviewers may answer. */
    public static class RoleSeeingEndpoint {
        static final List<Object> ROLES_SEEN = new CopyOnWriteArrayList<>();
        static final List<Object> OUTCOMES = new CopyOnWriteArrayList<>();

        @Prompt
        public void onPrompt(String message, StreamingSession session, HumanDesk desk, AtmosphereResource run) {
            var roles = run.getRequest().getAttribute("ai.userRoles");
            ROLES_SEEN.add(roles == null ? "none" : roles);
            var answer = desk.ask(HumanQuestion.of("confirm", "Ship it?", String.class)
                    .timeout(Duration.ofMinutes(10)).reviewers("reviewer"));
            OUTCOMES.add(answer);
            session.send("ended " + answer);
            session.complete();
        }
    }

    @BeforeEach
    void setUp() {
        RoleSeeingEndpoint.ROLES_SEEN.clear();
        RoleSeeingEndpoint.OUTCOMES.clear();
        journal = new ParkTestSupport.LoggingJournal();
        first = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5), true, Map.of());
        second = new DurableEndpointHarness(journal, "node-b", Duration.ofMinutes(5), true, Map.of());
    }

    @AfterEach
    void tearDown() {
        second.close();
        first.close();
    }

    private static AiEndpointHandler deploy(DurableEndpointHarness node) throws Exception {
        return node.deploy(RoleSeeingEndpoint.class, PARAMETERS, new DurableEndpointHarness.StubRuntime(), null,
                Map.of(HumanDesk.class, HumanDesk.of(node.config())), 30_000L);
    }

    /** Alice, an admin, parks a run on the first node, which is then lost; it is restored on the second. */
    private String[] parkedThenRestored() throws Exception {
        ParkTestSupport.installTimers(first);
        var handler = deploy(first);
        var alice = first.connection("alice");
        alice.getRequest().setAttribute("ai.userRoles", List.of("admin"));
        assertTrue(handler.dispatchPrompt(alice, "order"));
        var id = ParkTestSupport.questionShownTo(first, alice);
        var runId = ParkTestSupport.runIdShownTo(first, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(first.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
        first.close();

        ParkTestSupport.installTimers(second);
        deploy(second);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(second.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks again on the second node");
        assertTrue(HumanInputs.of(second.config()).isParked(id), "the same question");
        assertEquals(List.of(List.of("admin"), "none"), RoleSeeingEndpoint.ROLES_SEEN,
                "the restored drive sees none of the run's roles: a role check in it fails closed");
        return new String[] {runId, id};
    }

    @Test
    void theOwnerAnswersARunRestoredAfterARestartWhoseRolesAreNotReplayed() throws Exception {
        var parked = parkedThenRestored();
        var inputs = HumanInputs.of(second.config());
        var alice = second.connection("alice");

        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED,
                inputs.answer("/__approval/" + parked[1] + "/respond \"ship\"",
                        new HumanInputs.Answerer("alice", alice.uuid(), Set.of())));

        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        var given = assertInstanceOf(HumanAnswer.Given.class, RoleSeeingEndpoint.OUTCOMES.get(0));
        assertEquals("alice", given.answeredBy());
        assertEquals("none", RoleSeeingEndpoint.ROLES_SEEN.get(2), "the waking drive sees no role either");
    }

    @Test
    void aReviewerAnswersByTheRolesOfItsOwnConnectionAndACallerWithoutOneIsRefused() throws Exception {
        var parked = parkedThenRestored();
        var inputs = HumanInputs.of(second.config());
        var mallory = second.connection("mallory");
        var bob = second.connection("bob");

        assertEquals(HumanInputs.AnswerOutcome.REFUSED,
                inputs.answer("/__approval/" + parked[1] + "/respond \"ship\"",
                        new HumanInputs.Answerer("mallory", mallory.uuid(), Set.of("admin"))),
                "neither the owner nor a reviewer: the run's own roles grant nothing");
        assertTrue(inputs.isParked(parked[1]), "still waits");
        assertTrue(journal.lookupCommitted(parked[0], ParkTestSupport.stepKey(journal, parked[0])).isEmpty(),
                "nothing recorded");

        assertEquals(HumanInputs.AnswerOutcome.ACCEPTED,
                inputs.answer("/__approval/" + parked[1] + "/respond \"ok\"",
                        new HumanInputs.Answerer("bob", bob.uuid(), Set.of("reviewer"))));

        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        assertEquals("bob", assertInstanceOf(HumanAnswer.Given.class, RoleSeeingEndpoint.OUTCOMES.get(0))
                .answeredBy());
    }

    @Test
    void aRunWokenOnTheNodeItParkedOnSeesNoneOfItsRolesEitherEvenGivenAsText() throws Exception {
        ParkTestSupport.installTimers(first);
        var handler = deploy(first);
        var alice = first.connection("alice");
        alice.getRequest().setAttribute("ai.userRoles", "admin");
        assertTrue(handler.dispatchPrompt(alice, "order"));
        var id = ParkTestSupport.questionShownTo(first, alice);
        var runId = ParkTestSupport.runIdShownTo(first, alice);
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(first.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");

        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"ship\""));

        DurableEndpointHarness.awaitThat(() -> journal.count("markTerminal:COMMITTED") == 1, journal.log.toString());
        assertEquals(List.of("admin", "none"), RoleSeeingEndpoint.ROLES_SEEN,
                "the waking drive sees none of the run's roles: a role check in it fails closed");
    }
}
