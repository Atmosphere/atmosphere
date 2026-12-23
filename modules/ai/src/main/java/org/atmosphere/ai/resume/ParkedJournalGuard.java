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

import org.atmosphere.ai.human.HumanInputParked;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The journal a durable run's scope hands out once the run parked
 * ({@link DurableRunContext#markParked}): what it reads passes through, what
 * it would write is refused with {@link HumanInputParked}, so a body that
 * swallowed the park records nothing in a run it no longer drives. The lease
 * calls pass through: the spine gives the parked drive's lease back through
 * its own reference to the journal.
 */
final class ParkedJournalGuard implements EffectJournal {

    private final EffectJournal journal;

    ParkedJournalGuard(EffectJournal journal) {
        this.journal = Objects.requireNonNull(journal, "journal");
    }

    @Override
    public long appendPending(String runId, EffectKind kind, String idempotencyKey, String requestDigest) {
        throw HumanInputParked.signal();
    }

    @Override
    public void commit(String runId, String idempotencyKey, String resultPayload) {
        throw HumanInputParked.signal();
    }

    @Override
    public boolean supportsCommitIfPending() {
        return journal.supportsCommitIfPending();
    }

    @Override
    public boolean commitIfPending(String runId, String idempotencyKey, String resultPayload) {
        throw HumanInputParked.signal();
    }

    @Override
    public void markFailed(String runId, String idempotencyKey, String reason) {
        throw HumanInputParked.signal();
    }

    @Override
    public Optional<EffectRecord> lookupCommitted(String runId, String idempotencyKey) {
        return journal.lookupCommitted(runId, idempotencyKey);
    }

    @Override
    public List<EffectRecord> fold(String runId) {
        return journal.fold(runId);
    }

    @Override
    public boolean listsPendingSteps() {
        return journal.listsPendingSteps();
    }

    @Override
    public PendingPage pendingSteps(EffectKind kind, int limit, PendingCursor after) {
        return journal.pendingSteps(kind, limit, after);
    }

    @Override
    public boolean listsCommittedSteps() {
        return journal.listsCommittedSteps();
    }

    @Override
    public PendingPage committedSteps(EffectKind kind, int limit, PendingCursor after) {
        return journal.committedSteps(kind, limit, after);
    }

    @Override
    public boolean tracksNodes() {
        return journal.tracksNodes();
    }

    @Override
    public void announceNode(String owner, Duration ttl) {
        journal.announceNode(owner, ttl);
    }

    @Override
    public boolean isNodeAlive(String owner) {
        return journal.isNodeAlive(owner);
    }

    @Override
    public void withdrawNode(String owner) {
        journal.withdrawNode(owner);
    }

    @Override
    public boolean claimLease(String runId, String owner, Duration ttl) {
        return journal.claimLease(runId, owner, ttl);
    }

    @Override
    public boolean renewLease(String runId, String owner, Duration ttl) {
        return journal.renewLease(runId, owner, ttl);
    }

    @Override
    public boolean renewsLeaseAtomically() {
        return journal.renewsLeaseAtomically();
    }

    @Override
    public void releaseLease(String runId, String owner) {
        journal.releaseLease(runId, owner);
    }

    @Override
    public void markTerminal(String runId, EffectStatus terminal) {
        throw HumanInputParked.signal();
    }

    @Override
    public void removeRun(String runId) {
        throw HumanInputParked.signal();
    }

    @Override
    public boolean durable() {
        return journal.durable();
    }

    @Override
    public String name() {
        return journal.name();
    }

    @Override
    public int maxEffectsPerRun() {
        return journal.maxEffectsPerRun();
    }
}
