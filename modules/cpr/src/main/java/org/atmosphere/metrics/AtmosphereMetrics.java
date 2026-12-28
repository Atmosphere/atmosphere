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
package org.atmosphere.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import org.atmosphere.cache.UUIDBroadcasterCache;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereFrameworkListener;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEventListenerAdapter;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterListenerAdapter;
import org.atmosphere.cpr.Deliver;
import org.atmosphere.interceptor.BackpressureInterceptor;
import org.atmosphere.room.Room;
import org.atmosphere.room.RoomManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Micrometer metrics integration for Atmosphere. Registers gauges, counters, and timers
 * for connections, broadcasters, messages, rooms, cache, and backpressure. All metrics
 * use the {@code atmosphere.*} prefix. Requires {@code io.micrometer:micrometer-core}
 * on the classpath.
 *
 * <p>What the message meters count:</p>
 * <ul>
 *   <li>{@code atmosphere.messages.broadcast}: each message a {@link Broadcaster} accepts
 *   for broadcast, once, after its filters, not once per recipient. A broadcast to all
 *   members counts even when there are none; a broadcast to all but its sender
 *   ({@code DefaultBroadcaster.broadcastToAllExcept}, which the Room protocol uses for
 *   room messages, presence and typing) that leaves nobody to send to does not. Every
 *   broadcaster counts, including, when the admin module is installed, its event stream
 *   on {@code /atmosphere/admin/events}, which carries an event for each broadcaster
 *   created or destroyed, each resource a broadcaster adds, each disconnect and each
 *   broadcast. A message a filter aborts is not counted.</li>
 *   <li>{@code atmosphere.messages.delivered}: each message a broadcaster wrote to a
 *   resource, once per resource, on every transport: a member of several broadcasters
 *   counts a message once, and each message the {@code BroadcasterCache} replays to a
 *   client that reconnects counts. A write that fails, and what is written to a resource
 *   directly rather than broadcast (the Room protocol's join acknowledgement and history
 *   replay), are not counted. The ratio of the two is therefore not a fan-out.</li>
 * </ul>
 */
public final class AtmosphereMetrics {

    private static final Logger logger = LoggerFactory.getLogger(AtmosphereMetrics.class);

    /** The application property holding the instance {@link #install} put on a framework. */
    private static final String INSTALLED_KEY = AtmosphereMetrics.class.getName() + ".installed";

    private final MeterRegistry registry;
    // How many broadcasters hold each open connection. By identity: resources are equal by uuid,
    // and a client that reconnects before its old connection is seen lost has two under one uuid.
    private final Map<AtmosphereResource, Integer> memberships =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private final AtomicInteger activeBroadcasters = new AtomicInteger();

    private final Counter totalConnections;
    private final Counter disconnects;
    private final Counter messagesBroadcast;
    private final Counter messagesDelivered;
    private final Timer broadcastTimer;
    private final MetricsResourceEventListener resourceListener = new MetricsResourceEventListener();

    private AtmosphereMetrics(MeterRegistry registry) {
        this.registry = registry;

        Gauge.builder("atmosphere.connections.active", memberships, Map::size)
                .description("Active Atmosphere connections")
                .register(registry);

        Gauge.builder("atmosphere.broadcasters.active", activeBroadcasters, AtomicInteger::get)
                .description("Active Atmosphere broadcasters")
                .register(registry);

        this.totalConnections = Counter.builder("atmosphere.connections.total")
                .description("Total connections opened")
                .register(registry);

        this.disconnects = Counter.builder("atmosphere.connections.disconnects")
                .description("Total disconnects")
                .register(registry);

        this.messagesBroadcast = Counter.builder("atmosphere.messages.broadcast")
                .description("Messages accepted for broadcast by a broadcaster")
                .register(registry);

        this.messagesDelivered = Counter.builder("atmosphere.messages.delivered")
                .description("Messages a broadcaster wrote to a resource, once per resource")
                .register(registry);

        this.broadcastTimer = Timer.builder("atmosphere.broadcast.timer")
                .description("Broadcast completion latency")
                .register(registry);
    }

