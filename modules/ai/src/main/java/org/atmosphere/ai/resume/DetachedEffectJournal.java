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
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * An {@link EffectJournal} that runs every call of the journal it wraps on a
 * virtual thread of its own, so the call sees none of the caller's
 * thread-bound context.
 *
 * <p>A host whose connection pool enlists a connection in the transaction
 * bound to the calling thread (Quarkus' Agroal under JTA does, on every
 * statement) would otherwise make a journal write on a request thread part of
 * the application's transaction: committed or rolled back with it, and held
 * until it ends, when the journal must record an effect the moment it
 * happens, whatever the application's transaction does. On a thread of its
 * own the journal's connection is obtained and used outside any transaction,
 * and commits on its own.</p>
 *
 * <p>A caller that holds a connection enlisted in its transaction keeps it
 * while the journal's call borrows another from the same pool: such a caller
 * needs two of the pool's connections at once, and a pool sized for one per
 * request thread can starve, each caller waiting for a connection the
 * others hold. Size the pool for the journal's connection too.</p>
 *
 * <p>The caller waits for the call to finish, even when interrupted: a
 * journal write is never left running behind a caller that went on as if it
 * had not happened. The interrupt is kept, set again once the call returns.
 * What the journal throws is thrown as it was ({@code RuntimeException} or
 * {@code Error}). Closing this journal closes the wrapped one if it is
 * {@link AutoCloseable}; it is meant for a journal its creator owns.</p>
 */
public final class DetachedEffectJournal implements EffectJournal, AutoCloseable {

    private final EffectJournal journal;

    /**
     * @param journal the journal every call is run on a thread of its own for
     */
    public DetachedEffectJournal(EffectJournal journal) {
        this.journal = Objects.requireNonNull(journal, "journal");
    }

    /** The journal this one runs on threads of their own. */
    public EffectJournal journal() {
        return journal;
    }

    private static <T> T detached(Callable<T> call) {
        var task = new FutureTask<>(call);
        Thread.ofVirtual().name("atmosphere-effect-journal").start(task);
        var interrupted = false;
        try {
            while (true) {
                try {
                    return task.get();
                } catch (InterruptedException e) {
                    // The call runs on: wait for it, and keep the interrupt for the caller.
                    interrupted = true;
                } catch (ExecutionException e) {
                    throw rethrown(e.getCause());
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void detached(Runnable call) {
        detached(() -> {
            call.run();
            return null;
        });
    }

    private static RuntimeException rethrown(Throwable failure) {
        if (failure instanceof RuntimeException e) {
            return e;
        }
        if (failure instanceof Error e) {
            throw e;
        }
        // An EffectJournal method declares no checked exception.
        return new IllegalStateException("effect journal call failed", failure);
    }

    @Override
    public long appendPending(String runId, EffectKind kind, String idempotencyKey, String requestDigest) {
        return detached(() -> journal.appendPending(runId, kind, idempotencyKey, requestDigest));
    }

    @Override
    public void commit(String runId, String idempotencyKey, String resultPayload) {
        detached(() -> journal.commit(runId, idempotencyKey, resultPayload));
    }

    @Override
    public boolean supportsCommitIfPending() {
        return journal.supportsCommitIfPending();
    }

    @Override
    public boolean commitIfPending(String runId, String idempotencyKey, String resultPayload) {
        return detached(() -> journal.commitIfPending(runId, idempotencyKey, resultPayload));
    }

    @Override
    public void markFailed(String runId, String idempotencyKey, String reason) {
        detached(() -> journal.markFailed(runId, idempotencyKey, reason));
    }

    @Override
    public Optional<EffectRecord> lookupCommitted(String runId, String idempotencyKey) {
        return detached(() -> journal.lookupCommitted(runId, idempotencyKey));
    }

    @Override
    public List<EffectRecord> fold(String runId) {
        return detached(() -> journal.fold(runId));
    }

    @Override
    public boolean listsPendingSteps() {
        return journal.listsPendingSteps();
    }

    @Override
    public PendingPage pendingSteps(EffectKind kind, int limit) {
        return detached(() -> journal.pendingSteps(kind, limit));
    }

    @Override
    public PendingPage pendingSteps(EffectKind kind, int limit, PendingCursor after) {
        return detached(() -> journal.pendingSteps(kind, limit, after));
    }

    @Override
    public boolean listsCommittedSteps() {
        return journal.listsCommittedSteps();
    }

    @Override
    public PendingPage committedSteps(EffectKind kind, int limit, PendingCursor after) {
        return detached(() -> journal.committedSteps(kind, limit, after));
    }

    @Override
    public boolean claimLease(String runId, String owner, Duration ttl) {
        return detached(() -> journal.claimLease(runId, owner, ttl));
    }

    @Override
    public boolean renewLease(String runId, String owner, Duration ttl) {
        return detached(() -> journal.renewLease(runId, owner, ttl));
    }

    @Override
    public boolean renewsLeaseAtomically() {
        return journal.renewsLeaseAtomically();
    }

    @Override
    public void releaseLease(String runId, String owner) {
        detached(() -> journal.releaseLease(runId, owner));
    }

    @Override
    public boolean tracksNodes() {
        return journal.tracksNodes();
    }

    @Override
    public void announceNode(String owner, Duration ttl) {
        detached(() -> journal.announceNode(owner, ttl));
    }

    @Override
    public boolean isNodeAlive(String owner) {
        return detached(() -> journal.isNodeAlive(owner));
    }

    @Override
    public void withdrawNode(String owner) {
        detached(() -> journal.withdrawNode(owner));
    }

    @Override
    public void markTerminal(String runId, EffectStatus terminal) {
        detached(() -> journal.markTerminal(runId, terminal));
    }

    @Override
    public void removeRun(String runId) {
        detached(() -> journal.removeRun(runId));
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

    @Override
    public void close() {
        if (journal instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("closing " + journal + " failed", e);
            }
        }
    }

    @Override
    public String toString() {
        return "DetachedEffectJournal[" + journal + "]";
    }
}
