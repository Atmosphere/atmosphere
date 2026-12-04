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
package org.atmosphere.ai.invoke;

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiGuardrail;
import org.atmosphere.ai.RequestDeniedException;
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.StructuredOutputParser;
import org.atmosphere.ai.lineage.InMemoryLineageRecorder;
import org.atmosphere.ai.lineage.LineageRecorderHolder;
import org.atmosphere.ai.tool.DefaultToolRegistry;
import org.atmosphere.ai.tool.ToolDefinition;
import org.atmosphere.ai.tool.ToolExecutionHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An in-process turn is governed by the agent's pipeline and reads the same
 * way whether the caller waits ({@code call}), takes a future ({@code submit})
 * or pulls events ({@code open}).
 */
class InProcessAgentTest {

    record Ticket(String category, int priority) { }

    @AfterEach
    void resetLineage() {
        LineageRecorderHolder.reset();
    }

    @Test
    void aTurnReturnsItsTextAndUsage() {
        var agent = InProcessAgent.over("support", ScriptedRuntime.answering("Hel", "lo").pipeline());

        var outcome = agent.turn("hi").call();

        assertEquals(TurnStatus.COMPLETED, outcome.status());
        assertEquals("Hello", outcome.text());
        assertEquals(Optional.of("Hello"), outcome.entity());
        assertEquals(10, outcome.usage().orElseThrow().total());
        assertEquals("Hello", agent.ask("hi"));
    }

    @Test
    void aTypedTurnReturnsItsEntity() {
        var runtime = ScriptedRuntime.answering("{\"category\":\"billing\",", "\"priority\":2}");
        var agent = InProcessAgent.over("support", runtime.pipeline());

        var ticket = agent.ask("my invoice is wrong", Ticket.class);

        assertEquals(new Ticket("billing", 2), ticket);
    }

    @Test
    void aDeclaredTypeIsHonouredAndAnIncompatibleOneRefused() {
        var runtime = ScriptedRuntime.answering("{\"category\":\"bug\",\"priority\":1}");
        var agent = InProcessAgent.over("support", runtime.pipeline(null, List.of(), Ticket.class));

        assertEquals(new Ticket("bug", 1), agent.turn("crash").as(Ticket.class).call().entityOrThrow());
        assertEquals(new Ticket("bug", 1), agent.turn("crash").as(Record.class).call().entityOrThrow());
        assertThrows(IllegalArgumentException.class, () -> agent.turn("crash").as(Integer.class));
    }

    @Test
    void anAnswerThatDoesNotParseIsUnparsedNotEmpty() {
        var agent = InProcessAgent.over("support", ScriptedRuntime.answering("I cannot help").pipeline());

        var outcome = agent.turn("x").as(Ticket.class).call();

        assertEquals(TurnStatus.UNPARSED, outcome.status());
        assertTrue(outcome.entity().isEmpty());
        assertEquals("I cannot help", outcome.text());
        assertThrows(StructuredOutputParser.StructuredOutputException.class, outcome::entityOrThrow);
    }

    @Test
    void aGuardrailBlockIsDenied() {
        AiGuardrail blockAll = new AiGuardrail() {
            @Override
            public GuardrailResult inspectRequest(org.atmosphere.ai.AiRequest request) {
                return GuardrailResult.block("off limits");
            }
        };
        var runtime = ScriptedRuntime.answering("never");
        var agent = InProcessAgent.over("support", runtime.pipeline(null, List.of(blockAll), null));

        var outcome = agent.turn("x").call();

        assertEquals(TurnStatus.DENIED, outcome.status());
        assertThrows(RequestDeniedException.class, outcome::textOrThrow);
        assertEquals(1, runtime.started.getCount(), "a denied turn never reaches the runtime");
    }

    @Test
    void aRuntimeFailureIsFailed() {
        var agent = InProcessAgent.over("support",
                ScriptedRuntime.of((c, s) -> { throw new IllegalStateException("provider down"); }).pipeline());

        var outcome = agent.turn("x").call();

        assertEquals(TurnStatus.FAILED, outcome.status());
        assertInstanceOf(IllegalStateException.class, outcome.failure().orElseThrow());
    }