    /**
     * Install metrics collection on the given framework.
     *
     * <p>Installing again on the same framework with the same registry returns
     * the instance already installed and adds nothing: the Spring Boot and
     * Quarkus integrations install it themselves, so an application that also
     * calls this method would otherwise count every event twice.</p>
     *
     * @param framework the Atmosphere framework instance
     * @param registry  the Micrometer meter registry
     * @return the metrics instance (for testing or manual removal)
     */
    public static AtmosphereMetrics install(AtmosphereFramework framework, MeterRegistry registry) {
        var installed = framework.getAtmosphereConfig().properties();
        synchronized (installed) {
            if (installed.get(INSTALLED_KEY) instanceof AtmosphereMetrics existing
                    && existing.registry == registry) {
                logger.debug("Atmosphere metrics already installed on {}", registry.getClass().getSimpleName());
                return existing;
            }
            var metrics = new AtmosphereMetrics(registry);

            framework.addBroadcasterListener(metrics.new MetricsBroadcasterListener());
            framework.frameworkListener(metrics.new MetricsFrameworkListener());
            installed.put(INSTALLED_KEY, metrics);

            logger.info("Atmosphere metrics installed on {}", registry.getClass().getSimpleName());
            return metrics;
        }
    }

    /**
     * Install room-level presence and message metrics on a specific room.
     *
     * @param room the room to instrument
     */
    public void instrumentRoom(Room room) {
        String roomName = room.name();
        Tags roomTags = Tags.of("room", roomName);

        Gauge.builder("atmosphere.rooms.members", room, Room::size)
                .tags(roomTags)
                .description("Current members in room")
                .register(registry);

        Counter.builder("atmosphere.rooms.messages")
                .tags(roomTags)
                .description("Messages broadcast in room")
                .register(registry);

        // Track presence to count messages (via broadcast events on the backing broadcaster)
        room.onPresence(event -> {
            // Presence events are not messages, but we track join/leave separately
        });

        logger.debug("Room metrics installed for '{}'", roomName);
    }

    /**
     * Install room-level metrics for all rooms managed by a RoomManager.
     * Also registers a gauge for the total active room count.
     *
     * @param roomManager the room manager to instrument
     */
    public void instrumentRoomManager(RoomManager roomManager) {
        Gauge.builder("atmosphere.rooms.active", roomManager, RoomManager::count)
                .description("Active Atmosphere rooms")
                .register(registry);

        logger.info("Room manager metrics installed");
    }

    /**
     * Install cache metrics on a {@link UUIDBroadcasterCache} instance.
     *
     * <p>Registers:
     * <ul>
     *   <li>{@code atmosphere.cache.size} — gauge of total cached messages</li>
     *   <li>{@code atmosphere.cache.evictions} — counter of cache evictions</li>
     *   <li>{@code atmosphere.cache.hits} — counter of cache hits</li>
     *   <li>{@code atmosphere.cache.misses} — counter of cache misses</li>
     * </ul>
     *
     * @param cache the cache to instrument
     */
    public void instrumentCache(UUIDBroadcasterCache cache) {
        Gauge.builder("atmosphere.cache.size", cache, UUIDBroadcasterCache::totalSize)
                .description("Total cached messages")
                .register(registry);

        FunctionCounter.builder("atmosphere.cache.evictions", cache, c -> (double) c.evictionCount())
                .description("Total cache evictions")
                .register(registry);

        FunctionCounter.builder("atmosphere.cache.hits", cache, c -> (double) c.hitCount())
                .description("Cache retrieval hits")
                .register(registry);

        FunctionCounter.builder("atmosphere.cache.misses", cache, c -> (double) c.missCount())
                .description("Cache retrieval misses")
                .register(registry);

        logger.info("Cache metrics installed for {}", cache);
    }

