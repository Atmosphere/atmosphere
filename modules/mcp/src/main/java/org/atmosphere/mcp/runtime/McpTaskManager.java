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
package org.atmosphere.mcp.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * In-memory store + lifecycle manager for {@link McpTask} instances (MCP
 * spec 2025-11-25, experimental). Holds the active task population, evicts
 * expired tasks via a background sweep, and exposes the methods the
 * {@code tasks/*} JSON-RPC handlers need.
 *
 * <p>Every task records the {@link Owner} that created it, and the
 * owner-scoped methods ({@link #create(long, Owner)}, {@link #get(String, Owner)},
 * {@link #cancel(String, Owner, String)}, {@link #list(Owner, String, int)})
 * treat a task owned by anyone else exactly as an unknown task id, so a client
 * sees, reads, resumes and cancels only the tasks it created. The methods that
 * take no owner are server-side and owner-blind: they must never answer a
 * client.</p>
 *
 * <p>This is deliberately a single-process registry. Multi-node deployments
 * that need cross-replica task continuity should plug a distributed
 * implementation in front of this class — the wire methods only depend on
 * the small surface exposed here.</p>
 *
 * @since 4.0.43
 */
public final class McpTaskManager {

    private static final Logger logger = LoggerFactory.getLogger(McpTaskManager.class);

    /** Default task lifetime if the requestor doesn't specify {@code ttl}. */
    public static final long DEFAULT_TTL_MS = 60_000L;
    /** Hard ceiling on requested TTL — receivers MAY override per spec. */
    public static final long MAX_TTL_MS = 60 * 60 * 1000L; // 1 hour
    /** Suggested poll interval baked into responses. */
    public static final long DEFAULT_POLL_INTERVAL_MS = 1_000L;

    private final java.util.Map<String, Entry> tasks = new ConcurrentHashMap<>();
    private final ScheduledExecutorService cleaner;
    private final long maxTtlMs;
    private final Long pollIntervalMs;

    public McpTaskManager() {
        this(MAX_TTL_MS, DEFAULT_POLL_INTERVAL_MS);
    }

    public McpTaskManager(long maxTtlMs, Long pollIntervalMs) {
        this.maxTtlMs = maxTtlMs;
        this.pollIntervalMs = pollIntervalMs;
        this.cleaner = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = Thread.ofPlatform().daemon().name("mcp-task-cleaner").unstarted(r);
            return t;
        });
        // Every 30s, sweep expired tasks. Cheap on small N; for larger
        // populations swap in a min-heap by createdAt+ttl.
        this.cleaner.scheduleAtFixedRate(this::evictExpired,
                30, 30, TimeUnit.SECONDS);
    }

    /**
     * Who a task belongs to: the authenticated principal when the request
     * carries one, otherwise the initialized MCP session, otherwise nobody
     * identifiable ({@link Kind#ANONYMOUS}: the unguessable task id is then the
     * only thing that reaches the task, and such tasks are never listed).
     * {@link Kind#SERVER} marks a task created server-side through
     * {@link #create(long)}; no request resolves to it.
     *
     * @param kind what identifies the owner
     * @param id   the principal name or session id; empty for the other kinds
     */
    public record Owner(Kind kind, String id) {

        /** What identifies a task's owner. */
        public enum Kind { PRINCIPAL, SESSION, ANONYMOUS, SERVER }

        private static final Owner ANONYMOUS_OWNER = new Owner(Kind.ANONYMOUS, "");
        private static final Owner SERVER_OWNER = new Owner(Kind.SERVER, "");

        public Owner {
            java.util.Objects.requireNonNull(kind, "kind");
            java.util.Objects.requireNonNull(id, "id");
        }

        /** The owner for an authenticated principal. */
        public static Owner principal(String name) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("principal name must not be blank");
            }
            return new Owner(Kind.PRINCIPAL, name);
        }

        /** The owner for an MCP session with no authenticated principal. */
        public static Owner session(String sessionId) {
            if (sessionId == null || sessionId.isBlank()) {
                throw new IllegalArgumentException("session id must not be blank");
            }
            return new Owner(Kind.SESSION, sessionId);
        }

        /** The owner for a request that carries neither a principal nor a session. */
        public static Owner anonymous() {
            return ANONYMOUS_OWNER;
        }

        static Owner server() {
            return SERVER_OWNER;
        }
    }

    /**
     * Create a new task with the requestor's desired TTL clamped to our
     * maximum. Always starts in {@link McpTask.Status#WORKING}. The task is
     * owned by the server: no client reaches it through the owner-scoped
     * methods.
     */
    public McpTask create(long requestedTtlMs) {
        return create(requestedTtlMs, Owner.server());
    }

    /**
     * Create a new task owned by {@code owner}, with the requestor's desired
     * TTL clamped to our maximum. Always starts in {@link McpTask.Status#WORKING}.
     */
    public McpTask create(long requestedTtlMs, Owner owner) {
        java.util.Objects.requireNonNull(owner, "owner");
        long effective = requestedTtlMs <= 0
                ? DEFAULT_TTL_MS
                : Math.min(requestedTtlMs, maxTtlMs);
        var task = new McpTask(effective, pollIntervalMs);
        tasks.put(task.taskId(), new Entry(task, owner));
        logger.debug("Created MCP task {} ttl={}ms owner={}", task.taskId(), effective, owner.kind());
        return task;
    }

    /** Server-side, owner-blind lookup. Never answer a client with it. */
    public Optional<McpTask> get(String taskId) {
        return lookup(taskId, null, false);
    }

    /**
     * The task {@code taskId} when {@code caller} owns it; empty when the id
     * is unknown, expired, or owned by anyone else, so a client cannot tell a
     * task it does not own from one that does not exist. A {@code null}
     * caller owns nothing.
     */
    public Optional<McpTask> get(String taskId, Owner caller) {
        return lookup(taskId, caller, true);
    }

    private Optional<McpTask> lookup(String taskId, Owner caller, boolean scoped) {
        if (taskId == null) {
            return Optional.empty();
        }
        var entry = tasks.get(taskId);
        if (entry == null) {
            return Optional.empty();
        }
        if (scoped && !entry.owner().equals(caller)) {
            return Optional.empty();
        }
        var task = entry.task();
        if (task.isExpired() && !task.status().isTerminal()) {
            // Defensive: an expired non-terminal task is treated as gone.
            // Spec lets us delete at any time after TTL.
            expire(taskId, entry);
            return Optional.empty();
        }
        return Optional.of(task);
    }

    /** Server-side, owner-blind cancel. Never answer a client with it. */
    public Optional<McpTask> cancel(String taskId, String reason) {
        return cancel(get(taskId), reason);
    }

    /**
     * Cancel the task {@code taskId} when {@code caller} owns it. Returns
     * {@code Optional.empty()} when the id is unknown, owned by anyone else,
     * or already terminal; caller should map that to the spec's
     * {@code -32602 Invalid params} error.
     */
    public Optional<McpTask> cancel(String taskId, Owner caller, String reason) {
        return cancel(get(taskId, caller), reason);
    }

    private static Optional<McpTask> cancel(Optional<McpTask> found, String reason) {
        if (found.isEmpty()) {
            return Optional.empty();
        }
        var task = found.get();
        if (!task.cancel(reason != null ? reason : "Cancelled by request")) {
            // Already terminal, or it reached a terminal status concurrently.
            return Optional.empty();
        }
        return Optional.of(task);
    }

    /** Server-side, owner-blind listing of every task. Never answer a client with it. */
    public Page list(String afterId, int limit) {
        return page(new ArrayList<>(tasks.values()), afterId, limit);
    }

    /**
     * Listing for {@code tasks/list}: only the tasks {@code caller} owns, up to
     * {@code limit} entries starting after {@code afterId} (cursor-based).
     * Spec-mandated: cursors are opaque tokens to the requestor; we just use
     * task ids, located among the caller's own tasks only. A {@code null} or
     * {@link Owner.Kind#ANONYMOUS} caller gets an empty page: without an owner
     * to bind to, the task id is the only thing protecting a task, and listing
     * would hand it out.
     *
     * @param caller   the owner the listing is for
     * @param afterId  the cursor from the previous response, or {@code null} for the first page
     * @param limit    max items to return
     * @return list of (task, nextCursor) — nextCursor is {@code null} when no more
     */
    public Page list(Owner caller, String afterId, int limit) {
        if (caller == null || caller.kind() == Owner.Kind.ANONYMOUS) {
            return new Page(List.of(), null);
        }
        var owned = new ArrayList<Entry>();
        for (var entry : tasks.values()) {
            if (entry.owner().equals(caller)) {
                owned.add(entry);
            }
        }
        return page(owned, afterId, limit);
    }

    private static Page page(List<Entry> entries, String afterId, int limit) {
        var sorted = new ArrayList<McpTask>(entries.size());
        for (var entry : entries) {
            sorted.add(entry.task());
        }
        sorted.sort((a, b) -> a.createdAt().compareTo(b.createdAt()));
        int startIdx = 0;
        if (afterId != null) {
            for (int i = 0; i < sorted.size(); i++) {
                if (afterId.equals(sorted.get(i).taskId())) {
                    startIdx = i + 1;
                    break;
                }
            }
        }
        var page = new ArrayList<McpTask>();
        for (int i = startIdx; i < sorted.size() && page.size() < limit; i++) {
            page.add(sorted.get(i));
        }
        var endIdx = startIdx + page.size();
        String nextCursor = endIdx < sorted.size() ? sorted.get(endIdx - 1).taskId() : null;
        return new Page(List.copyOf(page), nextCursor);
    }

    /** Visible-for-testing snapshot. */
    public int size() {
        return tasks.size();
    }

    /**
     * Cancel and drop every task {@code owner} created. Called when a session
     * closes: its tasks can no longer be reached by anyone, so they are
     * settled now (anything waiting on a result is released) instead of
     * running on until their TTL.
     *
     * @return the number of tasks that were still running and got cancelled
     */
    public int release(Owner owner, String reason) {
        if (owner == null) {
            return 0;
        }
        var cancelled = 0;
        var it = tasks.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next().getValue();
            if (owner.equals(entry.owner())) {
                it.remove();
                if (!entry.task().status().isTerminal()
                        && entry.task().cancel(reason != null ? reason : "Owner closed")) {
                    cancelled++;
                }
            }
        }
        return cancelled;
    }

    public void shutdown() {
        cleaner.shutdownNow();
        // Release anything still waiting on a task's result before dropping it.
        for (var entry : tasks.values()) {
            if (!entry.task().status().isTerminal()) {
                entry.task().cancel("Task manager shut down");
            }
        }
        tasks.clear();
    }

    private void evictExpired() {
        var it = tasks.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (entry.getValue().task().isExpired()) {
                it.remove();
                settleExpired(entry.getValue().task());
                logger.debug("Evicted expired MCP task {}", entry.getKey());
            }
        }
    }

    private void expire(String taskId, Entry entry) {
        if (tasks.remove(taskId, entry)) {
            settleExpired(entry.task());
        }
    }

    /**
     * An expired task that never reached a terminal status is cancelled as it
     * is dropped, so anything waiting on its result is released.
     */
    private static void settleExpired(McpTask task) {
        if (!task.status().isTerminal()) {
            task.cancel("Task expired");
        }
    }

    /** A task and the owner that created it. */
    private record Entry(McpTask task, Owner owner) {
    }

    /**
     * Single page of {@code tasks/list} results.
     *
     * @param tasks      this page's tasks (already wire-shaped via {@link McpTask#toWire()})
     * @param nextCursor opaque cursor for the next page, or {@code null}
     */
    public record Page(List<McpTask> tasks, String nextCursor) {
        public Map<String, Object> toWire() {
            var taskList = new ArrayList<Map<String, Object>>(tasks.size());
            for (var t : tasks) {
                taskList.add(t.toWire());
            }
            var m = new java.util.LinkedHashMap<String, Object>();
            m.put("tasks", taskList);
            if (nextCursor != null) {
                m.put("nextCursor", nextCursor);
            }
            return m;
        }
    }
}
