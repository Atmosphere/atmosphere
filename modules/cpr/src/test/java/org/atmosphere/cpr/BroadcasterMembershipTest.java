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
package org.atmosphere.cpr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BroadcasterMembershipTest {

    private BroadcasterMembership membership;

    @BeforeEach
    void setUp() {
        membership = new BroadcasterMembership();
    }

    @Test
    void newMembershipIsEmpty() {
        assertTrue(membership.isEmpty());
        assertEquals(0, membership.size());
    }

    @Test
    void addIncreasesSize() {
        AtmosphereResource r1 = mock(AtmosphereResource.class);
        AtmosphereResource r2 = mock(AtmosphereResource.class);

        membership.add(r1);
        assertEquals(1, membership.size());
        assertFalse(membership.isEmpty());

        membership.add(r2);
        assertEquals(2, membership.size());
    }

    @Test
    void containsReturnsTrueForAddedResource() {
        AtmosphereResource r = mock(AtmosphereResource.class);
        membership.add(r);
        assertTrue(membership.contains(r));
    }

    @Test
    void containsReturnsFalseForUnknownResource() {
        AtmosphereResource r = mock(AtmosphereResource.class);
        assertFalse(membership.contains(r));
    }

    @Test
    void removeDeletesResource() {
        AtmosphereResource r = mock(AtmosphereResource.class);
        membership.add(r);

        boolean removed = membership.remove(r);

        assertTrue(removed);
        assertFalse(membership.contains(r));
        assertEquals(0, membership.size());
    }

    @Test
    void removeReturnsFalseForAbsentResource() {
        AtmosphereResource r = mock(AtmosphereResource.class);
        assertFalse(membership.remove(r));
    }

    @Test
    void clearRemovesAllMembers() {
        membership.add(mock(AtmosphereResource.class));
        membership.add(mock(AtmosphereResource.class));
        membership.add(mock(AtmosphereResource.class));

        membership.clear();

        assertTrue(membership.isEmpty());
        assertEquals(0, membership.size());
    }

    @Test
    void pollReturnsFirstAddedResource() {
        AtmosphereResource r1 = mock(AtmosphereResource.class);
        AtmosphereResource r2 = mock(AtmosphereResource.class);
        membership.add(r1);
        membership.add(r2);

        AtmosphereResource polled = membership.poll();

        assertSame(r1, polled);
        assertEquals(1, membership.size());
    }

    @Test
    void pollReturnsNullWhenEmpty() {
        assertNull(membership.poll());
    }

    @Test
    void iteratorTraversesAllMembers() {
        AtmosphereResource r1 = mock(AtmosphereResource.class);
        AtmosphereResource r2 = mock(AtmosphereResource.class);
        membership.add(r1);
        membership.add(r2);

        Iterator<AtmosphereResource> it = membership.iterator();
        int count = 0;
        while (it.hasNext()) {
            it.next();
            count++;
        }
        assertEquals(2, count);
    }

    @Test
    void getResourcesReturnsUnmodifiableView() {
        AtmosphereResource r = mock(AtmosphereResource.class);
        membership.add(r);

        Collection<AtmosphereResource> resources = membership.getResources();

        assertEquals(1, resources.size());
        assertTrue(resources.contains(r));
    }

    @Test
    void queueReturnsUnderlyingQueue() {
        AtmosphereResource r = mock(AtmosphereResource.class);
        membership.add(r);

        assertEquals(1, membership.queue().size());
        assertTrue(membership.queue().contains(r));
    }

    private static AtmosphereResourceImpl withUuid(String uuid) {
        AtmosphereResourceImpl r = new AtmosphereResourceImpl();
        r.setUUID(uuid);
        return r;
    }

    @Test
    void equalResourcesAreCountedSeparately() {
        AtmosphereResourceImpl first = withUuid("a");
        AtmosphereResourceImpl nextPoll = withUuid("a");
        membership.add(first);
        membership.add(nextPoll);
        assertEquals(2, membership.size());

        assertTrue(membership.removeIdentity(first));
        assertTrue(membership.contains(nextPoll), "the other entry for the uuid is still a member");
        assertTrue(membership.contains(first), "membership is by uuid");
        assertEquals(1, membership.size());

        assertTrue(membership.remove(withUuid("a")));
        assertFalse(membership.contains(first));
        assertTrue(membership.isEmpty());
        assertEquals(0, membership.size());
    }

    @Test
    void removeIdentityIgnoresAnEqualInstance() {
        AtmosphereResourceImpl member = withUuid("b");
        membership.add(member);
        assertFalse(membership.removeIdentity(withUuid("b")));
        assertTrue(membership.contains(member));
        assertEquals(1, membership.size());
    }

    @Test
    void pollAndClearKeepTheIndexInStep() {
        AtmosphereResourceImpl a = withUuid("c");
        AtmosphereResourceImpl b = withUuid("d");
        membership.add(a);
        membership.add(b);
        assertSame(a, membership.poll());
        assertFalse(membership.contains(a));
        assertTrue(membership.contains(b));
        membership.clear();
        assertFalse(membership.contains(b));
        assertEquals(0, membership.size());
        assertFalse(membership.remove(b));
    }

    @Test
    void concurrentRemovalsOfOneMemberCountItOnce() throws Exception {
        // A failed write removes a member by identity while its disconnect removes it by uuid.
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 20_000; i++) {
                AtmosphereResourceImpl member = withUuid("racing");
                membership.add(member);
                var start = new CyclicBarrier(2);
                var byIdentity = pool.submit(() -> {
                    start.await();
                    return membership.removeIdentity(member);
                });
                var byUuid = pool.submit(() -> {
                    start.await();
                    return membership.remove(member);
                });
                assertTrue(byIdentity.get() ^ byUuid.get(), "exactly one removal succeeds, round " + i);
            }
        }
        membership.add(withUuid("left"));
        assertEquals(1, membership.size());
    }

    @Test
    void writesToTheQueueItselfKeepTheIndexInStep() {
        // DefaultBroadcaster hands the queue to its subclasses as a protected field.
        var queue = membership.queue();
        AtmosphereResourceImpl a = withUuid("a");
        AtmosphereResourceImpl b = withUuid("b");
        AtmosphereResourceImpl c = withUuid("c");
        AtmosphereResourceImpl d = withUuid("d");
        AtmosphereResourceImpl e = withUuid("e");
        assertTrue(queue.add(a));
        assertTrue(queue.addAll(List.of(b, c, d, e)));
        assertEquals(5, membership.size());
        assertTrue(membership.contains(c));

        assertTrue(queue.remove(b));
        assertTrue(queue.removeIf(r -> r == c));
        assertSame(a, queue.poll());
        assertTrue(queue.removeAll(List.of(e)));
        assertEquals(1, membership.size());
        assertFalse(membership.contains(b));
        assertFalse(membership.contains(c));
        assertFalse(membership.contains(e));

        var it = queue.iterator();
        assertSame(d, it.next());
        it.remove();
        assertFalse(membership.contains(d));
        assertEquals(0, membership.size());

        queue.add(a);
        assertTrue(membership.remove(a), "a member added through the queue can be removed");
        queue.add(b);
        queue.clear();
        assertFalse(membership.contains(b));
        assertEquals(0, membership.size());
    }
}
