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

import org.atmosphere.ai.resume.DurableRunResumer;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * An admin re-drive has no connection, so it cannot invoke a {@code @Prompt}
 * body again: a run whose only seed is its prompt input is answered NOT_FOUND
 * and left as it was — not marked terminal, its lease given back — so its owner
 * can still resume it by reconnecting.
 */
class AdminResumeDeclinesBodyRedriveTest {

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
    void anAdminResumeOfAPromptSeedOnlyRunLeavesItResumableByItsOwner() throws Exception {
        var runId = PromptBodyRedriveTest.crashRun(crashedNode, journal);
        var runtime = new DurableEndpointHarness.StubRuntime();
        var handler = takingOver.deploy(CrashOnceEndpoint.class, runtime, null);
        var sink = new DurableEndpointHarness.SinkSession(runId);

        var status = DurableRuns.of(takingOver.config()).resumer().resumeAsAdmin(runId, sink);

        assertEquals(DurableRunResumer.Status.NOT_FOUND, status, "an admin re-drive invokes no @Prompt body");
        assertEquals(1, CrashOnceEndpoint.INVOCATIONS.size(), "the body did not run");
        assertEquals(0, runtime.calls.get(), "nor did the runtime");
        verify(journal, never()).markTerminal(eq(runId), any());
        assertTrue(journal.claimLease(runId, "probe", Duration.ofMinutes(1)), "the lease was given back");
        journal.releaseLease(runId, "probe");

        takingOver.reconnect(handler, "reconnected-3", "alice", runId);

        DurableEndpointHarness.awaitThat(() -> CrashOnceEndpoint.INVOCATIONS.size() == 2,
                "the owner's reconnect still resumes the run");
        verify(journal, timeout(10_000)).markTerminal(runId, EffectStatus.COMMITTED);
        assertEquals(1, runtime.calls.get());
    }

    /**
     * The run's endpoint is not deployed on the node the admin re-drive runs
     * on: a run with only a prompt seed is left resumable all the same, not
     * finished as failed.
     */
    @Test
    void anAdminResumeOnANodeWithoutTheEndpointLeavesAPromptSeedOnlyRunResumable() throws Exception {
        var runId = PromptBodyRedriveTest.crashRun(crashedNode, journal);
        var sink = new DurableEndpointHarness.SinkSession(runId);

        var status = DurableRuns.of(takingOver.config()).resumer().resumeAsAdmin(runId, sink);

        assertEquals(DurableRunResumer.Status.NOT_FOUND, status, "the endpoint is not registered here");
        assertEquals(1, CrashOnceEndpoint.INVOCATIONS.size(), "the body did not run");
        verify(journal, never()).markTerminal(eq(runId), any());
        assertTrue(journal.lookupCommitted(runId, EffectKeys.promptInput(runId)).isPresent(),
                "the run keeps its prompt seed");
        assertTrue(journal.claimLease(runId, "probe", Duration.ofMinutes(1)), "the lease was given back");
    }
}
