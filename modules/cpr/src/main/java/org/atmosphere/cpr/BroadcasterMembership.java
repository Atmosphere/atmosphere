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

import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * Encapsulates the resource membership concern for a {@link DefaultBroadcaster}.
 * <p>
 * Manages the collection of {@link AtmosphereResource} instances subscribed to a broadcaster,
 * providing thread-safe add, remove, and query operations. Extracted from {@link DefaultBroadcaster}
 * to separate membership management from the message dispatch hot path.
 *
 * @author Jeanfrancois Arcand
 */
public class BroadcasterMembership {

    private final IndexedQueue resources = new IndexedQueue();

    /**
     * Add an {@link AtmosphereResource} to the membership.
     *
     * @param r the resource to add
     */
    public void add(AtmosphereResource r) {
        resources.add(r);
    }

    /**
     * Remove an {@link AtmosphereResource} from the membership.
     *
     * @param r the resource to remove
     * @return true if the resource was removed
     */
    public boolean remove(AtmosphereResource r) {
        return resources.remove(r);
    }

    /**
     * Remove every entry that is this very instance (not merely equal to it).
     *
     * @param r the resource to remove
     * @return true if at least one entry was removed
     */
    public boolean removeIdentity(AtmosphereResource r) {
        return resources.contains(r) && resources.removeIf(member -> member == r);
    }

    /**
     * Check if the membership contains the given {@link AtmosphereResource}.
     *
     * @param r the resource to check
     * @return true if the resource is a member
     */
    public boolean contains(AtmosphereResource r) {
        return resources.contains(r);
    }

    /**
     * Return true if there are no members.
     *
     * @return true if empty
     */
    public boolean isEmpty() {
        return resources.isEmpty();
    }

    /**
     * Return the number of members.
     *
     * @return the size
     */
    public int size() {
        return resources.size();
    }

    /**
     * Clear all members.
     */
    public void clear() {
        resources.clear();
    }

    /**
     * Poll the first resource (used for FIFO policy enforcement).
     *
     * @return the first resource, or null if empty
     */
    public AtmosphereResource poll() {
        return resources.poll();
    }

    /**
     * Return an iterator over the resources.
     *
     * @return an iterator
     */
    public Iterator<AtmosphereResource> iterator() {
        return resources.iterator();
    }

    /**
     * Return an unmodifiable view of the resources collection.
     *
     * @return an unmodifiable collection
     */
    public Collection<AtmosphereResource> getResources() {
        return Collections.unmodifiableCollection(resources);
    }

    /**
     * Return the underlying concurrent queue. This provides direct access for the
     * dispatch hot path and for subclasses that need to iterate over resources.
     *
     * @return the underlying queue
     */
    public ConcurrentLinkedQueue<AtmosphereResource> queue() {
        return resources;
    }

    /**
     * The members in join order, with a count per resource and the size beside them, so that
     * {@link #contains} and {@link #size} do not walk the queue as a {@link ConcurrentLinkedQueue}'s
     * do. The queue keeps the index itself because {@link DefaultBroadcaster} hands it to its
     * subclasses, which may write to it. Reads take no lock; writes take one, so that two removals
     * of the same member (a failed write and the disconnect it causes) are counted once.
     */
    private static final class IndexedQueue extends ConcurrentLinkedQueue<AtmosphereResource> {

        private final transient ReentrantLock writeLock = new ReentrantLock();
        // Keyed by uuid, which is what a resource's equals and hashCode use.
        private final transient ConcurrentHashMap<AtmosphereResource, Integer> counts = new ConcurrentHashMap<>();
        private final transient AtomicInteger size = new AtomicInteger();

        @Override
        public boolean offer(AtmosphereResource r) {
            Objects.requireNonNull(r);
            writeLock.lock();
            try {
                counts.merge(r, 1, Integer::sum);
                size.incrementAndGet();
                return super.offer(r);
            } finally {
                writeLock.unlock();
            }
        }

        @Override
        public boolean addAll(Collection<? extends AtmosphereResource> c) {
            if (c == this) {
                throw new IllegalArgumentException();
            }
            var changed = false;
            for (var r : c) {
                changed |= offer(r);
            }
            return changed;
        }

        @Override
        public AtmosphereResource poll() {
            writeLock.lock();
            try {
                var r = super.poll();
                if (r != null) {
                    forget(r);
                }
                return r;
            } finally {
                writeLock.unlock();
            }
        }

        @Override
        public boolean remove(Object o) {
            writeLock.lock();
            try {
                if (!contains(o) || !super.remove(o)) {
                    return false;
                }
                // Equal to the entry removed, so the same key.
                forget((AtmosphereResource) o);
                return true;
            } finally {
                writeLock.unlock();
            }
        }

        @Override
        public boolean removeIf(Predicate<? super AtmosphereResource> filter) {
            Objects.requireNonNull(filter);
            writeLock.lock();
            try {
                return super.removeIf(r -> {
                    var remove = filter.test(r);
                    if (remove) {
                        forget(r);
                    }
                    return remove;
                });
            } finally {
                writeLock.unlock();
            }
        }

        @Override
        public boolean removeAll(Collection<?> c) {
            Objects.requireNonNull(c);
            return removeIf(c::contains);
        }

        @Override
        public boolean retainAll(Collection<?> c) {
            Objects.requireNonNull(c);
            return removeIf(r -> !c.contains(r));
        }

        @Override
        public void clear() {
            removeIf(r -> true);
        }

        @Override
        public boolean contains(Object o) {
            return o != null && counts.containsKey(o);
        }

        @Override
        public int size() {
            return size.get();
        }

        @Override
        public Iterator<AtmosphereResource> iterator() {
            var members = super.iterator();
            return new Iterator<>() {
                private AtmosphereResource last;

                @Override
                public boolean hasNext() {
                    return members.hasNext();
                }

                @Override
                public AtmosphereResource next() {
                    last = members.next();
                    return last;
                }

                @Override
                public void remove() {
                    if (last == null) {
                        throw new IllegalStateException();
                    }
                    var removed = last;
                    last = null;
                    removeIf(r -> r == removed);
                }
            };
        }

        private void forget(AtmosphereResource r) {
            counts.computeIfPresent(r, (k, count) -> count > 1 ? count - 1 : null);
            size.decrementAndGet();
        }
    }
}
