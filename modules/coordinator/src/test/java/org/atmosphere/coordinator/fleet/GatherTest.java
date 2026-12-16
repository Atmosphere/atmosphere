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

import org.atmosphere.coordinator.fleet.GatherFixtures.ScriptedTransport;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.BLOCK;
import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.FAIL;
import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.GATED_FAIL;
import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.GATED_SUCCEED;
import static org.atmosphere.coordinator.fleet.GatherFixtures.Behaviour.SUCCEED;
import static org.atmosphere.coordinator.fleet.GatherFixtures.async;
import static org.atmosphere.coordinator.fleet.GatherFixtures.await;
import static org.atmosphere.coordinator.fleet.GatherFixtures.fleet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AgentFleet#parallel(Gather, AgentCall...)} returns once its rule is
 * decided, cancels the branches still running so their dispatch stops, and
 * settles every branch.
 */
class GatherTest {

    private static AgentCall call(String agent) {
        return new AgentCall(agent, "assess", Map.of("q", "risk"));
    }

    @Test
    void firstSuccessReturnsOnTheFirstSuccessAndInterruptsTheLosers() throws Exception {
        var transport = new ScriptedTransport(Map.of(
                "fast", GATED_SUCCEED, "slow", BLOCK, "slower", BLOCK));
        var fleet = fleet(transport, 0, "fast", "slow", "slower");

        var pending = async(() -> fleet.parallel(Gather.first(),
                call("fast"), call("slow"), call("slower")));
        transport.awaitEntered("fast", "slow", "slower");
        transport.release("fast");
        var gathered = await(pending);

        assertTrue(gathered.satisfied());
        assertEquals(List.of("fast answer"),
                gathered.accepted().stream().map(AgentResult::text).toList());
        assertEquals(Set.of("slow", "slower"), gathered.superseded());
        transport.awaitInterrupts(2);
        assertEquals(Set.of("slow", "slower"), transport.interruptedAgents.keySet());
        assertEquals(List.of("fast", "slow", "slower"), List.copyOf(gathered.settled().keySet()));
        assertTrue(gathered.settled().get("slow").text().startsWith("Superseded"),
                gathered.settled().get("slow").text());
        assertFalse(gathered.settled().get("slow").success());
    }

    @Test
    void atLeastTwoOfThreeReturnsAtTwoAndCancelsTheSlowOne() throws Exception {
        var transport = new ScriptedTransport(Map.of(
                "a", GATED_SUCCEED, "b", GATED_SUCCEED, "slow", BLOCK));
        var fleet = fleet(transport, 0, "a", "b", "slow");

        var pending = async(() -> fleet.parallel(Gather.atLeast(2),
                call("a"), call("b"), call("slow")));
        transport.awaitEntered("a", "b", "slow");
        transport.release("a");
        transport.release("b");
        var gathered = await(pending);

        assertTrue(gathered.satisfied());
        assertEquals(2, gathered.accepted().size());
        assertEquals(Set.of("a", "b"),
                Set.copyOf(gathered.accepted().stream().map(AgentResult::agentName).toList()));
        assertEquals(Set.of("slow"), gathered.superseded());
        transport.awaitInterrupts(1);
        assertTrue(gathered.settled().get("a").success());
        assertTrue(gathered.settled().get("b").success());
    }

    @Test
    void atLeastThreeIsUnsatisfiedAsSoonAsOneBranchFails() throws Exception {
        var transport = new ScriptedTransport(Map.of(
                "broken", GATED_FAIL, "slow", BLOCK, "slower", BLOCK));
        var fleet = fleet(transport, 0, "broken", "slow", "slower");

        var pending = async(() -> fleet.parallel(Gather.atLeast(3),
                call("broken"), call("slow"), call("slower")));
        transport.awaitEntered("broken", "slow", "slower");
        transport.release("broken");
        // The two blocked branches would only end at the 60s agent timeout:
        // returning within the await's bound proves the gather did not wait for them.
        var gathered = await(pending);

        assertFalse(gathered.satisfied());
        assertTrue(gathered.accepted().isEmpty());
        assertEquals(Set.of("slow", "slower"), gathered.superseded());
        transport.awaitInterrupts(2);
        assertEquals("broken failed", gathered.settled().get("broken").text());
        assertEquals(3, gathered.settled().size());
    }