    @Test
    void closingTheCursorCancelsTheRuntimeOnce() throws Exception {
        var runtime = ScriptedRuntime.holding();
        var agent = InProcessAgent.over("support", runtime.pipeline());

        var cursor = agent.turn("x").open();
        assertTrue(runtime.started.await(10, TimeUnit.SECONDS));
        cursor.close();
        cursor.close();
        var outcome = cursor.outcome();

        assertEquals(TurnStatus.CANCELLED, outcome.status());
        assertEquals(RunCancelledException.Reason.CALLER,
                ((RunCancelledException) outcome.failure().orElseThrow()).reason());
        assertEquals(1, runtime.nativeCancels.get(), "the runtime's own cancel runs once");
        assertTrue(cursor.handle().isDone());
    }

    @Test
    void aTurnPastItsBoundTimesOutAndCancelsTheRuntime() {
        var runtime = ScriptedRuntime.holding();
        var agent = InProcessAgent.over("support", runtime.pipeline());

        var outcome = agent.turn("x").timeout(Duration.ofMillis(200)).call();

        assertEquals(TurnStatus.TIMED_OUT, outcome.status());
        assertEquals("partial", outcome.text());
        assertEquals(1, runtime.nativeCancels.get());
    }

    @Test
    void cancellingTheFutureCancelsTheTurn() throws Exception {
        var runtime = ScriptedRuntime.holding();
        var agent = InProcessAgent.over("support", runtime.pipeline());

        var future = agent.turn("x").submit();
        assertTrue(runtime.started.await(10, TimeUnit.SECONDS));
        future.cancel(true);

        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (runtime.nativeCancels.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, runtime.nativeCancels.get(), "cancel(true) must reach the runtime");
        assertThrows(CancellationException.class, future::join);
    }

    @Test
    void theThreeModesClassifyEveryEndTheSameWay() throws Exception {
        AiGuardrail blockAll = new AiGuardrail() {
            @Override
            public GuardrailResult inspectRequest(org.atmosphere.ai.AiRequest request) {
                return GuardrailResult.block("no");
            }
        };
        var fixtures = List.of(
                ScriptedRuntime.answering("ok").pipeline(),
                ScriptedRuntime.answering("ok").pipeline(null, List.of(blockAll), null),
                ScriptedRuntime.of((c, s) -> { throw new IllegalStateException("boom"); }).pipeline(),
                ScriptedRuntime.answering("not json").pipeline(null, List.of(), Ticket.class));
        for (var pipeline : fixtures) {
            var agent = InProcessAgent.over("parity", pipeline);
            var called = agent.turn("x").call();
            var submitted = agent.turn("x").submit().get(10, TimeUnit.SECONDS);
            TurnOutcome<String> opened;
            try (var cursor = agent.turn("x").open()) {
                var events = ScriptedRuntime.drain(cursor);
                assertTrue(events.getLast() instanceof AiEvent.Complete
                        || events.getLast() instanceof AiEvent.Error, "the terminal comes last: " + events);
                opened = cursor.outcome();
            }
            for (var other : List.of(submitted, opened)) {
                assertEquals(called.status(), other.status());
                assertEquals(called.text(), other.text());
                assertEquals(called.entity(), other.entity());
                assertEquals(called.failure().map(Object::getClass), other.failure().map(Object::getClass));
            }
        }
    }

    @Test
    void theCursorDeliversEventsInOrderAndTheTerminalOnce() throws Exception {
        var agent = InProcessAgent.over("support", ScriptedRuntime.answering("a", "b", "c").pipeline());

        try (var cursor = agent.turn("x").open()) {
            var events = ScriptedRuntime.drain(cursor);

            assertEquals(List.of(new AiEvent.TextDelta("a"), new AiEvent.TextDelta("b"),
                    new AiEvent.TextDelta("c")), events.subList(0, 3));
            assertInstanceOf(AiEvent.Complete.class, events.getLast());
            assertEquals(4, events.size());
            assertTrue(cursor.finished());
            assertEquals(Optional.empty(), cursor.poll(Duration.ofMillis(10)));
            assertThrows(java.util.NoSuchElementException.class, cursor::next);
        }
    }

