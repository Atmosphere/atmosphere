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
package org.atmosphere.coordinator.fleet;

import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.PolicyContext;
import org.atmosphere.ai.governance.PolicyDecision;
import org.atmosphere.coordinator.fleet.GatherFixtures.ScriptedTransport;
import org.atmosphere.coordinator.journal.CoordinationEvent;
import org.atmosphere.coordinator.journal.EventEnvelope;
import org.atmosphere.coordinator.journal.InMemoryCoordinationJournal;
import org.atmosphere.coordinator.journal.JournalingAgentFleet;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.BLOCK;
import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.GATED_SUCCEED;
import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.HOLD_THEN_SUCCEED;
import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.SUCCEED;
import static org.atmosphere.coordinator.fleet.GatherFixtures.async;
import static org.atmosphere.coordinator.fleet.GatherFixtures.await;
import static org.atmosphere.coordinator.fleet.GatherFixtures.fleet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gather behaves the same through the decorations a {@code @Coordinator}'s
 * fleet carries: governance ({@link InterceptingAgentFleet} with a
 * {@link GovernanceFleetInterceptor}) around journaling
 * ({@link JournalingAgentFleet}) around the {@link DefaultAgentFleet} that owns
 * the dispatch permits. The losers are interrupted, a policy's deny is a failed
 * branch, the journal records the dispatches and the superseded branches, and
 * the fleet's {@code maxParallel} still bounds the fan-out.
 */
class GatherDecoratedFleetParityTest {

    private static final String COORDINATOR = "gatherer";

    /** Denies every dispatch to the agent named {@code denied}. */
    private record DenyAgentPolicy(String denied) implements GovernancePolicy {
        @Override public String name() { return "deny-" + denied; }
        @Override public String source() { return "test"; }
        @Override public String version() { return "1"; }
        @Override public PolicyDecision evaluate(PolicyContext context) {
            return denied.equals(context.request().metadata().get("fleet.dispatch.agent"))
                    ? PolicyDecision.deny(denied + " is off-scope")
                    : PolicyDecision.admit();
        }
    }

    private record Decorated(AgentFleet fleet, InMemoryCoordinationJournal journal) { }

    private static Decorated decorated(DefaultAgentFleet base, String deniedAgent) {
        var journal = new InMemoryCoordinationJournal();
        var journaling = new JournalingAgentFleet(base, journal, COORDINATOR);
        var governed = journaling.withInterceptor(
                new GovernanceFleetInterceptor(List.of(new DenyAgentPolicy(deniedAgent))));
        assertTrue(governed instanceof InterceptingAgentFleet);
        return new Decorated(governed, journal);
    }

    private static AgentCall call(String agent) {
        return new AgentCall(agent, "assess", Map.of("q", "risk"));
    }

    private static Gathered firstSuccessWithTwoLosers(AgentFleet fleet, ScriptedTransport transport)
            throws Exception {
        var pending = async(() -> fleet.parallel(Gather.first(),
                call("fast"), call("slow"), call("slower")));
        transport.awaitEntered("fast", "slow", "slower");
        transport.release("fast");
        return await(pending);
    }

    @Test
    void theLosersAreInterruptedThroughTheDecorationsAsOnThePlainFleet() throws Exception {
        var plainTransport = new ScriptedTransport(Map.of(
                "fast", GATED_SUCCEED, "slow", BLOCK, "slower", BLOCK));
        var plain = firstSuccessWithTwoLosers(
                fleet(plainTransport, 0, "fast", "slow", "slower"), plainTransport);

        var transport = new ScriptedTransport(Map.of(
                "fast", GATED_SUCCEED, "slow", BLOCK, "slower", BLOCK));
        var decorated = decorated(fleet(transport, 0, "fast", "slow", "slower"), "nobody");
        var gathered = firstSuccessWithTwoLosers(decorated.fleet(), transport);

        transport.awaitInterrupts(2);
        plainTransport.awaitInterrupts(2);
        assertEquals(plain.satisfied(), gathered.satisfied());
        assertEquals(plain.superseded(), gathered.superseded());
        assertEquals(Set.of("slow", "slower"), gathered.superseded());
        assertEquals(List.copyOf(plain.settled().keySet()), List.copyOf(gathered.settled().keySet()));
        assertEquals(plain.accepted().stream().map(AgentResult::text).toList(),
                gathered.accepted().stream().map(AgentResult::text).toList());
    }

