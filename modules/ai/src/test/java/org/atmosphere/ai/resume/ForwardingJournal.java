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

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * An {@link EffectJournal} that forwards the abstract methods to another one
 * and keeps every default: a journal written before conditional commits and
 * pending-step listing existed.
 */
class ForwardingJournal implements EffectJournal {

    private final EffectJournal delegate;

    ForwardingJournal(EffectJournal delegate) {
        this.delegate = delegate;
    }

    @Override
    public long appendPending(String runId, EffectKind kind, String idempotencyKey, String requestDigest) {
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
        return "forwarding";
    }

    @Override
    public int maxEffectsPerRun() {
        return delegate.maxEffectsPerRun();
    }
}
