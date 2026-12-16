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

import org.atmosphere.mcp.runtime.McpTaskManager.Owner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link McpTaskManager}'s owner-scoped methods give a caller only the tasks it
 * created, and treat anyone else's task exactly as an unknown id.
 */
class McpTaskManagerOwnerTest {

    private final McpTaskManager manager = new McpTaskManager(60_000L, 1_000L);
    private final Owner alice = Owner.principal("alice");
    private final Owner bob = Owner.principal("bob");

    @AfterEach
    void tearDown() {
        manager.shutdown();
    }

    @Test
    void getAndCancelAnswerOnlyTheOwner() {
        var task = manager.create(60_000L, alice);

        assertTrue(manager.get(task.taskId(), bob).isEmpty(), "another principal does not see it");
        assertTrue(manager.get(task.taskId(), null).isEmpty(), "no owner sees nothing");
        assertTrue(manager.cancel(task.taskId(), bob, "other").isEmpty(), "another principal cannot cancel");
        assertEquals(McpTask.Status.WORKING, task.status());

        assertEquals(task, manager.get(task.taskId(), alice).orElseThrow());
        assertEquals(task, manager.cancel(task.taskId(), alice, "done").orElseThrow());
        assertEquals(McpTask.Status.CANCELLED, task.status());
        assertTrue(task.result().isDone(), "cancel settles the result");
    }

    @Test
    void releaseSettlesOnlyThatOwnersTasks() {
        var session = Owner.session("s1");
        var running = manager.create(60_000L, session);
        var done = manager.create(60_000L, session);
        done.complete(Map.of("ok", true), "done");
        var alices = manager.create(60_000L, alice);

        assertEquals(1, manager.release(session, "Session closed"), "only the running task counts as cancelled");
        assertEquals(McpTask.Status.CANCELLED, running.status());
        assertTrue(running.result().isDone());
        assertEquals(McpTask.Status.COMPLETED, done.status(), "a finished task keeps its result");
        assertTrue(manager.get(running.taskId(), session).isEmpty());
        assertTrue(manager.get(done.taskId(), session).isEmpty(), "both leave the map");
        assertEquals(McpTask.Status.WORKING, alices.status(), "another owner's task is untouched");
        assertEquals(0, manager.release(null, "x"));
    }

    @Test
    void aPrincipalAndASessionWithTheSameNameAreDifferentOwners() {
        var task = manager.create(60_000L, Owner.session("same"));
        assertTrue(manager.get(task.taskId(), Owner.principal("same")).isEmpty());
        assertEquals(task, manager.get(task.taskId(), Owner.session("same")).orElseThrow());
    }

    @Test
    void listHoldsOnlyTheCallersTasksAndPagesAmongThem() {
        var a1 = manager.create(60_000L, alice);
        var b1 = manager.create(60_000L, bob);
        var a2 = manager.create(60_000L, alice);

        var first = manager.list(alice, null, 1);
        assertEquals(1, first.tasks().size());
        assertEquals(a1, first.tasks().get(0));
        assertEquals(a1.taskId(), first.nextCursor());
        var second = manager.list(alice, first.nextCursor(), 1);
        assertEquals(a2, second.tasks().get(0), "bob's task in between is skipped");
        assertNull(second.nextCursor());

        // A foreign id as cursor is not among bob's tasks: bob gets his first page.
        var foreignCursor = manager.list(bob, a1.taskId(), 10);
        assertEquals(1, foreignCursor.tasks().size());
        assertEquals(b1, foreignCursor.tasks().get(0));
    }

    @Test
    void anonymousTasksAreNeverListedButReachedByTheirId() {
        var task = manager.create(60_000L, Owner.anonymous());
        assertEquals(0, manager.list(Owner.anonymous(), null, 100).tasks().size());
        assertEquals(0, manager.list(null, null, 100).tasks().size());
        assertEquals(task, manager.get(task.taskId(), Owner.anonymous()).orElseThrow());
        assertTrue(manager.get(task.taskId(), alice).isEmpty());
    }

    @Test
    void serverCreatedTasksAreReachedOnlyServerSide() {
        var task = manager.create(60_000L);
        assertTrue(manager.get(task.taskId(), Owner.anonymous()).isEmpty());
        assertTrue(manager.get(task.taskId(), alice).isEmpty());
        assertEquals(task, manager.get(task.taskId()).orElseThrow());
        assertEquals(1, manager.list(null, 100).tasks().size());
        assertTrue(manager.cancel(task.taskId(), "server").isPresent());
    }

    @Test
    void taskIdsAreRandomAndUnique() {
        var first = manager.create(60_000L, alice).taskId();
        var second = manager.create(60_000L, alice).taskId();
        assertNotEquals(first, second);
        // UUID version 4: 122 random bits from SecureRandom.
        assertEquals(4, UUID.fromString(first).version());
    }

    @Test
    void expiredTaskIsGoneForItsOwnerAndItsResultSettles() throws Exception {
        var task = manager.create(1L, alice);
        TimeUnit.MILLISECONDS.sleep(20);
        assertTrue(manager.get(task.taskId(), alice).isEmpty(), "expired task is gone");
        assertEquals(0, manager.size(), "and evicted");
        Map<String, Object> settled = task.result().get(1, TimeUnit.SECONDS);
        assertTrue((Boolean) settled.get("isError"), "a waiter is released with an error result");
        assertEquals(McpTask.Status.CANCELLED, task.status());
    }

    @Test
    void shutdownSettlesPendingTasks() {
        var task = manager.create(60_000L, alice);
        manager.shutdown();
        assertTrue(task.result().isDone());
        assertEquals(McpTask.Status.CANCELLED, task.status());
    }
}