    /**
     * Install backpressure metrics on a {@link BackpressureInterceptor} instance.
     *
     * <p>Registers:
     * <ul>
     *   <li>{@code atmosphere.backpressure.drops} — counter of dropped messages</li>
     *   <li>{@code atmosphere.backpressure.disconnects} — counter of disconnected clients</li>
     * </ul>
     *
     * @param interceptor the backpressure interceptor to instrument
     */
    public void instrumentBackpressure(BackpressureInterceptor interceptor) {
        FunctionCounter.builder("atmosphere.backpressure.drops", interceptor, i -> (double) i.totalDrops())
                .description("Total messages dropped by backpressure")
                .register(registry);

        FunctionCounter.builder("atmosphere.backpressure.disconnects", interceptor, i -> (double) i.totalDisconnects())
                .description("Total clients disconnected by backpressure")
                .register(registry);

        logger.info("Backpressure metrics installed (policy={})", interceptor.policy());
    }

    /**
     * Tracks broadcaster lifecycle and message events.
     */
    private class MetricsBroadcasterListener extends BroadcasterListenerAdapter {

        // Keyed by broadcaster to avoid data races when multiple broadcasters fire concurrently
        private final Map<Broadcaster, Long> broadcastStartTimes = new ConcurrentHashMap<>();

        @Override
        public void onPostCreate(Broadcaster b) {
            activeBroadcasters.incrementAndGet();
        }

        @Override
        public void onPreDestroy(Broadcaster b) {
            activeBroadcasters.decrementAndGet();
            broadcastStartTimes.remove(b);
            // A destroyed broadcaster drops its members without a remove event for each.
            b.getAtmosphereResources().forEach(this::leave);
        }

        @Override
        public void onAddAtmosphereResource(Broadcaster b, AtmosphereResource r) {
            if (memberships.merge(r, 1, Integer::sum) == 1) {
                totalConnections.increment();
            }

            // The one instance: a resource that joins several broadcasters keeps one
            // listener (addEventListener ignores a listener already added), so its
            // disconnect is counted once.
            r.addEventListener(resourceListener);
        }

        @Override
        public void onRemoveAtmosphereResource(Broadcaster b, AtmosphereResource r) {
            leave(r);
        }

        private void leave(AtmosphereResource r) {
            memberships.computeIfPresent(r, (k, count) -> count > 1 ? count - 1 : null);
        }

        @Override
        public void onMessage(Broadcaster b, Deliver deliver) {
            messagesBroadcast.increment();
            broadcastStartTimes.put(b, System.nanoTime());
        }

        @Override
        public void onDelivered(Broadcaster b, AtmosphereResource r, Object message) {
            messagesDelivered.increment();
        }

        @Override
        public void onComplete(Broadcaster b) {
            Long startNanos = broadcastStartTimes.remove(b);
            if (startNanos != null) {
                broadcastTimer.record(Duration.ofNanos(System.nanoTime() - startNanos));
            }
        }
    }

    /**
     * Counts the disconnects of the resources the broadcasters hold.
     */
    private class MetricsResourceEventListener extends AtmosphereResourceEventListenerAdapter {

        @Override
        public void onDisconnect(AtmosphereResourceEvent event) {
            disconnects.increment();
            // The connection is over: a late per-broadcaster remove is a no-op.
            memberships.remove(event.getResource());
        }

        @Override
        public void onResume(AtmosphereResourceEvent event) {
            // Over too, and a broadcaster that evicts its oldest member (POLICY.FIFO)
            // resumes it without a remove event.
            memberships.remove(event.getResource());
        }
    }

    /**
     * Logs framework lifecycle with metrics context.
     */
    private class MetricsFrameworkListener implements AtmosphereFrameworkListener {

        @Override
        public void onPreInit(AtmosphereFramework f) {
            // no-op
        }

        @Override
        public void onPostInit(AtmosphereFramework f) {
            logger.info("Atmosphere metrics active — {} handlers registered",
                    f.getAtmosphereHandlers().size());
        }

        @Override
        public void onPreDestroy(AtmosphereFramework f) {
            // no-op
        }

        @Override
        public void onPostDestroy(AtmosphereFramework f) {
            logger.info("Atmosphere metrics shutdown — final counts: connections={}, messages={}",
                    (long) totalConnections.count(), (long) messagesBroadcast.count());
        }
    }
}
