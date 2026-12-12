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
package org.atmosphere.ai.resume;

import org.atmosphere.ai.llm.ChatMessage;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each recorded seed of a run is read on its own. Both were read in one try:
 * a prompt seed that could not be read made a run with a readable BuiltIn
 * request seed, resumable before the prompt seed existed, unresumable.
 */
class UnreadableSeedResumeTest {

    private static final String PATH = "/ai/chat";

    private final InMemoryEffectJournal journal = new InMemoryEffectJournal();
    private final DurableRunSpine spine = new DurableRunSpine(journal,
            new DurableRunConfig(true, Duration.ofMinutes(5), true), "node-a", null, (tick, period) -> () -> { });

    @Test
    void anUnreadablePromptSeedLeavesTheRunResumableFromItsRuntimeRequest() {
        var runId = "run-1";
        spine.beginDrive(runId, "alice", PATH).orElseThrow();
        commit(runId, EffectKind.PROMPT_INPUT, EffectKeys.promptInput(runId), "{not a prompt seed");
        commit(runId, EffectKind.RUN_INPUT, EffectKeys.runInput(runId), RunSeeds.serialize(
                new EffectRecord.RunSeed("model", List.of(ChatMessage.user("hello")), "", null, "conv-1",
                        "alice", PATH)));
        journal.releaseLease(runId, "node-a");

        var resume = assertInstanceOf(DurableRunSpine.ResumeOutcome.Resume.class,
                spine.beginResume(runId, "alice"), "the readable request seed still resumes the run");
        assertNull(resume.prompt(), "the unreadable prompt seed is left out");
        assertNotNull(resume.seed());
        assertEquals("alice", resume.seed().userId());
    }

    @Test
    void theOwnerIsStillCheckedOnTheSeedThatCouldBeRead() {
        var runId = "run-2";
        spine.beginDrive(runId, "alice", PATH).orElseThrow();
        commit(runId, EffectKind.PROMPT_INPUT, EffectKeys.promptInput(runId), "{not a prompt seed");
        commit(runId, EffectKind.RUN_INPUT, EffectKeys.runInput(runId), RunSeeds.serialize(
                new EffectRecord.RunSeed("model", List.of(ChatMessage.user("hello")), "", null, "conv-1",
                        "alice", PATH)));
        journal.releaseLease(runId, "node-a");

        assertInstanceOf(DurableRunSpine.ResumeOutcome.Refused.class, spine.beginResume(runId, "mallory"));
    }

    @Test
    void noReadableSeedResumesNothingAndGivesTheLeaseBack() {
        var runId = "run-3";
        spine.beginDrive(runId, "alice", PATH).orElseThrow();
        commit(runId, EffectKind.PROMPT_INPUT, EffectKeys.promptInput(runId), "{not a prompt seed");
        commit(runId, EffectKind.RUN_INPUT, EffectKeys.runInput(runId), "[not a run seed");
        journal.releaseLease(runId, "node-a");

        var none = assertInstanceOf(DurableRunSpine.ResumeOutcome.None.class, spine.beginResume(runId, "alice"));
        assertEquals("unreadable seed", none.reason());
        assertTrue(journal.claimLease(runId, "probe", Duration.ofMinutes(1)), "the lease was given back");
    }

    private void commit(String runId, EffectKind kind, String key, String payload) {
        journal.appendPending(runId, kind, key, "digest");
        journal.commit(runId, key, payload);
    }
}