    @Test
    void theJournalHoldsEachDispatchAndEachSupersededBranchUnderItsDispatch() throws Exception {
        var transport = new ScriptedTransport(Map.of(
                "fast", GATED_SUCCEED, "slow", BLOCK, "slower", BLOCK));
        var decorated = decorated(fleet(transport, 0, "fast", "slow", "slower"), "nobody");

        firstSuccessWithTwoLosers(decorated.fleet(), transport);

        var envelopes = decorated.journal().retrieveEnveloped(COORDINATOR);
        var dispatchIdByAgent = new HashMap<String, String>();
        for (var envelope : envelopes) {
            if (envelope.event() instanceof CoordinationEvent.AgentDispatched dispatched) {
                dispatchIdByAgent.put(dispatched.agentName(), envelope.eventId());
            }
        }
        assertEquals(Set.of("fast", "slow", "slower"), dispatchIdByAgent.keySet());

        var superseded = envelopes.stream()
                .filter(e -> e.event() instanceof CoordinationEvent.AgentSuperseded)
                .toList();
        assertEquals(Set.of("slow", "slower"), superseded.stream()
                .map(e -> ((CoordinationEvent.AgentSuperseded) e.event()).agentName())
                .collect(Collectors.toSet()));
        for (EventEnvelope envelope : superseded) {
            var agent = ((CoordinationEvent.AgentSuperseded) envelope.event()).agentName();
            assertEquals(dispatchIdByAgent.get(agent), envelope.parentEventId(),
                    "AgentSuperseded must be a child of its branch's AgentDispatched");
        }
        assertTrue(envelopes.stream().anyMatch(e -> e.event() instanceof CoordinationEvent.AgentCompleted
                        completed && completed.agentName().equals("fast")),
                "the winner's completion is journaled");
        assertTrue(envelopes.stream().noneMatch(e -> e.event() instanceof CoordinationEvent.AgentCompleted
                        completed && !completed.agentName().equals("fast")),
                "a superseded branch must not be journaled as completed");
        assertEquals(1, envelopes.stream()
                .filter(e -> e.event() instanceof CoordinationEvent.CoordinationCompleted).count(),
                "the fan-out completes once every branch is settled");
    }

    @Test
    void aDeniedBranchIsAFailedBranchNotACrash() throws Exception {
        var transport = new ScriptedTransport(Map.of(
                "ok", SUCCEED, "also-ok", SUCCEED, "off-scope", SUCCEED));
        var decorated = decorated(fleet(transport, 0, "ok", "also-ok", "off-scope"), "off-scope");

        var gathered = decorated.fleet().parallel(Gather.atLeast(2),
                call("ok"), call("off-scope"), call("also-ok"));

        assertTrue(gathered.satisfied());
        assertEquals(List.of("ok", "off-scope", "also-ok"), List.copyOf(gathered.settled().keySet()));
        var denied = gathered.settled().get("off-scope");
        assertFalse(denied.success());
        assertTrue(denied.text().contains("fleet-interceptor denied"), denied.text());
        assertEquals(0, transport.sends("off-scope"), "a denied branch is never dispatched");
        assertFalse(gathered.superseded().contains("off-scope"));
    }

    @Test
    void aDenyMakesAllUnsatisfiedAndCancelsTheOtherBranches() throws Exception {
        var transport = new ScriptedTransport(Map.of("slow", BLOCK, "off-scope", SUCCEED));
        var decorated = decorated(fleet(transport, 0, "slow", "off-scope"), "off-scope");

        var gathered = decorated.fleet().parallel(Gather.all(), call("slow"), call("off-scope"));

        assertFalse(gathered.satisfied());
        assertEquals(Set.of("slow"), gathered.superseded());
        assertEquals(0, transport.sends("off-scope"));
    }

    @Test
    void maxParallelOneSerialisesTheBranchesThroughTheDecorations() throws Exception {
        var transport = new ScriptedTransport(Map.of(
                "a", HOLD_THEN_SUCCEED, "b", HOLD_THEN_SUCCEED, "c", HOLD_THEN_SUCCEED));
        var decorated = decorated(fleet(transport, 1, "a", "b", "c"), "nobody");

        var gathered = decorated.fleet().parallel(Gather.all(), call("a"), call("b"), call("c"));

        assertTrue(gathered.satisfied());
        assertEquals(3, gathered.accepted().size());
        assertEquals(1, transport.maxInFlight.get(),
                "maxParallel=1 must hold through governance and journaling");
    }
}
