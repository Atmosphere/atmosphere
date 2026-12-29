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
package org.atmosphere.admin;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * In-memory ring buffer that records control plane write operations for
 * audit purposes. Follows the same pattern as
 * {@code InMemoryCoordinationJournal}.
 *
 * <p>Refusals without a principal (those of callers nobody authenticated) are
 * kept in a ring of their own, a twentieth of the size: any client can produce
 * them, and they evict only each other, never the record of an action. A
 * refusal is an unsuccessful entry whose action carries the {@code .denied}
 * suffix the admin gives it, alone or followed by its reason
 * ({@code broadcast.denied}, {@code broadcast.denied.flag}). Every other entry,
 * that of an action an anonymous caller was let through to included, has the
 * full bound. {@link #entries()} returns both, in the order they were
 * recorded.</p>
 *
 * @since 4.0
 */
public final class ControlAuditLog {

    /** Refusals without a principal get one slot for this many of the others. */
    private static final int ENTRIES_PER_ANONYMOUS_REFUSAL = 20;

    private final ReentrantLock lock = new ReentrantLock();
    private final ArrayDeque<Recorded> actions = new ArrayDeque<>();
    private final ArrayDeque<Recorded> anonymousRefusals = new ArrayDeque<>();
    private final int maxEntries;
    private final int maxAnonymousRefusals;
    private long recorded;

    /** An entry with its place in the order of recording, which its timestamp may share with others. */
    private record Recorded(long sequence, AuditEntry entry) {
    }

    /**
     * A single audit log entry recording a control plane action.
     *
     * @param timestamp when the action was executed
     * @param principal who executed the action, or "anonymous"
     * @param action    the action name (e.g. "broadcast", "disconnect")
     * @param target    the target identifier (e.g. broadcaster ID, resource UUID)
     * @param success   whether the action succeeded
     * @param message   optional result message
     */
    public record AuditEntry(Instant timestamp, String principal, String action,
                             String target, boolean success, String message) {
    }

    /**
     * @param maxEntries how many entries are kept, refusals without a
     *                   principal aside; a twentieth as many (at least one) of
     *                   those are kept besides
     */
    public ControlAuditLog(int maxEntries) {
        this.maxEntries = Math.max(0, maxEntries);
        this.maxAnonymousRefusals = maxEntries <= 0
                ? 0 : Math.max(1, maxEntries / ENTRIES_PER_ANONYMOUS_REFUSAL);
    }

    /**
     * Record a control action.
     */
    public void record(String principal, String action, String target,
                       boolean success, String message) {
        var isAnonymousRefusal = (principal == null || principal.isBlank())
                && !success && isRefusal(action);
        var ring = isAnonymousRefusal ? anonymousRefusals : actions;
        var bound = isAnonymousRefusal ? maxAnonymousRefusals : maxEntries;
        lock.lock();
        try {
            ring.addLast(new Recorded(recorded++, new AuditEntry(
                    Instant.now(),
                    principal != null ? principal : "anonymous",
                    action,
                    target,
                    success,
                    message)));
            if (ring.size() > bound) {
                ring.pollFirst();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Whether {@code action} names a refusal: {@code <action>.denied} or {@code <action>.denied.<reason>}. */
    private static boolean isRefusal(String action) {
        return action != null && (action.endsWith(".denied") || action.contains(".denied."));
    }

    /**
     * Return all audit entries, most recent last.
     */
    public List<AuditEntry> entries() {
        lock.lock();
        try {
            return Stream.concat(actions.stream(), anonymousRefusals.stream())
                    .sorted(Comparator.comparingLong(Recorded::sequence))
                    .map(Recorded::entry)
                    .toList();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Return the most recent {@code limit} entries.
     */
    public List<AuditEntry> entries(int limit) {
        var all = entries();
        if (all.size() <= limit) {
            return all;
        }
        return all.subList(all.size() - limit, all.size());
    }
}