    @Test
    void anExpiredDeadlineCancelsEveryBranch() throws Exception {
        var transport = new ScriptedTransport(Map.of("a", BLOCK, "b", BLOCK, "c", BLOCK));
        var fleet = fleet(transport, 0, "a", "b", "c");

        var started = System.nanoTime();
        var gathered = fleet.parallel(Gather.all().within(Duration.ofMillis(300)),
                call("a"), call("b"), call("c"));
        var elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertFalse(gathered.satisfied());
        assertTrue(elapsedMs >= 300, "the gather must wait for its deadline, waited " + elapsedMs);
        assertTrue(elapsedMs < 10_000, "the gather must not wait for the agent timeout");
        assertEquals(Set.of("a", "b", "c"), gathered.superseded());
        for (var result : gathered.settled().values()) {
            assertFalse(result.success());
            assertTrue(result.text().contains("deadline"), result.text());
        }
        transport.awaitInterrupts(3);
    }

    @Test
    void everyBranchIsSettledAndKeyedLikeParallel() throws Exception {
        var transport = new ScriptedTransport(Map.of("a", SUCCEED, "b", FAIL));
        var fleet = fleet(transport, 0, "a", "b");

        var gathered = fleet.parallel(Gather.atLeast(1), call("a"), call("a"), call("b"));
        var plain = fleet.parallel(call("a"), call("a"), call("b"));

        assertEquals(List.copyOf(plain.keySet()), List.copyOf(gathered.settled().keySet()));
        assertEquals(List.of("a", "a#2", "b"), List.copyOf(gathered.settled().keySet()));
        assertTrue(gathered.satisfied());
        for (var result : gathered.settled().values()) {
            // Each branch has its own outcome: none is left without one.
            assertTrue(result.text().endsWith("answer") || result.text().endsWith("failed")
                    || result.text().startsWith("Superseded"), result.text());
        }
    }

    @Test
    void allIsSatisfiedOnlyWhenEveryBranchSucceeds() throws Exception {
        var transport = new ScriptedTransport(Map.of("a", SUCCEED, "b", SUCCEED, "c", SUCCEED));
        var fleet = fleet(transport, 0, "a", "b", "c");

        var gathered = fleet.parallel(Gather.all(), call("a"), call("b"), call("c"));

        assertTrue(gathered.satisfied());
        assertEquals(3, gathered.accepted().size());
        assertTrue(gathered.superseded().isEmpty());
    }

    @Test
    void firstWhereAcceptsTheFirstResultThatPassesItsCondition() throws Exception {
        var transport = new ScriptedTransport(Map.of(
                "draft", SUCCEED, "expert", GATED_SUCCEED, "slow", BLOCK));
        var fleet = fleet(transport, 0, "draft", "expert", "slow");

        var pending = async(() -> fleet.parallel(
                Gather.firstWhere(r -> r.success() && r.agentName().equals("expert")),
                call("draft"), call("expert"), call("slow")));
        transport.awaitEntered("draft", "expert", "slow");
        transport.release("expert");
        var gathered = await(pending);

        assertTrue(gathered.satisfied());
        assertEquals(List.of("expert"),
                gathered.accepted().stream().map(AgentResult::agentName).toList());
        assertTrue(gathered.superseded().contains("slow"), "the branch still running is cut short");
        assertFalse(gathered.superseded().contains("expert"), "the accepted result is never superseded");
        // "draft" returns at once, but whether its call had finished before
        // "expert" decided the rule is a race. Every branch is in settled():
        // draft keeps its own successful result, or, when the cancel reached
        // it first, is superseded and settles as a failure.
        var draft = gathered.settled().get("draft");
        assertTrue(draft.success() != gathered.superseded().contains("draft"),
                () -> "draft keeps its result or is superseded: draft=" + draft
                        + " superseded=" + gathered.superseded());
        transport.awaitInterrupts(1);
    }

