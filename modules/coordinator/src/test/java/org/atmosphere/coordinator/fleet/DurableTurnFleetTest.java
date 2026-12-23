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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.resume.DurableRunConfig;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.coordinator.journal.InMemoryCoordinationJournal;
import org.atmosphere.coordinator.journal.JournalingAgentFleet;
import org.atmosphere.coordinator.transport.AgentTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The fleet of a durable turn records each delegated call as a step of the
 * run, and a resumed turn takes the committed steps from the journal: only the
 * calls that never committed reach their agents again.
 */
class DurableTurnFleetTest {

    private static final String RUN = "run-1";

    private InMemoryEffectJournal journal;
    private final List<CountDownLatch> toRelease = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        journal = new InMemoryEffectJournal();
    }

    @AfterEach
    void tearDown() {
        toRelease.forEach(CountDownLatch::countDown);
    }

    /** Agents answering {@code "<prefix><agent>:<n>"} for their n-th call, recording each dispatch. */
    private static final class Agents implements AgentTransport {
        final String prefix;
        final List<String> calls = new CopyOnWriteArrayList<>();
        final Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
        final Map<String, CountDownLatch> blocked = new ConcurrentHashMap<>();
        final Map<String, CountDownLatch> started = new ConcurrentHashMap<>();
        volatile String failing;

        Agents() {
            this("");
        }

        Agents(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public AgentResult send(String agentName, String skill, Map<String, Object> args) {
            calls.add(agentName);
            var n = counts.computeIfAbsent(agentName, k -> new AtomicInteger()).incrementAndGet();
            var start = started.get(agentName);
            if (start != null) {
                start.countDown();
            }
            var block = blocked.get(agentName);
            if (block != null) {
                try {
                    block.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (agentName.equals(failing)) {
                return AgentResult.failure(agentName, skill, "boom", Duration.ZERO);
            }
            return new AgentResult(agentName, skill, prefix + agentName + ":" + n, Map.of("n", n),
                    Duration.ZERO, true);
        }

        @Override
        public void stream(String agentName, String skill, Map<String, Object> args,
                           Consumer<String> onToken, Runnable onComplete) {
            calls.add(agentName + ":stream");
            onComplete.run();
        }

        @Override
        public boolean isAvailable() {
            return true;
        }
    }

    private static AgentFleet fleetOf(Agents agents, String... names) {
        var proxies = new LinkedHashMap<String, AgentProxy>();
        for (var name : names) {
            proxies.put(name, new DefaultAgentProxy(name, "1.0.0", 1, true, agents));
        }
        return new JournalingAgentFleet(new DefaultAgentFleet(proxies), new InMemoryCoordinationJournal(), "ceo");
    }

    /** A turn's session carrying {@code context}, recording what it emits. */
    private static StreamingSession sessionOf(DurableRunContext context, List<AiEvent> emitted) {
        var session = mock(StreamingSession.class);
        when(session.injectables()).thenReturn(Map.of(DurableRunContext.class, context));
        when(session.sessionId()).thenReturn("s-" + context.owner());
        org.mockito.Mockito.doAnswer(inv -> emitted.add(inv.getArgument(0)))
                .when(session).emit(org.mockito.ArgumentMatchers.any());
        return session;
    }

    /** The first drive's scope, holding the run's lease as the spine's {@code beginDrive} leaves it. */
    private DurableRunContext firstDrive(String user) {
        journal.claimLease(RUN, "node-a", Duration.ofMinutes(5));
        return new DurableRunContext(RUN, journal, false, "node-a", user, null, null, Duration.ofMinutes(5));
    }

    /** The node that drove the run died: its lease went with it, another node replays the run. */
    private DurableRunContext resume(String user) {
        journal.releaseLease(RUN, "node-a");
        assertTrue(journal.claimLease(RUN, "node-b", Duration.ofMinutes(5)), "node-b takes the run over");
        return new DurableRunContext(RUN, journal, true, "node-b", user, null, null, Duration.ofMinutes(5));
    }

    private List<EffectRecord> agentSteps(EffectStatus status) {
        return journal.fold(RUN).stream()
                .filter(r -> r.kind() == EffectKind.AGENT_CALL && r.status() == status)
                .toList();
    }

    private static void awaitThat(BooleanSupplier condition, String what) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    private static List<String> replayed(List<AiEvent> emitted) {
        var out = new ArrayList<String>();
        for (var event : emitted) {
            if (event instanceof AiEvent.AgentStep step && "replayed".equals(step.stepName())) {
                out.add(String.valueOf(step.data().get("agent")));
            }
        }
        return out;
    }

    @Test
    void aFanOutThatCrashedAfterTwoBranchesCommittedDispatchesOnlyTheThirdOnResume() throws Exception {
        var first = new Agents();
        var cStarted = new CountDownLatch(1);
        var cHeld = new CountDownLatch(1);
        toRelease.add(cHeld);
        first.started.put("c", cStarted);
        first.blocked.put("c", cHeld);
        var turn = fleetOf(first, "a", "b", "c").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        Thread.startVirtualThread(() -> turn.parallel(
                turn.call("a", "s", Map.of("q", 1)),
                turn.call("b", "s", Map.of("q", 2)),
                turn.call("c", "s", Map.of("q", 3))));
        assertTrue(cStarted.await(10, TimeUnit.SECONDS), "c was dispatched");
        awaitThat(() -> agentSteps(EffectStatus.COMMITTED).size() == 2, "a and b committed while c runs");
        // The process dies here: c never ends on this node.

        var again = new Agents();
        var emitted = new CopyOnWriteArrayList<AiEvent>();
        var resumed = fleetOf(again, "a", "b", "c").forTurn(sessionOf(resume("alice"), emitted));
        var results = resumed.parallel(
                resumed.call("a", "s", Map.of("q", 1)),
                resumed.call("b", "s", Map.of("q", 2)),
                resumed.call("c", "s", Map.of("q", 3)));

        assertEquals(List.of("c"), again.calls, "only the call that never committed is dispatched");
        assertEquals("a:1", results.get("a").text());
        assertEquals("b:1", results.get("b").text());
        assertEquals("c:1", results.get("c").text());
        assertTrue(results.values().stream().allMatch(AgentResult::success));
        assertEquals(List.of("a", "b"), replayed(emitted), "each replayed step is reported");
        awaitThat(() -> agentSteps(EffectStatus.COMMITTED).size() == 3, "c is committed on resume");
    }

    @Test
    void aFanOutBranchAndAnAsyncCallAreRecordedBeforeTheirCallerSeesThem() throws Exception {
        // A journal slow to commit: a caller that saw a result before its step
        // was recorded would find nothing committed yet.
        var slow = mock(EffectJournal.class, org.mockito.AdditionalAnswers.delegatesTo(journal));
        org.mockito.Mockito.doAnswer(inv -> {
            Thread.sleep(200);
            journal.commit(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
            return null;
        }).when(slow).commit(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
        journal.claimLease(RUN, "node-a", Duration.ofMinutes(5));
        var context = new DurableRunContext(RUN, slow, false, "node-a", "alice", null, null, Duration.ofMinutes(5));
        var turn = fleetOf(new Agents(), "a", "b", "c").forTurn(sessionOf(context, new ArrayList<>()));

        var results = turn.parallel(turn.call("a", "s", Map.of()), turn.call("b", "s", Map.of()));
        assertTrue(results.values().stream().allMatch(AgentResult::success));
        assertEquals(2, agentSteps(EffectStatus.COMMITTED).size(), "both branches are committed when the gather returns");

        assertTrue(turn.agent("c").callAsync("s", Map.of()).get(10, TimeUnit.SECONDS).success());
        assertEquals(3, agentSteps(EffectStatus.COMMITTED).size(), "the async call is committed when its result is seen");
    }

    @Test
    void aFleetReportsTheAgentCallsAndPlanStepsItsDurableTurnsRecord() {
        // What the application's startup log lists for an endpoint whose @Prompt receives the fleet.
        assertEquals(java.util.Set.of(EffectKind.AGENT_CALL, EffectKind.PLAN_STEP),
                fleetOf(new Agents(), "a").durableSteps());
    }

    @Test
    void aReplayedCallKeepsItsResultAndMetadataAndIsReportedAsReplayed() {
        var first = new Agents();
        var turn = fleetOf(first, "a").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        var recorded = turn.agent("a").call("s", Map.of("q", "x"));

        var again = new Agents();
        var emitted = new CopyOnWriteArrayList<AiEvent>();
        var resumed = fleetOf(again, "a").forTurn(sessionOf(resume("alice"), emitted));
        var replayedResult = resumed.agent("a").call("s", Map.of("q", "x"));

        assertTrue(again.calls.isEmpty(), "the committed call is not made again: " + again.calls);
        assertEquals(recorded.text(), replayedResult.text());
        assertEquals(recorded.agentName(), replayedResult.agentName());
        assertEquals(recorded.skillId(), replayedResult.skillId());
        assertEquals(1, ((Number) replayedResult.metadata().get("n")).intValue());
        assertTrue(replayedResult.success());
        assertEquals(List.of("a"), replayed(emitted));
    }

    @Test
    void callAsyncIsAStepAResumeReplays() throws Exception {
        var first = new Agents();
        var turn = fleetOf(first, "a").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        var recorded = turn.agent("a").callAsync("s", Map.of("q", "x")).get(10, TimeUnit.SECONDS);
        assertTrue(recorded.success());
        awaitThat(() -> agentSteps(EffectStatus.COMMITTED).size() == 1, "the async call is committed");

        var again = new Agents();
        var emitted = new CopyOnWriteArrayList<AiEvent>();
        var resumed = fleetOf(again, "a").forTurn(sessionOf(resume("alice"), emitted));
        var replayedResult = resumed.agent("a").callAsync("s", Map.of("q", "x")).get(10, TimeUnit.SECONDS);

        assertTrue(again.calls.isEmpty(), "the committed async call is not made again: " + again.calls);
        assertEquals(recorded.text(), replayedResult.text());
        assertEquals(List.of("a"), replayed(emitted));
    }

    @Test
    void callWithHandleIsAStepAResumeReplays() throws Exception {
        var first = new Agents();
        var turn = fleetOf(first, "a").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        var recorded = ((AgentExecution.Running) turn.agent("a").callWithHandle("s", Map.of("q", "x")))
                .join(Duration.ofSeconds(10));
        assertTrue(recorded.success());
        awaitThat(() -> agentSteps(EffectStatus.COMMITTED).size() == 1, "the handled call is committed");

        var again = new Agents();
        var resumed = fleetOf(again, "a").forTurn(sessionOf(resume("alice"), new ArrayList<>()));
        var execution = resumed.agent("a").callWithHandle("s", Map.of("q", "x"));
        var replayedResult = switch (execution) {
            case AgentExecution.Done done -> done.result();
            case AgentExecution.Running running -> running.join(Duration.ofSeconds(10));
        };

        assertTrue(again.calls.isEmpty(), "the committed handled call is not made again: " + again.calls);
        assertEquals(recorded.text(), replayedResult.text());
    }

    @Test
    void aHandleCancelledBeforeItsCallEndedIsNeverCommitted() throws Exception {
        var agents = new Agents();
        var started = new CountDownLatch(1);
        var held = new CountDownLatch(1);
        toRelease.add(held);
        agents.started.put("a", started);
        agents.blocked.put("a", held);
        var turn = fleetOf(agents, "a").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        var handle = (AgentExecution.Running) turn.agent("a").callWithHandle("s", Map.of());
        assertTrue(started.await(10, TimeUnit.SECONDS));

        assertTrue(handle.cancel());
        held.countDown();

        awaitThat(() -> agentSteps(EffectStatus.FAILED).size() == 1, "the cancelled step is closed as failed");
        assertTrue(agentSteps(EffectStatus.COMMITTED).isEmpty(), "a cancelled handle is never committed");
    }

    @Test
    void aFailedCallIsNotMemoizedAndRunsAgainOnResume() {
        var first = new Agents();
        first.failing = "a";
        var turn = fleetOf(first, "a").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        assertFalse(turn.agent("a").call("s", Map.of()).success());
        assertTrue(agentSteps(EffectStatus.COMMITTED).isEmpty(), "a failure is never committed");
        assertEquals(1, agentSteps(EffectStatus.FAILED).size(), "it is marked failed");

        var again = new Agents();
        var resumed = fleetOf(again, "a").forTurn(sessionOf(resume("alice"), new ArrayList<>()));
        var result = resumed.agent("a").call("s", Map.of());

        assertEquals(List.of("a"), again.calls, "the failed call is made again");
        assertTrue(result.success());
    }

    @Test
    void identicalCallsAreTwoStepsWithOrdinalsZeroAndOne() {
        var first = new Agents();
        var turn = fleetOf(first, "a").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        assertEquals("a:1", turn.agent("a").call("s", Map.of("q", "x")).text());
        assertEquals("a:2", turn.agent("a").call("s", Map.of("q", "x")).text());
        assertEquals(2, first.calls.size(), "the second identical call is dispatched too");
        var discriminator = "a\0s\0" + EffectKeys.canonicalJson(Map.of("q", "x"));
        for (int ordinal = 0; ordinal < 2; ordinal++) {
            assertTrue(journal.lookupCommitted(RUN,
                    EffectKeys.step(RUN, EffectKind.AGENT_CALL, discriminator, ordinal)).isPresent(),
                    "occurrence " + ordinal + " is committed under its own key");
        }

        var again = new Agents();
        var resumed = fleetOf(again, "a").forTurn(sessionOf(resume("alice"), new ArrayList<>()));
        assertEquals("a:1", resumed.agent("a").call("s", Map.of("q", "x")).text());
        assertEquals("a:2", resumed.agent("a").call("s", Map.of("q", "x")).text());
        assertTrue(again.calls.isEmpty(), "both occurrences replay in order");
    }

    /**
     * A delegate whose branch ignores its cancel (a runtime that does not
     * stop on interrupt): the gather supersedes it, then it ends successfully.
     */
    private static final class StubbornFleet implements AgentFleet {
        final Map<String, CompletableFuture<AgentResult>> futures = new ConcurrentHashMap<>();
        private final AgentFleet names;

        StubbornFleet(AgentFleet names) {
            this.names = names;
        }

        @Override public AgentProxy agent(String name) { return names.agent(name); }
        @Override public List<AgentProxy> agents() { return names.agents(); }
        @Override public List<AgentProxy> available() { return names.available(); }
        @Override public AgentCall call(String a, String s, Map<String, Object> args) { return new AgentCall(a, s, args); }
        @Override public Map<String, AgentResult> parallel(AgentCall... calls) { throw new UnsupportedOperationException(); }
        @Override public AgentResult pipeline(AgentCall... calls) { throw new UnsupportedOperationException(); }
        @Override public AgentResult route(AgentResult r, Consumer<RoutingSpec> s) { throw new UnsupportedOperationException(); }

        @Override
        public Map<String, AgentExecution> parallelCancellable(AgentCall... calls) {
            var out = new LinkedHashMap<String, AgentExecution>();
            for (var call : calls) {
                var future = new CompletableFuture<AgentResult>() {
                    @Override
                    public boolean cancel(boolean mayInterruptIfRunning) {
                        return false;
                    }
                };
                futures.put(call.agentName(), future);
                out.put(call.agentName(), new AgentExecution.Running(call.agentName(), call.skill(),
                        Instant.now(), future));
            }
            return out;
        }
    }

    @Test
    void aGatherLoserThatEndsAfterItWasSupersededIsNeverCommitted() throws Exception {
        var stubborn = new StubbornFleet(fleetOf(new Agents(), "fast", "slow"));
        var turn = new DurableTurnFleet(stubborn, firstDrive("alice"), null);
        var gather = Thread.startVirtualThread(() -> turn.parallel(Gather.first(),
                turn.call("fast", "s", Map.of()), turn.call("slow", "s", Map.of())));
        awaitThat(() -> stubborn.futures.size() == 2, "both branches dispatched");
        stubborn.futures.get("fast").complete(new AgentResult("fast", "s", "won", Map.of(), Duration.ZERO, true));
        assertTrue(gather.join(Duration.ofSeconds(10)), "the gather returned once the first succeeded");

        // The loser was superseded; its runtime ignored the cancel and now ends.
        stubborn.futures.get("slow").complete(new AgentResult("slow", "s", "late", Map.of(), Duration.ZERO, true));

        var slowKey = EffectKeys.step(RUN, EffectKind.AGENT_CALL, "slow\0s\0{}", 0);
        awaitThat(() -> journal.fold(RUN).stream()
                .anyMatch(r -> r.idempotencyKey().equals(slowKey) && r.status() == EffectStatus.FAILED),
                "the superseded branch is closed as failed");
        assertTrue(journal.lookupCommitted(RUN, slowKey).isEmpty(), "the superseded branch is never committed");
        assertTrue(journal.lookupCommitted(RUN,
                EffectKeys.step(RUN, EffectKind.AGENT_CALL, "fast\0s\0{}", 0)).isPresent(), "the winner is");
    }

    @Test
    void aBranchThatEndsWithoutAResultEndsTheFanOutAsAFailure() throws Exception {
        var stubborn = new StubbornFleet(fleetOf(new Agents(), "a"));
        var turn = new DurableTurnFleet(stubborn, firstDrive("alice"), null);
        var results = new java.util.concurrent.atomic.AtomicReference<Map<String, AgentResult>>();
        var fanOut = Thread.startVirtualThread(() -> results.set(turn.parallel(turn.call("a", "s", Map.of()))));
        awaitThat(() -> stubborn.futures.size() == 1, "the branch was dispatched");
        stubborn.futures.get("a").complete(null);

        assertTrue(fanOut.join(Duration.ofSeconds(10)), "the fan-out returned");
        assertFalse(results.get().get("a").success());
        assertTrue(agentSteps(EffectStatus.COMMITTED).isEmpty());
    }

    @Test
    void aCallTheGovernedFleetDeniesIsNotCommittedAndIsGatedAgainOnResume() {
        var first = new Agents();
        FleetInterceptor denyB = call -> call.agentName().equals("b")
                ? FleetInterceptor.Decision.deny("off scope") : FleetInterceptor.Decision.proceed();
        var turn = governedFleetOf(first, denyB).forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        assertTrue(turn.agent("a").call("s", Map.of()).success());
        assertFalse(turn.agent("b").call("s", Map.of()).success());
        assertEquals(List.of("a"), first.calls);
        assertEquals(1, agentSteps(EffectStatus.COMMITTED).size(), "only the admitted call is committed");

        var again = new Agents();
        var resumed = governedFleetOf(again, denyB).forTurn(sessionOf(resume("alice"), new ArrayList<>()));
        assertTrue(resumed.agent("a").call("s", Map.of()).success());
        var denied = resumed.agent("b").call("s", Map.of());

        assertTrue(again.calls.isEmpty(), "a replays, b is denied again: " + again.calls);
        assertTrue(denied.text().contains("denied"), denied.text());
    }

    /** The order a governed coordinator gets: journaling over interceptors over the default fleet. */
    private static AgentFleet governedFleetOf(Agents agents, FleetInterceptor interceptor) {
        var proxies = new LinkedHashMap<String, AgentProxy>();
        for (var name : List.of("a", "b")) {
            proxies.put(name, new DefaultAgentProxy(name, "1.0.0", 1, true, agents));
        }
        return new JournalingAgentFleet(new DefaultAgentFleet(proxies).withInterceptor(interceptor),
                new InMemoryCoordinationJournal(), "ceo");
    }

    @Test
    void aGatherOnTheDurableFleetReplaysItsCommittedBranches() throws Exception {
        var first = new Agents();
        var turn = fleetOf(first, "a", "b").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        var gathered = turn.parallel(Gather.all(), turn.call("a", "s", Map.of()), turn.call("b", "s", Map.of()));
        assertTrue(gathered.satisfied());
        // A branch's handle completes before its step is recorded (settleOnEnd), so the
        // gather can return first: the resume below replays only what is committed.
        for (var agent : List.of("a", "b")) {
            var key = EffectKeys.step(RUN, EffectKind.AGENT_CALL, agent + "\0s\0{}", 0);
            awaitThat(() -> journal.lookupCommitted(RUN, key).isPresent(), agent + " committed");
        }

        var again = new Agents();
        var resumed = fleetOf(again, "a", "b").forTurn(sessionOf(resume("alice"), new ArrayList<>()));
        var regathered = resumed.parallel(Gather.all(),
                resumed.call("a", "s", Map.of()), resumed.call("b", "s", Map.of()));

        assertTrue(regathered.satisfied());
        assertTrue(again.calls.isEmpty(), "the gather's branches replay: " + again.calls);
    }

    @Test
    void aResumedGatherDecidedByItsReplayedBranchesDispatchesNoneOfTheOthers() throws Exception {
        var first = new StubbornFleet(fleetOf(new Agents(), "fast", "slow"));
        var turn = new DurableTurnFleet(first, firstDrive("alice"), null);
        var gather = Thread.startVirtualThread(() -> turn.parallel(Gather.first(),
                turn.call("fast", "s", Map.of()), turn.call("slow", "s", Map.of())));
        awaitThat(() -> first.futures.size() == 2, "both branches dispatched");
        first.futures.get("fast").complete(new AgentResult("fast", "s", "won", Map.of(), Duration.ZERO, true));
        assertTrue(gather.join(Duration.ofSeconds(10)), "the first drive's gather returned");

        var again = new StubbornFleet(fleetOf(new Agents(), "fast", "slow"));
        var resumed = new DurableTurnFleet(again, resume("alice"), null);
        var regathered = resumed.parallel(Gather.first(),
                resumed.call("fast", "s", Map.of()), resumed.call("slow", "s", Map.of()));

        assertTrue(again.futures.isEmpty(), "no branch reaches its agent again: " + again.futures.keySet());
        assertTrue(regathered.satisfied());
        assertEquals("won", regathered.accepted().get(0).text());
        assertEquals(java.util.Set.of("slow"), regathered.superseded(), "the loser is superseded again");
        assertFalse(regathered.settled().get("slow").success());
        assertTrue(journal.lookupCommitted(RUN,
                EffectKeys.step(RUN, EffectKind.AGENT_CALL, "slow\0s\0{}", 0)).isEmpty(), "and never committed");
    }

    @Test
    void aResumedFirstWhereGatherActsOnTheVerdictThatDecidedNotToDispatch() throws Exception {
        var first = new StubbornFleet(fleetOf(new Agents(), "fast", "slow"));
        var turn = new DurableTurnFleet(first, firstDrive("alice"), null);
        var gather = Thread.startVirtualThread(() -> turn.parallel(Gather.firstWhere(AgentResult::success),
                turn.call("fast", "s", Map.of()), turn.call("slow", "s", Map.of())));
        awaitThat(() -> first.futures.size() == 2, "both branches dispatched");
        first.futures.get("fast").complete(new AgentResult("fast", "s", "won", Map.of(), Duration.ZERO, true));
        assertTrue(gather.join(Duration.ofSeconds(10)));

        var again = new StubbornFleet(fleetOf(new Agents(), "fast", "slow"));
        var resumed = new DurableTurnFleet(again, resume("alice"), null);
        // A condition with state: it passes the first result it is shown, and nothing after.
        var evaluations = new AtomicInteger();
        var regathered = new java.util.concurrent.atomic.AtomicReference<Gathered>();
        var regather = Thread.startVirtualThread(() -> regathered.set(resumed.parallel(
                Gather.firstWhere(r -> evaluations.getAndIncrement() == 0),
                resumed.call("fast", "s", Map.of()), resumed.call("slow", "s", Map.of()))));
        try {
            assertTrue(regather.join(Duration.ofSeconds(10)), "the gather ends on the verdict it was decided by");
        } finally {
            regather.interrupt();
        }
        assertTrue(again.futures.isEmpty(), again.futures.keySet()::toString);
        assertTrue(regathered.get().satisfied());
        assertEquals(1, evaluations.get(), "the condition is evaluated once for the replayed result");
    }

    @Test
    void aResumedGatherItsReplayedBranchesDoNotSatisfyDispatchesTheOthers() throws Exception {
        var first = new Agents();
        first.failing = "b";
        // b fails only once a is committed: a failed branch ends Gather.all() and supersedes the
        // branches still running, so a b that fails first would leave a uncommitted.
        var releaseB = new CountDownLatch(1);
        first.blocked.put("b", releaseB);
        var turn = fleetOf(first, "a", "b").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        var outcome = new java.util.concurrent.atomic.AtomicReference<Gathered>();
        var gather = Thread.startVirtualThread(() -> outcome.set(turn.parallel(Gather.all(),
                turn.call("a", "s", Map.of()), turn.call("b", "s", Map.of()))));
        var aKey = EffectKeys.step(RUN, EffectKind.AGENT_CALL, "a\0s\0{}", 0);
        awaitThat(() -> journal.lookupCommitted(RUN, aKey).isPresent(), "a committed");
        releaseB.countDown();
        assertTrue(gather.join(Duration.ofSeconds(10)));
        assertFalse(outcome.get().satisfied());

        var again = new Agents();
        var resumed = fleetOf(again, "a", "b").forTurn(sessionOf(resume("alice"), new ArrayList<>()));
        var regathered = resumed.parallel(Gather.all(),
                resumed.call("a", "s", Map.of()), resumed.call("b", "s", Map.of()));

        assertEquals(List.of("b"), again.calls, "a replays, the failed b runs again");
        assertTrue(regathered.satisfied());
    }

    /**
     * A defensive branch: a resume takes the run's principal from its seed, so
     * no production path builds a scope for another principal; the test builds
     * one by hand.
     */
    @Test
    void aDifferentPrincipalRunsTheCallLiveAndLeavesTheRecordAsItIs() {
        var turn = fleetOf(new Agents(), "a").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        turn.agent("a").call("s", Map.of());
        var recordedBefore = agentSteps(EffectStatus.COMMITTED);

        var again = new Agents();
        var resumed = fleetOf(again, "a").forTurn(sessionOf(resume("mallory"), new ArrayList<>()));
        resumed.agent("a").call("s", Map.of());

        assertEquals(List.of("a"), again.calls, "another principal never inherits a recorded result");
        assertEquals(recordedBefore, agentSteps(EffectStatus.COMMITTED), "the recorded step is not overwritten");
    }

    @Test
    void aTurnThatLostItsLeaseRunsLiveAndRecordsNothing() {
        assertTrue(journal.claimLease(RUN, "node-z", Duration.ofMinutes(5)));
        var agents = new Agents();
        var turn = fleetOf(agents, "a").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));

        assertTrue(turn.agent("a").call("s", Map.of()).success());

        assertEquals(List.of("a"), agents.calls);
        assertTrue(journal.fold(RUN).isEmpty(), "nothing is recorded without the lease");
    }

    @Test
    void aDriveWhoseRunAnotherNodeTookOverAndFinishedRecordsNothingMore() {
        var clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        journal = new InMemoryEffectJournal(100, 100, clock);
        var agents = new Agents();
        var turn = fleetOf(agents, "a", "b").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        assertTrue(turn.agent("a").call("s", Map.of()).success());
        assertEquals(1, agentSteps(EffectStatus.COMMITTED).size());

        // node-a's lease lapses during a long call; node-b resumes the run and finishes it.
        clock.advance(Duration.ofMinutes(6));
        assertTrue(journal.claimLease(RUN, "node-b", Duration.ofMinutes(5)));
        journal.markTerminal(RUN, EffectStatus.COMMITTED);
        journal.releaseLease(RUN, "node-b");
        journal.removeRun(RUN);

        assertTrue(turn.agent("b").call("s", Map.of()).success(), "node-a's next call still runs");
        assertEquals(List.of("a", "b"), agents.calls);
        assertTrue(journal.fold(RUN).isEmpty(), "the finished run is not recreated by node-a's step");
        assertTrue(journal.claimLease(RUN, "node-c", Duration.ofMinutes(5)), "node-a took no lease on it");
    }

    @Test
    void aDriveThatLostItsLeaseDuringACallDoesNotRecordItsEnd() throws Exception {
        var clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        journal = new InMemoryEffectJournal(100, 100, clock);
        var onA = new Agents("node-a:");
        var aStarted = new CountDownLatch(1);
        var aHeld = new CountDownLatch(1);
        toRelease.add(aHeld);
        onA.started.put("c", aStarted);
        onA.blocked.put("c", aHeld);
        var turnA = fleetOf(onA, "c").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        var callA = Thread.startVirtualThread(() -> turnA.agent("c").call("s", Map.of()));
        assertTrue(aStarted.await(10, TimeUnit.SECONDS), "node-a dispatched c");

        // node-a's lease lapses during the call; node-b takes the run over and calls c too.
        clock.advance(Duration.ofMinutes(6));
        assertTrue(journal.claimLease(RUN, "node-b", Duration.ofMinutes(5)));
        var onB = new Agents("node-b:");
        var bStarted = new CountDownLatch(1);
        var bHeld = new CountDownLatch(1);
        toRelease.add(bHeld);
        onB.started.put("c", bStarted);
        onB.blocked.put("c", bHeld);
        var contextB = new DurableRunContext(RUN, journal, true, "node-b", "alice", null, null,
                Duration.ofMinutes(5));
        var turnB = fleetOf(onB, "c").forTurn(sessionOf(contextB, new ArrayList<>()));
        var seenByB = new java.util.concurrent.atomic.AtomicReference<AgentResult>();
        var callB = Thread.startVirtualThread(() -> seenByB.set(turnB.agent("c").call("s", Map.of())));
        assertTrue(bStarted.await(10, TimeUnit.SECONDS), "node-b dispatched c");

        // node-a's call ends first: it no longer holds the run, so it records nothing.
        aHeld.countDown();
        assertTrue(callA.join(Duration.ofSeconds(10)));
        assertTrue(agentSteps(EffectStatus.COMMITTED).isEmpty(), "node-a did not commit c");

        bHeld.countDown();
        assertTrue(callB.join(Duration.ofSeconds(10)));
        var committed = agentSteps(EffectStatus.COMMITTED);
        assertEquals(1, committed.size());
        assertEquals("node-b:c:1", DurableTurnFleet.decode(committed.get(0).resultPayload()).text(),
                "the record is the result node-b's turn saw and built on");
        assertEquals("node-b:c:1", seenByB.get().text());
    }

    @Test
    void aStepThatEndsAfterItsDriveEndedIsNotRecordedAndIsNoWarning() throws Exception {
        var spine = new DurableRunSpine(journal, new DurableRunConfig(true, Duration.ofMinutes(5), false), "node-a", null, (tick, period) -> () -> { });
        // A run of its own, so a straggler of another test cannot log into this one's window.
        var run = "run-late";
        var context = spine.beginDrive(run, "alice", null).orElseThrow();
        var agents = new Agents();
        var started = new CountDownLatch(1);
        var held = new CountDownLatch(1);
        toRelease.add(held);
        agents.started.put("a", started);
        agents.blocked.put("a", held);
        var turn = fleetOf(agents, "a").forTurn(sessionOf(context, new ArrayList<>()));
        var pending = turn.agent("a").callAsync("s", Map.of());
        assertTrue(started.await(10, TimeUnit.SECONDS));

        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DurableTurnFleet.class);
        var level = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            // The body returned without waiting for the call to be recorded: its drive completes first.
            spine.completeDrive(context, true);
            held.countDown();
            assertTrue(pending.get(10, TimeUnit.SECONDS).success());
            awaitThat(() -> appender.list.stream().anyMatch(e -> e.getLevel() == Level.DEBUG
                    && e.getFormattedMessage().contains(run)
                    && e.getFormattedMessage().contains("ended after its drive ended")),
                    "the late end is noted at DEBUG");
            assertTrue(appender.list.stream().noneMatch(e -> e.getLevel().isGreaterOrEqual(Level.WARN)
                    && e.getFormattedMessage().contains(run)),
                    "a run that completed is no lost lease: " + appender.list);
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(level);
        }
        assertTrue(journal.fold(run).isEmpty(), "the finished run is not recreated");
    }

    /** A clock the test moves by hand, so lease expiry is deterministic. */
    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void aStepRenewsTheRunsLease() {
        var clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        journal = new InMemoryEffectJournal(100, 100, clock);
        var context = firstDrive("alice"); // the lease is held until minute 5
        var turn = fleetOf(new Agents(), "a").forTurn(sessionOf(context, new ArrayList<>()));
        clock.advance(Duration.ofMinutes(4));
        turn.agent("a").call("s", Map.of());

        clock.advance(Duration.ofMinutes(2)); // past the first claim, within the renewal
        assertFalse(journal.claimLease(RUN, "node-z", Duration.ofMinutes(1)), "the step extended the lease");
    }

    @Test
    void aStepTheJournalRejectsAtItsPerRunCapRunsLiveAndUnrecorded() {
        journal = new InMemoryEffectJournal(100, 1);
        var agents = new Agents();
        var turn = fleetOf(agents, "a").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        assertTrue(turn.agent("a").call("s", Map.of("q", 1)).success());
        assertTrue(turn.agent("a").call("s", Map.of("q", 2)).success(), "the rejected step still runs");

        assertEquals(List.of("a", "a"), agents.calls);
        assertEquals(1, journal.fold(RUN).size(), "only the step within the cap is recorded");
    }

    @Test
    void aCallWhoseArgumentsAreNotJsonRunsLiveAndUnrecorded() {
        // A list that contains itself has no JSON form.
        var loop = new ArrayList<Object>();
        loop.add(loop);
        Map<String, Object> args = Map.of("loop", loop);
        assertThrows(IllegalArgumentException.class, () -> EffectKeys.canonicalJson(args), "not JSON");
        var agents = new Agents();
        var turn = fleetOf(agents, "a").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));

        assertTrue(turn.agent("a").call("s", args).success());
        assertEquals(List.of("a"), agents.calls);
        assertTrue(journal.fold(RUN).isEmpty(), "a call with no key is not recorded");
    }

    @Test
    void aCommittedResultThatCannotBeReadRunsTheCallLiveAndKeepsTheRecord() {
        var canonical = EffectKeys.canonicalJson(Map.of());
        var key = EffectKeys.step(RUN, EffectKind.AGENT_CALL, "a\0s\0" + canonical, 0);
        // The digest of this very call for this principal: only the payload is wrong.
        journal.appendPending(RUN, EffectKind.AGENT_CALL, key, EffectKeys.sha256Hex("a", "s", canonical, "alice"));
        journal.commit(RUN, key, "not a recorded result");

        var again = new Agents();
        var emitted = new CopyOnWriteArrayList<AiEvent>();
        var resumed = fleetOf(again, "a").forTurn(sessionOf(resume("alice"), emitted));
        assertTrue(resumed.agent("a").call("s", Map.of()).success());

        assertEquals(List.of("a"), again.calls, "an unreadable record is not replayed");
        assertTrue(replayed(emitted).isEmpty());
        assertEquals("not a recorded result", journal.lookupCommitted(RUN, key).orElseThrow().resultPayload(),
                "the record is left as it is");
    }

    /** A delegate whose dispatch breaks: its agents throw, its fan-out throws or loses a handle. */
    private static final class BrokenFleet implements AgentFleet {
        final boolean losesAHandle;
        final List<CompletableFuture<AgentResult>> handed = new CopyOnWriteArrayList<>();

        BrokenFleet(boolean losesAHandle) {
            this.losesAHandle = losesAHandle;
        }

        @Override
        public AgentProxy agent(String name) {
            return new AgentProxy() {
                @Override public String name() { return name; }
                @Override public String version() { return "1.0.0"; }
                @Override public boolean isAvailable() { return true; }
                @Override public int weight() { return 1; }
                @Override public boolean isLocal() { return true; }

                @Override
                public AgentResult call(String skill, Map<String, Object> args) {
                    throw new IllegalStateException("transport down");
                }

                @Override
                public CompletableFuture<AgentResult> callAsync(String skill, Map<String, Object> args) {
                    throw new IllegalStateException("transport down");
                }

                @Override
                public void stream(String skill, Map<String, Object> args,
                                   Consumer<String> onToken, Runnable onComplete) {
                    throw new IllegalStateException("transport down");
                }
            };
        }

        @Override public List<AgentProxy> agents() { return List.of(); }
        @Override public List<AgentProxy> available() { return List.of(); }
        @Override public AgentCall call(String a, String s, Map<String, Object> args) { return new AgentCall(a, s, args); }
        @Override public Map<String, AgentResult> parallel(AgentCall... calls) { throw new UnsupportedOperationException(); }
        @Override public AgentResult pipeline(AgentCall... calls) { throw new UnsupportedOperationException(); }
        @Override public AgentResult route(AgentResult r, Consumer<RoutingSpec> s) { throw new UnsupportedOperationException(); }

        @Override
        public Map<String, AgentExecution> parallelCancellable(AgentCall... calls) {
            if (!losesAHandle) {
                throw new IllegalStateException("fan-out refused");
            }
            var future = new CompletableFuture<AgentResult>();
            handed.add(future);
            return Map.of(calls[0].agentName(),
                    new AgentExecution.Running(calls[0].agentName(), calls[0].skill(), Instant.now(), future));
        }
    }

    @Test
    void aCallThatThrowsIsMarkedFailedAndTheExceptionReachesTheCaller() {
        var turn = new DurableTurnFleet(new BrokenFleet(false), firstDrive("alice"), null);
        var thrown = assertThrows(IllegalStateException.class, () -> turn.agent("a").call("s", Map.of()));
        assertEquals("transport down", thrown.getMessage());
        assertEquals(1, agentSteps(EffectStatus.FAILED).size(), "the step is closed as failed");
        assertTrue(agentSteps(EffectStatus.PENDING).isEmpty());
    }

    @Test
    void aFanOutTheDelegateRefusesMarksEveryStepFailedAndThrows() {
        var turn = new DurableTurnFleet(new BrokenFleet(false), firstDrive("alice"), null);
        var thrown = assertThrows(IllegalStateException.class, () -> turn.parallelCancellable(
                turn.call("a", "s", Map.of()), turn.call("b", "s", Map.of())));
        assertEquals("fan-out refused", thrown.getMessage());
        assertEquals(2, agentSteps(EffectStatus.FAILED).size(), "both dispatched steps are closed as failed");
        assertTrue(agentSteps(EffectStatus.PENDING).isEmpty());
    }

    @Test
    void aFanOutThatLosesAHandleCancelsTheOthersMarksEveryStepFailedAndThrows() {
        var broken = new BrokenFleet(true);
        var turn = new DurableTurnFleet(broken, firstDrive("alice"), null);
        assertThrows(IllegalStateException.class, () -> turn.parallelCancellable(
                turn.call("a", "s", Map.of()), turn.call("b", "s", Map.of())));
        assertEquals(2, agentSteps(EffectStatus.FAILED).size());
        assertTrue(broken.handed.get(0).isCancelled(), "the handle it did return is cancelled");
    }

    @Test
    void theDurableLayerStaysOutermost() {
        var session = sessionOf(firstDrive("alice"), new ArrayList<>());
        var turn = fleetOf(new Agents(), "a").forTurn(session);
        assertInstanceOf(DurableTurnFleet.class, turn);
        assertInstanceOf(JournalingAgentFleet.class, ((DurableTurnFleet) turn).delegate());
        assertInstanceOf(DurableTurnFleet.class, turn.withInterceptor(call -> FleetInterceptor.Decision.proceed()));
        var inner = ((DurableTurnFleet) turn).delegate();
        for (var view : List.of(turn.withActivityListener(activity -> { }), turn.withParentRun("parent-1"),
                turn.withCancellation(() -> false))) {
            assertInstanceOf(DurableTurnFleet.class, view);
            assertFalse(((DurableTurnFleet) view).delegate() == inner,
                    "the view is the delegate's view, wrapped again, not this fleet unchanged");
        }
        assertSame(turn, turn.forTurn(session), "a turn's fleet is not wrapped twice");
        assertInstanceOf(DurableAgentProxy.class, turn.agent("a"));
        assertNotNull(turn.journal());
    }

    @Test
    void aSessionWithoutADurableScopeGetsTheFleetUnchanged() {
        var session = mock(StreamingSession.class);
        when(session.injectables()).thenReturn(Map.of());
        var turn = fleetOf(new Agents(), "a").forTurn(session);
        assertFalse(turn instanceof DurableTurnFleet);
    }

    @Test
    void pipelineAndRouteStepsReplay() {
        var first = new Agents();
        var turn = fleetOf(first, "a", "b").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        var piped = turn.pipeline(turn.call("a", "s", Map.of()), turn.call("b", "s", Map.of()));
        var routed = turn.route(piped, r -> r.when(AgentResult::success, new AgentCall("a", "t", Map.of())));

        var again = new Agents();
        var resumed = fleetOf(again, "a", "b").forTurn(sessionOf(resume("alice"), new ArrayList<>()));
        var repiped = resumed.pipeline(resumed.call("a", "s", Map.of()), resumed.call("b", "s", Map.of()));
        var rerouted = resumed.route(repiped, r -> r.when(AgentResult::success, new AgentCall("a", "t", Map.of())));

        assertTrue(again.calls.isEmpty(), again.calls::toString);
        assertEquals(piped.text(), repiped.text());
        assertEquals(routed.text(), rerouted.text());
    }

    @Test
    void streamStaysLive() {
        var turn = fleetOf(new Agents(), "a").forTurn(sessionOf(firstDrive("alice"), new ArrayList<>()));
        turn.agent("a").stream("s", Map.of(), t -> { }, () -> { });
        assertTrue(journal.fold(RUN).isEmpty(), "a stream is not a recorded step");
    }

    @Test
    void theResultCodecDropsNullMetadataAndRoundTrips() {
        var metadata = new java.util.HashMap<String, Object>();
        metadata.put("k", List.of(1, "two"));
        var result = new AgentResult("a", "s", "t", metadata, Duration.ofMillis(7), true);
        var decoded = DurableTurnFleet.decode(DurableTurnFleet.encode(result));
        assertNotNull(decoded);
        assertEquals("t", decoded.text());
        assertEquals(Duration.ofMillis(7), decoded.duration());
        assertEquals(List.of(1, "two"), decoded.metadata().get("k"));
        var withNull = DurableTurnFleet.decode("{\"agentName\":\"a\",\"skillId\":\"s\",\"text\":\"t\","
                + "\"durationMs\":0,\"success\":true,\"metadata\":{\"gone\":null,\"kept\":1}}");
        assertNotNull(withNull);
        assertEquals(Map.of("kept", 1), withNull.metadata());
    }
}