    @Test
    void anIdleReaderNeverBlocksTheRuntimeAndTheTextSurvivesCoalescing() throws Exception {
        var sent = new StringBuilder();
        var runtime = ScriptedRuntime.of((c, s) -> {
            for (int i = 0; i < 10_000; i++) {
                var chunk = "t" + i + " ";
                sent.append(chunk);
                s.send(chunk);
            }
            s.complete();
        });
        var agent = InProcessAgent.over("support", runtime.pipeline());

        try (var cursor = agent.turn("x").open()) {
            assertTrue(cursor.handle().whenDone().isDone()
                    || waitDone(cursor), "the runtime finished with nobody reading");
            var events = ScriptedRuntime.drain(cursor);
            var text = new StringBuilder();
            for (var event : events) {
                if (event instanceof AiEvent.TextDelta delta) {
                    text.append(delta.text());
                }
            }
            assertEquals(sent.toString(), text.toString(), "merging deltas must keep the exact text");
            assertTrue(events.size() <= AiEventCursor.DEFAULT_CAPACITY + 1, "events: " + events.size());
            assertEquals(TurnStatus.COMPLETED, cursor.outcome().status());
        }
    }

    @Test
    void eventsThatDoNotFitFailTheTurnInsteadOfGrowing() throws Exception {
        var runtime = ScriptedRuntime.of((c, s) -> {
            for (int i = 0; i < AiEventCursor.DEFAULT_CAPACITY + 10; i++) {
                s.emit(new AiEvent.Progress("step " + i, null));
            }
            s.complete();
        });
        var agent = InProcessAgent.over("support", runtime.pipeline());

        try (var cursor = agent.turn("x").open()) {
            assertTrue(waitDone(cursor));
            var events = ScriptedRuntime.drain(cursor);
            var terminal = assertInstanceOf(AiEvent.Error.class, events.getLast());
            assertEquals(AiEventCursor.OVERFLOW_CODE, terminal.code());
            assertEquals(TurnStatus.FAILED, cursor.outcome().status());
        }
    }

    @Test
    void anApprovalIsAnsweredFromTheCursor() throws Exception {
        var fired = new AtomicInteger();
        var tool = ToolDefinition.builder("delete_record", "delete a record")
                .parameter("id", "record id", "string")
                .executor(args -> {
                    fired.incrementAndGet();
                    return "deleted";
                })
                .requiresApproval("Approve deletion?", 30)
                .build();
        var registry = new DefaultToolRegistry();
        registry.register(tool);
        var runtime = ScriptedRuntime.of((context, session) -> {
            for (var t : context.tools()) {
                var args = new HashMap<String, Object>();
                args.put("id", "42");
                session.send(ToolExecutionHelper.executeWithApproval(
                        t.name(), t, args, session, context.approvalStrategy()));
            }
            session.complete();
        });
        var agent = InProcessAgent.over("ops", runtime.pipeline(registry, List.of(), null));

        try (var cursor = agent.turn("delete 42").open()) {
            AiEvent event;
            do {
                event = cursor.next();
            } while (!(event instanceof AiEvent.ApprovalRequired));
            var approval = (AiEvent.ApprovalRequired) event;
            assertEquals("delete_record", approval.toolName());
            assertTrue(cursor.approve(approval.approvalId()));

            var outcome = cursor.outcome();
            assertEquals(TurnStatus.COMPLETED, outcome.status());
            assertTrue(outcome.text().contains("deleted"), outcome.text());
            assertEquals(1, fired.get());
        }
    }

    @Test
    void thePrincipalAndConversationReachLineage() throws Exception {
        var recorder = new InMemoryLineageRecorder();
        LineageRecorderHolder.install(recorder);
        var pipeline = ScriptedRuntime.answering("ok").pipeline();
        pipeline.setLineageAgentId("support");
        var agent = InProcessAgent.over("support", pipeline);

        agent.turn("x").principal("alice").conversation("ticket-7").call();

        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (recorder.size() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        var entry = recorder.recent(1).getFirst();
        assertEquals("alice", entry.userId(), "the caller's principal is the lineage subject");
        assertEquals("ticket-7", entry.conversationId());
        assertEquals("support", entry.agentId());
    }

    @Test
    void reservedMetadataIsRefused() {
        var agent = InProcessAgent.over("support", ScriptedRuntime.answering("ok").pipeline());

        for (var key : TurnSpec.RESERVED_METADATA_KEYS) {
            assertThrows(IllegalArgumentException.class, () -> agent.turn("x").metadata(key, "v"), key);
        }
        assertFalse(agent.turn("x").metadata("custom.key", "v").call().text().isEmpty());
    }

    private static boolean waitDone(AiEventCursor<?> cursor) throws Exception {
        cursor.handle().whenDone().handle((v, e) -> null).get(10, TimeUnit.SECONDS);
        return true;
    }
}
