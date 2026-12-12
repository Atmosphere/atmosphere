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
package org.atmosphere.ai;

import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.ModelTurnMemo;
import org.atmosphere.ai.tool.ToolDefinition;
import org.atmosphere.ai.tool.ToolExecutionHelper;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A model turn of a durable run is recorded at the runtime dispatch, whichever
 * runtime drives it, and a resume replays a committed turn without calling the
 * runtime; each case runs on both dispatch paths, {@code AiStreamingSession}
 * ({@code @AiEndpoint}) and {@code AiPipeline} (Correctness Invariant #7).
 */
class ModelTurnMemoTest {

    private static final String RUN = "run-model-turn";
    private static final String USER = "alice";
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final String CONVERSATION = "client-1";

    /** The two dispatch paths a model turn runs on. */
    enum Mode { ENDPOINT, PIPELINE }

    private InMemoryEffectJournal journal;
    /** The conversation memory the turns write to, when a case gives them one. */
    private AiConversationMemory memory;

    @BeforeEach
    void setUp() {
        journal = new InMemoryEffectJournal();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aCommittedTurnReplaysWithoutCallingTheRuntime(Mode mode) {
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send("answer to ");
            session.send(context.message());
            session.complete();
        });
        var first = turn(mode, firstDrive(), "what time is it?", runtime, List.of());
        assertEquals("answer to what time is it?", first.text());
        assertEquals(EffectStatus.COMMITTED, status(EffectKeys.modelTurn(RUN, 0)), "the turn is committed");

        var resumed = turn(mode, resumeDrive(), "what time is it?", runtime, List.of());

        assertEquals(1, runtime.calls.get(), "the committed turn is not sent to the runtime again");
        assertEquals("answer to what time is it?", resumed.text());
        assertEquals(List.of("complete"), resumed.terminals, "the replayed turn completes as the live one did");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aTurnLargerThanItsBoundIsNotRecordedAndRunsLiveOnResume(Mode mode) {
        var big = "x".repeat(ModelTurnMemo.MAX_TURN_BYTES + 1);
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send(big);
            session.complete();
        });
        turn(mode, firstDrive(), "write a lot", runtime, List.of());
        assertEquals(EffectStatus.FAILED, status(EffectKeys.modelTurn(RUN, 0)), "it is marked failed, not committed");

        var resumed = turn(mode, resumeDrive(), "write a lot", runtime, List.of());

        assertEquals(2, runtime.calls.get(), "the turn runs live again");
        assertEquals(big.length(), resumed.text().length());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aFailedTurnIsNeverCommitted(Mode mode) {
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send("half an answer");
            session.error(new IllegalStateException("provider down"));
        });
        turn(mode, firstDrive(), "what time is it?", runtime, List.of());

        assertEquals(EffectStatus.FAILED, status(EffectKeys.modelTurn(RUN, 0)));
        turn(mode, resumeDrive(), "what time is it?", runtime, List.of());
        assertEquals(2, runtime.calls.get(), "a resume runs the failed turn again");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aTurnThatAskedForAnApprovalOrSentBinaryContentIsNotRecorded(Mode mode) {
        var approval = new ScriptedRuntime((context, session) -> {
            session.emit(new AiEvent.ApprovalRequired("a1", "delete_row", Map.of("id", 7), "ok?", 60));
            session.send("deleted");
            session.complete();
        });
        turn(mode, firstDrive(), "delete row 7", approval, List.of());
        assertEquals(EffectStatus.FAILED, status(EffectKeys.modelTurn(RUN, 0)));

        var binary = new ScriptedRuntime((context, session) -> {
            session.sendContent(new Content.Image(new byte[]{1, 2, 3}, "image/png"));
            session.complete();
        });
        var second = new DurableRunContext(RUN + "-binary", journal, false, "node-a", USER);
        journal.claimLease(second.runId(), "node-a", TTL);
        turn(mode, second, "draw", binary, List.of());
        assertEquals(EffectStatus.FAILED, status(second.runId(), EffectKeys.modelTurn(second.runId(), 0)));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aCancelledTurnIsNeverCommitted(Mode mode) {
        var runtime = mode == Mode.ENDPOINT ? cancellingEndpointRuntime() : cancellingPipelineRuntime();
        try {
            turn(mode, firstDrive(), "what time is it?", runtime, List.of());
        } finally {
            Thread.interrupted();
        }
        assertEquals(EffectStatus.FAILED, status(EffectKeys.modelTurn(RUN, 0)),
                "the cut answer is not committed although its runtime completed the session");
    }

    /**
     * A replayed turn runs none of its tool calls, but the run's tool cursor
     * moves as on the first drive: a later turn calling the same tool with the
     * same arguments is its next occurrence and runs, rather than taking the
     * replayed turn's recorded result.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aLaterTurnCallingTheSameToolAfterAReplayedTurnRunsIt(Mode mode) {
        var executions = new AtomicInteger();
        var tool = ToolDefinition.builder("get_time", "the time in a city")
                .parameter("city", "the city", "string")
                .executor(args -> "3pm #" + executions.incrementAndGet())
                .build();
        var runtime = new ScriptedRuntime((context, session) -> {
            var result = ToolExecutionHelper.executeWithApproval("get_time", tool, Map.of("city", "Montreal"),
                    session, context.approvalStrategy());
            session.send(result);
            session.complete();
        });
        turn(mode, firstDrive(), "time?", runtime, List.of());
        assertEquals(1, executions.get());

        var resume = resumeDrive();
        var replayed = turn(mode, resume, "time?", runtime, List.of());
        assertEquals("3pm #1", replayed.text());
        var later = turn(mode, resume, "time again?", runtime, List.of());

        assertEquals(2, executions.get(), "the later turn's call is a new occurrence and runs");
        assertEquals("3pm #2", later.text());
    }

    /**
     * What is recorded is the runtime's raw output; a replay writes it on the
     * turn's decorated session, so a response guardrail sees it and keeps it
     * from the client. Here the guardrail is armed only on the resume (a policy
     * added after the crash): it inspects the replayed raw text and blocks it,
     * and the client receives the guardrail's error, not the text.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aReplayedTurnPassesThroughTheGuardrails(Mode mode) {
        var secret = "the vault code is SECRET-4242 " + "and more text ".repeat(20);
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send(secret);
            session.complete();
        });
        var guardrail = new SecretGuardrail();
        var first = turn(mode, firstDrive(), "the code?", runtime, List.of(guardrail));
        assertEquals(secret, first.text(), "unarmed, the guardrail lets the live turn through");
        assertTrue(journal.lookupCommitted(RUN, EffectKeys.modelTurn(RUN, 0)).orElseThrow()
                .resultPayload().contains("SECRET-4242"), "the journal holds the raw output");

        guardrail.armed = true;
        guardrail.inspected.clear();
        var resumed = turn(mode, resumeDrive(), "the code?", runtime, List.of(guardrail));

        assertEquals(1, runtime.calls.get(), "the turn is replayed, not run");
        assertTrue(guardrail.inspected.stream().anyMatch(t -> t.contains("SECRET-4242")),
                "the guardrail inspects the replayed raw text: " + guardrail.inspected);
        assertFalse(resumed.text().contains("SECRET"), "the client never receives it: " + resumed.text());
        assertEquals(1, resumed.terminals.size());
        assertTrue(resumed.terminals.get(0).startsWith("error:"), resumed.terminals.toString());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aTurnAGuardrailBlockedIsNeverCommitted(Mode mode) {
        // The runtime completes the turn; a guardrail after the recorder ends it
        // with an error the recorder never sees.
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send("the vault code is SECRET-4242 " + "and more text ".repeat(20));
            session.complete();
        });
        var guardrail = new SecretGuardrail();
        guardrail.armed = true;
        var first = turn(mode, firstDrive(), "the code?", runtime, List.of(guardrail));
        assertTrue(first.terminals.get(0).startsWith("error:"), first.terminals.toString());

        assertEquals(EffectStatus.FAILED, status(EffectKeys.modelTurn(RUN, 0)));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aReplayedTurnReportsNoTokenUsage(Mode mode) {
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send("It is 3pm.");
            session.usage(TokenUsage.of(120, 7));
            session.complete();
        });
        var first = turn(mode, firstDrive(), "what time is it?", runtime, List.of());
        assertTrue(first.metadataKeys.contains("ai.tokens.input"), "the live turn reports its usage: "
                + first.metadataKeys);

        var resumed = turn(mode, resumeDrive(), "what time is it?", runtime, List.of());

        assertEquals(1, runtime.calls.get(), "the turn is replayed");
        assertEquals("It is 3pm.", resumed.text());
        assertTrue(resumed.metadataKeys.stream().noneMatch(k -> k.startsWith("ai.tokens.")),
                "a replay reports no usage, so nothing is charged twice: " + resumed.metadataKeys);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aTurnRecordedForAnotherMessageRunsLiveAndKeepsItsRecord(Mode mode) {
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send("answer to " + context.message());
            session.complete();
        });
        turn(mode, firstDrive(), "what time is it?", runtime, List.of());
        var recorded = journal.lookupCommitted(RUN, EffectKeys.modelTurn(RUN, 0)).orElseThrow().resultPayload();

        var resumed = turn(mode, resumeDrive(), "what day is it?", runtime, List.of());

        assertEquals(2, runtime.calls.get(), "a changed body's turn is not replayed from another one's record");
        assertEquals("answer to what day is it?", resumed.text());
        assertEquals(recorded, journal.lookupCommitted(RUN, EffectKeys.modelTurn(RUN, 0)).orElseThrow()
                .resultPayload(), "the committed record is not overwritten");
    }

    /**
     * A turn whose first drive failed keeps its record under the request it
     * was appended for: a resume sending another message runs live and does
     * not commit its answer under that record, so a later drive sending the
     * first message is not answered with it.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aFailedTurnReDrivenWithAnotherMessageIsNotCommittedUnderTheFirstRequest(Mode mode) {
        var failing = new AtomicInteger(1);
        var runtime = new ScriptedRuntime((context, session) -> {
            if (failing.getAndDecrement() > 0) {
                session.error(new IllegalStateException("provider down"));
                return;
            }
            session.send("answer to " + context.message());
            session.complete();
        });
        turn(mode, firstDrive(), "what time is it?", runtime, List.of());
        assertEquals(EffectStatus.FAILED, status(EffectKeys.modelTurn(RUN, 0)));

        var other = turn(mode, resumeDrive(), "what day is it?", runtime, List.of());
        assertEquals("answer to what day is it?", other.text());
        assertEquals(EffectStatus.FAILED, status(EffectKeys.modelTurn(RUN, 0)),
                "the answer to another message is not committed under the failed turn's record");

        var again = turn(mode, resumeDrive(), "what time is it?", runtime, List.of());
        assertEquals(3, runtime.calls.get(), "the first message is not answered from another one's record");
        assertEquals("answer to what time is it?", again.text());
    }

    /** The same for a turn a crash left pending under another request. */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aPendingTurnReDrivenWithAnotherMessageIsNotCommittedUnderTheFirstRequest(Mode mode) {
        var key = EffectKeys.modelTurn(RUN, 0);
        journal.appendPending(RUN, EffectKind.MODEL_TURN, key, EffectKeys.sha256Hex("model", "what time is it?", USER));
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send("answer to " + context.message());
            session.complete();
        });

        var other = turn(mode, resumeDrive(), "what day is it?", runtime, List.of());

        assertEquals("answer to what day is it?", other.text());
        assertEquals(EffectStatus.PENDING, status(key), "nothing is committed under the crashed turn's record");
        assertTrue(journal.lookupCommitted(RUN, key).isEmpty());
    }

    /**
     * A turn is recorded for the user's message, not for the context retrieval
     * added to it: a resume whose retrieval returns other documents replays
     * the committed turn on both paths, as the pipeline, whose retrieval runs
     * inside the runtime, always did.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aCommittedTurnReplaysWhenRetrievalReturnsOtherDocumentsOnResume(Mode mode) {
        var retrievals = new AtomicInteger();
        ContextProvider provider = (query, maxResults) -> List.of(new ContextProvider.Document(
                "indexed document v" + retrievals.incrementAndGet(), "kb", 0.9));
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send("It is 3pm.");
            session.complete();
        });
        turn(mode, firstDrive(), "what time is it?", runtime, List.of(), List.of(provider));
        assertEquals(EffectStatus.COMMITTED, status(EffectKeys.modelTurn(RUN, 0)));

        var resumed = turn(mode, resumeDrive(), "what time is it?", runtime, List.of(), List.of(provider));

        assertEquals(1, runtime.calls.get(), "the committed turn is replayed, not sent to the model again");
        assertEquals("It is 3pm.", resumed.text());
    }

    /**
     * A replay that fails is counted in the turn's error metrics as a live
     * turn failing the same way is on its path: here the client connection
     * breaks as the answer is written to it.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aReplayThatFailsIsCountedAsALiveTurnThatFails(Mode mode) {
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send("It is 3pm.");
            session.complete();
        });
        var other = new DurableRunContext(RUN + "-live", journal, false, "node-a", USER);
        journal.claimLease(other.runId(), "node-a", TTL);
        var live = new Sink(other);
        live.failSends = true;
        var liveErrors = new CopyOnWriteArrayList<String>();
        turn(mode, live, "what time is it?", runtime, List.of(), List.of(), recording(liveErrors));
        assertFalse(liveErrors.isEmpty(), "a live turn failing so is counted");

        turn(mode, firstDrive(), "what time is it?", runtime, List.of());
        var errors = new CopyOnWriteArrayList<String>();
        var sink = new Sink(resumeDrive());
        sink.failSends = true;

        turn(mode, sink, "what time is it?", runtime, List.of(), List.of(), recording(errors));

        assertEquals(2, runtime.calls.get(), "the turn is replayed, not run");
        assertEquals(liveErrors, errors);
    }

    /**
     * A turn replayed from the journal on resume does not write its exchange
     * to the conversation memory again: the first drive wrote it, and the
     * journal records that it did.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aReplayedTurnIsWrittenToTheMemoryOnce(Mode mode) {
        memory = new InMemoryConversationMemory();
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send("answer to " + context.message());
            session.complete();
        });
        turn(mode, firstDrive(), "what time is it?", runtime, List.of());
        assertEquals(List.of("what time is it?", "answer to what time is it?"), history());

        var resumed = turn(mode, resumeDrive(), "what time is it?", runtime, List.of());

        assertEquals(1, runtime.calls.get(), "the turn is replayed");
        assertEquals("answer to what time is it?", resumed.text());
        assertEquals(List.of("what time is it?", "answer to what time is it?"), history(),
                "the replayed exchange is in the memory once");
    }

    /**
     * A turn that ended in an error wrote its user message; its resume runs it
     * again live and writes only the answer, so the user message is in the
     * memory once.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aTurnThatFailedHasItsUserMessageWrittenOnceWhenItRunsAgain(Mode mode) {
        memory = new InMemoryConversationMemory();
        var failing = new AtomicInteger(1);
        var runtime = new ScriptedRuntime((context, session) -> {
            if (failing.getAndDecrement() > 0) {
                session.error(new IllegalStateException("provider down"));
                return;
            }
            session.send("answer to " + context.message());
            session.complete();
        });
        turn(mode, firstDrive(), "what time is it?", runtime, List.of());
        assertEquals(List.of("what time is it?"), history(), "the failed attempt wrote its user message");

        var resumed = turn(mode, resumeDrive(), "what time is it?", runtime, List.of());

        assertEquals(2, runtime.calls.get(), "the failed turn runs again");
        assertEquals("answer to what time is it?", resumed.text());
        assertEquals(List.of("what time is it?", "answer to what time is it?"), history(),
                "the user message is in the memory once, followed by the answer");
    }

    /**
     * A turn the journal did not record (it asked for an approval) runs again
     * live on resume; the exchange its first drive wrote is not written again,
     * so the memory keeps the first answer.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aTurnRunLiveAgainOnResumeIsWrittenToTheMemoryOnce(Mode mode) {
        memory = new InMemoryConversationMemory();
        var runtime = new ScriptedRuntime(null);
        runtime.script = (context, session) -> {
            session.emit(new AiEvent.ApprovalRequired("a1", "delete_row", Map.of("id", 7), "ok?", 60));
            session.send("deleted #" + runtime.calls.get());
            session.complete();
        };
        turn(mode, firstDrive(), "delete row 7", runtime, List.of());
        assertEquals(EffectStatus.FAILED, status(EffectKeys.modelTurn(RUN, 0)), "the turn is not recorded");

        var resumed = turn(mode, resumeDrive(), "delete row 7", runtime, List.of());

        assertEquals(2, runtime.calls.get(), "the turn runs live again");
        assertEquals("deleted #2", resumed.text());
        assertEquals(List.of("delete row 7", "deleted #1"), history(), "the exchange is in the memory once");
    }

    /**
     * Two turns of one run write their own exchanges, also when they send the
     * same message: the record is per turn, not per message.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void twoTurnsOfARunSendingTheSameMessageAreBothWrittenToTheMemory(Mode mode) {
        memory = new InMemoryConversationMemory();
        var runtime = new ScriptedRuntime(null);
        runtime.script = (context, session) -> {
            session.send("answer #" + runtime.calls.get());
            session.complete();
        };
        var drive = firstDrive();
        turn(mode, drive, "again?", runtime, List.of());
        turn(mode, drive, "again?", runtime, List.of());

        assertEquals(List.of("again?", "answer #1", "again?", "answer #2"), history());
    }

    /**
     * A drive that crashed left the memory-write records of its turn pending
     * for another exchange (its turn sent another user message): a resume
     * whose turn sends this one writes it unrecorded rather than committing it
     * under the other exchange's record, so a later drive sending the other
     * message still writes it.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aMemoryWriteLeftPendingForAnotherExchangeIsNotCommittedForThisOne(Mode mode) {
        memory = new InMemoryConversationMemory();
        var runtime = new ScriptedRuntime((context, session) -> {
            session.send("answer to " + context.message());
            session.complete();
        });
        firstDrive();
        var otherExchange = EffectKeys.sha256Hex(CONVERSATION, "what day is it?");
        journal.appendPending(RUN, EffectKind.MEMORY_WRITE, EffectKeys.memoryWrite(RUN, 0, "user"), otherExchange);
        journal.appendPending(RUN, EffectKind.MEMORY_WRITE, EffectKeys.memoryWrite(RUN, 0, "assistant"),
                otherExchange);

        turn(mode, resumeDrive(), "what time is it?", runtime, List.of());

        assertEquals(List.of("what time is it?", "answer to what time is it?"), history());
        assertEquals(EffectStatus.PENDING, memoryWriteStatus("user"), "the other exchange's record is not committed");
        assertEquals(EffectStatus.PENDING, memoryWriteStatus("assistant"));

        turn(mode, resumeDrive(), "what day is it?", runtime, List.of());

        assertEquals(List.of("what time is it?", "answer to what time is it?",
                "what day is it?", "answer to what day is it?"), history(),
                "the exchange the record was taken for is still written");
    }

    /** A journal at its per-run cap rejects the memory write's record: the exchange is still written, once. */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aMemoryWriteTheJournalRejectsIsStillWritten(Mode mode) {
        memory = new InMemoryConversationMemory();
        var faulty = new FaultyJournal(journal);
        faulty.rejectMemoryWrites.set(true);
        journal.claimLease(RUN, "node-a", TTL);

        turn(mode, new DurableRunContext(RUN, faulty, false, "node-a", USER), "what time is it?", answering(),
                List.of());

        assertEquals(List.of("what time is it?", "answer to what time is it?"), history());
        assertTrue(journal.fold(RUN).stream().noneMatch(e -> e.kind() == EffectKind.MEMORY_WRITE),
                "nothing is recorded");
    }

    /** A journal that cannot be read for the memory write's record does not lose the write. */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aMemoryWriteWhoseRecordCannotBeReadIsStillWritten(Mode mode) {
        memory = new InMemoryConversationMemory();
        var faulty = new FaultyJournal(journal);
        faulty.unreadableMemoryWrites.set(true);
        journal.claimLease(RUN, "node-a", TTL);

        turn(mode, new DurableRunContext(RUN, faulty, false, "node-a", USER), "what time is it?", answering(),
                List.of());

        assertEquals(List.of("what time is it?", "answer to what time is it?"), history());
    }

    /**
     * A drive whose lease another node took before its turn ended writes
     * nothing to the memory: the node that took the run over drives the turn
     * again and writes the exchange, once.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aDriveThatLostItsLeaseLeavesTheMemoryWriteToTheDriveHoldingIt(Mode mode) {
        memory = new InMemoryConversationMemory();
        var takenOver = new AtomicBoolean(true);
        var runtime = new ScriptedRuntime((context, session) -> {
            if (takenOver.getAndSet(false)) {
                // node-a blocked past its lease while the model answered: node-b took the run.
                journal.releaseLease(RUN, "node-a");
                journal.claimLease(RUN, "node-b", TTL);
            }
            session.send("answer to " + context.message());
            session.complete();
        });

        var lost = turn(mode, firstDrive(), "what time is it?", runtime, List.of());

        assertEquals("answer to what time is it?", lost.text(), "the client still receives the answer");
        assertEquals(List.of(), history(), "the drive that lost the run writes nothing");

        turn(mode, resumeDrive(), "what time is it?", runtime, List.of());

        assertEquals(List.of("what time is it?", "answer to what time is it?"), history(),
                "the drive holding the run writes the exchange once");
    }

    /** A memory write that throws is marked failed, and a resume writes it. */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void aMemoryWriteThatThrowsIsMarkedFailedAndWrittenOnResume(Mode mode) {
        var down = new AtomicBoolean(true);
        memory = new InMemoryConversationMemory() {
            @Override
            public void addMessage(String conversationId, ChatMessage message) {
                if (down.get()) {
                    throw new IllegalStateException("memory store down");
                }
                super.addMessage(conversationId, message);
            }
        };

        try {
            turn(mode, firstDrive(), "what time is it?", answering(), List.of());
        } catch (RuntimeException expected) {
            // The memory failure reaches the turn.
        }

        assertEquals(EffectStatus.FAILED, memoryWriteStatus("user"), "the failed write is marked failed");
        assertEquals(List.of(), history());

        down.set(false);
        turn(mode, resumeDrive(), "what time is it?", answering(), List.of());

        assertTrue(history().contains("what time is it?"), "the resume writes it: " + history());
        assertEquals(1, history().stream().filter("what time is it?"::equals).count());
    }

    private static ScriptedRuntime answering() {
        return new ScriptedRuntime((context, session) -> {
            session.send("answer to " + context.message());
            session.complete();
        });
    }

    private EffectStatus memoryWriteStatus(String part) {
        var key = EffectKeys.memoryWrite(RUN, 0, part);
        return journal.fold(RUN).stream()
                .filter(e -> e.kind() == EffectKind.MEMORY_WRITE && e.idempotencyKey().equals(key))
                .map(org.atmosphere.ai.resume.EffectRecord::status)
                .findFirst().orElseThrow(() -> new AssertionError("no memory write " + key));
    }

    private List<String> history() {
        return memory.getHistory(CONVERSATION).stream().map(org.atmosphere.ai.llm.ChatMessage::content).toList();
    }

    private static AiMetrics recording(List<String> errors) {
        return new AiMetrics() {
            @Override
            public void recordStreamingTextUsage(String model, int prompt, int completion) {
            }

            @Override
            public void recordLatency(String model, Duration firstText, Duration total) {
            }

            @Override
            public void recordCost(String model, java.math.BigDecimal cost) {
            }

            @Override
            public void recordToolCall(String model, String toolName, Duration duration, boolean success) {
            }

            @Override
            public void recordError(String model, String errorType) {
                errors.add(model + ":" + errorType);
            }
        };
    }

    // -- fixture --

    private DurableRunContext firstDrive() {
        journal.claimLease(RUN, "node-a", TTL);
        return new DurableRunContext(RUN, journal, false, "node-a", USER);
    }

    /** The crashed run taken over by another node, in replay mode. */
    private DurableRunContext resumeDrive() {
        journal.releaseLease(RUN, "node-a");
        journal.claimLease(RUN, "node-b", TTL);
        return new DurableRunContext(RUN, journal, true, "node-b", USER);
    }

    private EffectStatus status(String key) {
        return status(RUN, key);
    }

    private EffectStatus status(String runId, String key) {
        return journal.fold(runId).stream()
                .filter(e -> e.kind() == EffectKind.MODEL_TURN && e.idempotencyKey().equals(key))
                .map(org.atmosphere.ai.resume.EffectRecord::status)
                .findFirst().orElseThrow(() -> new AssertionError("no model turn " + key));
    }

    /** Runs one model turn of the run {@code context} drives, on {@code mode}'s path. */
    private Sink turn(Mode mode, DurableRunContext context, String message, AgentRuntime runtime,
                      List<AiGuardrail> guardrails) {
        return turn(mode, context, message, runtime, guardrails, List.of());
    }

    private Sink turn(Mode mode, DurableRunContext context, String message, AgentRuntime runtime,
                      List<AiGuardrail> guardrails, List<ContextProvider> providers) {
        return turn(mode, new Sink(context), message, runtime, guardrails, providers, AiMetrics.NOOP);
    }

    private Sink turn(Mode mode, Sink sink, String message, AgentRuntime runtime,
                      List<AiGuardrail> guardrails, List<ContextProvider> providers, AiMetrics metrics) {
        if (mode == Mode.ENDPOINT) {
            var resource = mock(AtmosphereResource.class);
            // With a memory, every drive is the same conversation, as a resume's is.
            when(resource.uuid()).thenReturn(memory != null ? CONVERSATION
                    : "connection-" + System.identityHashCode(sink));
            when(resource.getRequest()).thenReturn(mock(AtmosphereRequest.class));
            var session = new AiStreamingSession(sink, runtime, "sys", "model", List.of(), resource, memory,
                    null, guardrails, providers, metrics, null);
            session.putInjectable(DurableRunContext.class, sink.context);
            if (runtime instanceof ScriptedRuntime scripted) {
                scripted.endpointSession.set(session);
            }
            session.stream(message);
        } else {
            var pipeline = new AiPipeline(runtime, "sys", "model", memory, null, guardrails, providers,
                    metrics);
            try {
                pipeline.execute(CONVERSATION, message, sink);
            } catch (RuntimeException expected) {
                // The pipeline rethrows what failed its turn, after ending the session.
            }
        }
        return sink;
    }

    private static ScriptedRuntime cancellingEndpointRuntime() {
        var runtime = new ScriptedRuntime(null);
        runtime.script = (context, session) -> {
            session.send("It is 3");
            // An operator cancels the turn while its model call runs; the
            // runtime then completes the session, as runtime bridges do.
            runtime.endpointSession.get().cancelInflight(RunCancelledException.Reason.OPERATOR);
            session.complete();
        };
        return runtime;
    }

    private static AgentRuntime cancellingPipelineRuntime() {
        return new ScriptedRuntime(null) {
            @Override
            public ExecutionHandle executeWithHandle(AgentExecutionContext context, StreamingSession session) {
                calls.incrementAndGet();
                session.send("It is 3");
                // The caller cancels: its thread is interrupted while the call is
                // in flight, and the call completes the session as it unwinds.
                Thread.currentThread().interrupt();
                return new ExecutionHandle.Settable(session::complete);
            }
        };
    }

    /** A journal whose memory-write records cannot be read, or are rejected, on demand. */
    static final class FaultyJournal implements EffectJournal {
        final AtomicBoolean rejectMemoryWrites = new AtomicBoolean();
        final AtomicBoolean unreadableMemoryWrites = new AtomicBoolean();
        private final EffectJournal delegate;

        FaultyJournal(EffectJournal delegate) {
            this.delegate = delegate;
        }

        @Override
        public long appendPending(String runId, EffectKind kind, String idempotencyKey, String requestDigest) {
            if (kind == EffectKind.MEMORY_WRITE && rejectMemoryWrites.get()) {
                throw new RejectedExecutionException("Effect cap exceeded for run " + runId);
            }
            return delegate.appendPending(runId, kind, idempotencyKey, requestDigest);
        }

        @Override
        public void commit(String runId, String idempotencyKey, String resultPayload) {
            delegate.commit(runId, idempotencyKey, resultPayload);
        }

        @Override
        public void markFailed(String runId, String idempotencyKey, String reason) {
            delegate.markFailed(runId, idempotencyKey, reason);
        }

        @Override
        public Optional<EffectRecord> lookupCommitted(String runId, String idempotencyKey) {
            if (unreadableMemoryWrites.get() && (idempotencyKey.equals(EffectKeys.memoryWrite(runId, 0, "user"))
                    || idempotencyKey.equals(EffectKeys.memoryWrite(runId, 0, "assistant")))) {
                throw new IllegalStateException("journal unreadable");
            }
            return delegate.lookupCommitted(runId, idempotencyKey);
        }

        @Override
        public List<EffectRecord> fold(String runId) {
            return delegate.fold(runId);
        }

        @Override
        public boolean claimLease(String runId, String owner, Duration ttl) {
            return delegate.claimLease(runId, owner, ttl);
        }

        @Override
        public boolean renewLease(String runId, String owner, Duration ttl) {
            return delegate.renewLease(runId, owner, ttl);
        }

        @Override
        public void releaseLease(String runId, String owner) {
            delegate.releaseLease(runId, owner);
        }

        @Override
        public void markTerminal(String runId, EffectStatus terminal) {
            delegate.markTerminal(runId, terminal);
        }

        @Override
        public void removeRun(String runId) {
            delegate.removeRun(runId);
        }

        @Override
        public boolean durable() {
            return delegate.durable();
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public int maxEffectsPerRun() {
            return delegate.maxEffectsPerRun();
        }
    }

    /** A runtime other than BuiltIn running a script, counting its calls. */
    static class ScriptedRuntime implements AgentRuntime {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<AiStreamingSession> endpointSession = new AtomicReference<>();
        volatile BiConsumer<AgentExecutionContext, StreamingSession> script;

        ScriptedRuntime(BiConsumer<AgentExecutionContext, StreamingSession> script) {
            this.script = script;
        }

        @Override
        public String name() {
            return "scripted";
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public void configure(AiConfig.LlmSettings settings) {
        }

        @Override
        public java.util.Set<AiCapability> capabilities() {
            return java.util.Set.of(AiCapability.TEXT_STREAMING);
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            calls.incrementAndGet();
            script.accept(context, session);
        }
    }

    /** A response guardrail blocking text with a secret once armed; records what it inspects. */
    static final class SecretGuardrail implements AiGuardrail {
        final List<String> inspected = new CopyOnWriteArrayList<>();
        volatile boolean armed;

        @Override
        public GuardrailResult inspectResponse(AiRequest originatingRequest, String accumulatedResponse) {
            inspected.add(accumulatedResponse);
            return armed && accumulatedResponse.contains("SECRET")
                    ? GuardrailResult.block("a secret") : GuardrailResult.pass();
        }
    }

    /** The client's session: what it was sent, and the run's durable scope it carries. */
    static final class Sink implements StreamingSession {
        private final DurableRunContext context;
        private final StringBuffer text = new StringBuffer();
        final List<String> terminals = new CopyOnWriteArrayList<>();
        final List<String> metadataKeys = new CopyOnWriteArrayList<>();
        private volatile boolean errored;
        volatile boolean failSends;

        Sink(DurableRunContext context) {
            this.context = context;
        }

        String text() {
            return text.toString();
        }

        @Override
        public Map<Class<?>, Object> injectables() {
            return Map.of(DurableRunContext.class, context);
        }

        @Override
        public Optional<String> runId() {
            return Optional.of(context.runId());
        }

        @Override
        public String sessionId() {
            return "sink-" + System.identityHashCode(this);
        }

        @Override
        public void send(String chunk) {
            if (failSends) {
                throw new IllegalStateException("the client connection broke");
            }
            text.append(chunk);
        }

        @Override
        public void sendMetadata(String key, Object value) {
            metadataKeys.add(key);
        }

        @Override
        public void progress(String message) {
        }

        @Override
        public void complete() {
            terminals.add("complete");
        }

        @Override
        public void complete(String summary) {
            terminals.add("complete");
        }

        @Override
        public void error(Throwable t) {
            errored = true;
            terminals.add("error:" + t.getMessage());
        }

        @Override
        public boolean isClosed() {
            return !terminals.isEmpty();
        }

        @Override
        public boolean hasErrored() {
            return errored;
        }
    }
}
