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

import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.ai.resume.DurableRunResumer;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.PromptRedriver;
import org.atmosphere.ai.resume.RunRegistries;
import org.atmosphere.ai.resume.RunSeeds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Two resumes of one run on one node: the lease is re-entrant for its owner,
 * so a second resume passes {@code beginResume} while the first re-runs the
 * body. The second used to take the body re-driver's refusal for a plain
 * decline: it re-drove the runtime from the recorded request alongside the
 * live body, or gave back the lease the live body's drive held. It now runs
 * nothing and leaves the drive to the run that holds it.
 */
class ConcurrentBodyRedriveTest {

    private EffectJournal journal;
    private DurableEndpointHarness crashedNode;
    private DurableEndpointHarness takingOver;

    @BeforeEach
    void setUp() {
        CrashOnceEndpoint.reset();
        journal = mock(EffectJournal.class, AdditionalAnswers.delegatesTo(new InMemoryEffectJournal()));
        crashedNode = new DurableEndpointHarness(journal, "node-a", Duration.ofMillis(1), false);
        takingOver = new DurableEndpointHarness(journal, "node-b", Duration.ofMinutes(5));
    }

    @AfterEach
    void tearDown() {
        CrashOnceEndpoint.release();
        takingOver.close();
        crashedNode.close();
    }

    @Test
    void aSecondResumeWhileTheBodyRunsAgainNeitherRunsNorReleasesIt() throws Exception {
        secondResumeWhileTheBodyRuns(false, false);
    }

    @Test
    void aSecondResumeOfARunWithARuntimeRequestDoesNotReDriveTheRuntimeAlongsideTheBody() throws Exception {
        secondResumeWhileTheBodyRuns(true, false);
    }

    /** An admin re-drive has no connection: it must not take the live run for a decline either. */
    @Test
    void anAdminResumeWhileTheBodyRunsAgainNeitherRunsNorReleasesIt() throws Exception {
        secondResumeWhileTheBodyRuns(false, true);
    }

    @Test
    void anAdminResumeOfARunWithARuntimeRequestDoesNotReDriveTheRuntimeAlongsideTheBody() throws Exception {
        secondResumeWhileTheBodyRuns(true, true);
    }

    @Test
    void aResumeOfARunThatAlreadyEndedHereGivesBackOnlyItsLease() throws Exception {
        var runId = PromptBodyRedriveTest.crashRun(crashedNode, journal);
        var runtime = new DurableEndpointHarness.StubRuntime();
        var redriver = deploy(runtime);
        var resumer = DurableRuns.of(takingOver.config()).resumer();

        assertEquals(DurableRunResumer.Status.RESUMED, resumer.resume(runId, "alice", List.of(), null, runtime,
                new DurableEndpointHarness.SinkSession(runId), redriver, takingOver.connection("alice")));
        verify(journal, times(1)).markTerminal(runId, EffectStatus.COMMITTED);

        // The run is still registered here (replayable), its history retained.
        var status = resumer.resume(runId, "alice", List.of(), null, runtime,
                new DurableEndpointHarness.SinkSession(runId), redriver, takingOver.connection("alice"));

        assertEquals(DurableRunResumer.Status.NOT_FOUND, status);
        assertEquals(2, CrashOnceEndpoint.INVOCATIONS.size(), "the body did not run a third time");
        assertEquals(1, runtime.calls.get(), "nor did the model");
        verify(journal, times(1)).markTerminal(eq(runId), any());
        assertTrue(journal.claimLease(runId, "probe", Duration.ofMinutes(1)),
                "the lease the second resume took was given back");
    }

    private void secondResumeWhileTheBodyRuns(boolean withRuntimeRequest, boolean admin) throws Exception {
        var runId = PromptBodyRedriveTest.crashRun(crashedNode, journal);
        if (withRuntimeRequest) {
            var key = EffectKeys.runInput(runId);
            journal.appendPending(runId, EffectKind.RUN_INPUT, key, "digest");
            journal.commit(runId, key, RunSeeds.serialize(new EffectRecord.RunSeed("model",
                    List.of(ChatMessage.user("what time is it?")), "", null, "conv-1", "alice",
                    DurableEndpointHarness.PATH)));
        }
        var hold = new CountDownLatch(1);
        CrashOnceEndpoint.holdAgain = hold;
        var runtime = new DurableEndpointHarness.StubRuntime();
        var redriver = deploy(runtime);
        var resumer = DurableRuns.of(takingOver.config()).resumer();
        var first = new AtomicReference<DurableRunResumer.Status>();
        var firstConnection = takingOver.connection("alice");
        var resuming = Thread.startVirtualThread(() -> first.set(resumer.resume(runId, "alice", List.of(), null,
                runtime, new DurableEndpointHarness.SinkSession(runId), redriver, firstConnection)));
        DurableEndpointHarness.awaitThat(() -> CrashOnceEndpoint.INVOCATIONS.size() == 2,
                "the first resume invokes the body again");

        var replay = RunRegistries.of(takingOver.config()).lookupReplayable(runId).orElseThrow().replayBuffer();
        var followers = replay.subscriberCount();
        var second = takingOver.connection("alice");
        var status = admin
                ? resumer.resumeAsAdmin(runId, new DurableEndpointHarness.SinkSession(runId))
                : resumer.resume(runId, "alice", List.of(), null, runtime,
                        new DurableEndpointHarness.SinkSession(runId), redriver, second);

        assertEquals(DurableRunResumer.Status.NOT_FOUND, status, "the run is being driven here already");
        assertEquals(2, CrashOnceEndpoint.INVOCATIONS.size(), "the body is not invoked a second time");
        assertEquals(0, runtime.calls.get(), "the runtime is not re-driven alongside the body");
        verify(journal, never()).markTerminal(eq(runId), any());
        assertFalse(journal.claimLease(runId, "probe", Duration.ofMinutes(1)),
                "the live drive still holds the lease");
        assertTrue(resuming.isAlive(), "the first resume still waits for its run");
        if (!admin) {
            assertTrue(replay.subscriberCount() > followers, "the second connection follows the live run");
        }

        hold.countDown();
        assertTrue(resuming.join(Duration.ofSeconds(10)), "the first resume returns once its run ended");
        assertEquals(DurableRunResumer.Status.RESUMED, first.get());
        assertEquals(1, runtime.calls.get(), "the model was called once, by the body");
        verify(journal, times(1)).markTerminal(eq(runId), any());
        verify(journal, times(1)).markTerminal(runId, EffectStatus.COMMITTED);
        assertTrue(journal.claimLease(runId, "probe", Duration.ofMinutes(1)),
                "the drive that held the lease released it at its end");
    }

    private PromptRedriver deploy(DurableEndpointHarness.StubRuntime runtime) throws Exception {
        takingOver.deploy(CrashOnceEndpoint.class, runtime, null);
        return DurableRuns.of(takingOver.config()).endpoint(DurableEndpointHarness.PATH).orElseThrow().redriver();
    }
}