    @Test
    void aConditionThatThrowsCountsAsNotPassing() throws Exception {
        var transport = new ScriptedTransport(Map.of("a", SUCCEED));
        var fleet = fleet(transport, 0, "a");

        var gathered = fleet.parallel(Gather.firstWhere(r -> {
            throw new IllegalStateException("bad condition");
        }), call("a"));

        assertFalse(gathered.satisfied());
        assertTrue(gathered.settled().get("a").success());
    }

    @Test
    void anInterruptedCallerGetsAnUnsatisfiedGatherAndKeepsItsInterrupt() throws Exception {
        var transport = new ScriptedTransport(Map.of("a", BLOCK, "b", BLOCK));
        var fleet = fleet(transport, 0, "a", "b");
        var stillInterrupted = new AtomicBoolean();
        var caller = new java.util.concurrent.atomic.AtomicReference<Thread>();

        var pending = async(() -> {
            caller.set(Thread.currentThread());
            var gathered = fleet.parallel(Gather.all(), call("a"), call("b"));
            stillInterrupted.set(Thread.currentThread().isInterrupted());
            return gathered;
        });
        transport.awaitEntered("a", "b");
        caller.get().interrupt();
        var gathered = await(pending);

        assertFalse(gathered.satisfied());
        assertEquals(Set.of("a", "b"), gathered.superseded());
        assertTrue(stillInterrupted.get(), "the caller's interrupt flag must be restored");
        transport.awaitInterrupts(2);
    }

    @Test
    void invalidArgumentsAreRejectedBeforeAnyDispatch() {
        var transport = new ScriptedTransport(Map.of("a", SUCCEED, "b", SUCCEED, "c", SUCCEED));
        var fleet = fleet(transport, 0, "a", "b", "c");

        assertThrows(IllegalArgumentException.class, () -> Gather.atLeast(0));
        assertThrows(IllegalArgumentException.class, () -> Gather.atLeast(-1));
        assertThrows(IllegalArgumentException.class,
                () -> Gather.first().within(Duration.ofMillis(-1)));
        assertThrows(IllegalArgumentException.class,
                () -> Gather.atLeast(2).within(Duration.ZERO));
        assertThrows(NullPointerException.class, () -> Gather.firstWhere(null));
        assertThrows(IllegalArgumentException.class,
                () -> fleet.parallel(Gather.atLeast(4), call("a"), call("b"), call("c")));
        assertThrows(IllegalArgumentException.class, () -> fleet.parallel(Gather.all()));
        assertThrows(IllegalArgumentException.class,
                () -> fleet.parallel(Gather.all(), (AgentCall[]) null));
        assertThrows(IllegalArgumentException.class,
                () -> fleet.parallel(Gather.all(), call("a"), null));
        assertThrows(NullPointerException.class, () -> fleet.parallel((Gather) null, call("a")));
        assertThrows(IllegalArgumentException.class,
                () -> fleet.parallel(Gather.all(), call("a"), call("unknown")));
        assertEquals(0, transport.totalSends(), "a rejected gather must dispatch nothing");
    }

    @Test
    void withinReturnsACopyCarryingTheDeadline() {
        var rule = Gather.atLeast(2);
        var timed = rule.within(Duration.ofSeconds(5));

        assertNull(rule.deadline());
        assertEquals(new Gather.AtLeast(2, Duration.ofSeconds(5)), timed);
        assertEquals(Duration.ofSeconds(1), Gather.all().within(Duration.ofSeconds(1)).deadline());
        assertEquals(Duration.ofSeconds(1), Gather.first().within(Duration.ofSeconds(1)).deadline());
    }
}
