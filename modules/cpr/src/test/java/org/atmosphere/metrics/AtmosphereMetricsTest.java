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

import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.atmosphere.container.BlockingIOCometSupport;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.DefaultBroadcaster;
import org.atmosphere.cpr.DefaultBroadcasterFactory;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.util.ExecutorsFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class AtmosphereMetricsTest {

    private AtmosphereConfig config;
    private Broadcaster broadcaster;
    private SimpleMeterRegistry registry;

    @BeforeEach
    public void setUp() throws Exception {
        config = new AtmosphereFramework().getAtmosphereConfig();
        var factory = new DefaultBroadcasterFactory();
        factory.configure(DefaultBroadcaster.class, "NEVER", config);
        config.framework().setBroadcasterFactory(factory);

        registry = new SimpleMeterRegistry();
        AtmosphereMetrics.install(config.framework(), registry);

        // Create broadcaster AFTER metrics are installed so onPostCreate fires
        broadcaster = factory.get(DefaultBroadcaster.class, "test");
    }

    @AfterEach
    public void tearDown() throws Exception {
        broadcaster.destroy();
        config.getBroadcasterFactory().destroy();
        ExecutorsFactory.reset(config);
        registry.close();
    }

    @Test
    public void testActiveBroadcastersGauge() {
        Gauge gauge = registry.find("atmosphere.broadcasters.active").gauge();
        assertTrue(gauge != null, "broadcasters.active gauge should be registered");
        // The broadcaster created in setUp should be counted
        assertTrue(gauge.value() >= 1, "Should have at least 1 active broadcaster");
    }

    /** Quarkus installs the metrics once the endpoints have their broadcasters. */
    @Test
    public void theBroadcastersCreatedBeforeTheInstallAreCounted() {
        var late = new SimpleMeterRegistry();
        try {
            AtmosphereMetrics.install(config.framework(), late);
            var gauge = late.find("atmosphere.broadcasters.active").gauge();
            assertEquals(1.0, gauge.value(), "the one that was there");

            var second = config.getBroadcasterFactory().get(DefaultBroadcaster.class, "second");
            assertEquals(2.0, gauge.value());

            second.destroy();
            broadcaster.destroy();
            assertEquals(0.0, gauge.value(), "none is left, and not fewer than none");
        } finally {
            late.close();
        }
    }

    @Test
    public void readingTheGaugeOfADestroyedFrameworkBringsNothingBack() {
        var gauge = registry.find("atmosphere.broadcasters.active").gauge();
        config.framework().destroy();
        assertEquals(0.0, gauge.value());
    }

    @Test
    public void testConnectionCounters() throws Exception {
        var latch = new CountDownLatch(1);
        var ar = createResource(latch);
        broadcaster.addAtmosphereResource(ar);

        Gauge activeGauge = registry.find("atmosphere.connections.active").gauge();
        Counter totalCounter = registry.find("atmosphere.connections.total").counter();

        assertTrue(activeGauge != null, "connections.active gauge should be registered");
        assertTrue(totalCounter != null, "connections.total counter should be registered");
        assertEquals(1.0, activeGauge.value(), "Should have 1 active connection");
        assertEquals(1.0, totalCounter.count(), "Should have 1 total connection");
    }

    @Test
    public void testMessagesBroadcastCounter() throws Exception {
        var latch = new CountDownLatch(1);
        var ar = createResource(latch);
        broadcaster.addAtmosphereResource(ar);

        broadcaster.broadcast("hello").get();
        latch.await(5, TimeUnit.SECONDS);

        Counter counter = registry.find("atmosphere.messages.broadcast").counter();
        assertTrue(counter != null, "messages.broadcast counter should be registered");
        assertEquals(1.0, counter.count(), "Should have 1 message broadcast");
    }

    @Test
    public void testBroadcastTimer() throws Exception {
        var latch = new CountDownLatch(1);
        var ar = createResource(latch);
        broadcaster.addAtmosphereResource(ar);

        broadcaster.broadcast("hello").get();
        latch.await(5, TimeUnit.SECONDS);

        Timer timer = registry.find("atmosphere.broadcast.timer").timer();
        assertTrue(timer != null, "broadcast.timer should be registered");
        assertEquals(1L, timer.count(), "Should have 1 timer recording");
        assertTrue(timer.totalTime(TimeUnit.NANOSECONDS) > 0, "Timer should have recorded time");
    }

    @Test
    public void installingAgainWithTheSameRegistryCountsEachEventOnce() throws Exception {
        var first = registry.find("atmosphere.connections.total").counter();
        var again = AtmosphereMetrics.install(config.framework(), registry);
        var andAgain = AtmosphereMetrics.install(config.framework(), registry);
        assertSame(again, andAgain, "a second install on the same framework and registry returns the first");

        var latch = new CountDownLatch(1);
        var ar = createResource(latch);
        broadcaster.addAtmosphereResource(ar);
        broadcaster.broadcast("hello").get();
        latch.await(5, TimeUnit.SECONDS);

        assertEquals(1.0, first.count(), "one connection is counted once");
        assertEquals(1.0, registry.find("atmosphere.connections.active").gauge().value(),
                "one open connection is one");
        assertEquals(1.0, registry.find("atmosphere.messages.broadcast").counter().count(),
                "one broadcast is counted once");
        assertEquals(1L, registry.find("atmosphere.broadcast.timer").timer().count(),
                "one broadcast is timed once");
    }

    @Test
    public void installingOnAnotherRegistryInstallsAgain() {
        var other = new SimpleMeterRegistry();
        try {
            var onOther = AtmosphereMetrics.install(config.framework(), other);
            assertNotSame(onOther, AtmosphereMetrics.install(config.framework(), registry),
                    "each registry gets its own instance");
            assertNotNull(other.find("atmosphere.connections.total").counter());
        } finally {
            other.close();
        }
    }

    @Test
    public void testConnectionRemovalDecrementsGauge() throws Exception {
        var latch = new CountDownLatch(1);
        var ar = createResource(latch);
        broadcaster.addAtmosphereResource(ar);

        Gauge activeGauge = registry.find("atmosphere.connections.active").gauge();
        assertEquals(1.0, activeGauge.value());

        broadcaster.removeAtmosphereResource(ar);
        assertEquals(0.0, activeGauge.value(), "Should have 0 active connections after removal");
    }

    @Test
    public void testSameResourceInMultipleBroadcastersCountedOnce() throws Exception {
        var second = config.getBroadcasterFactory().get(DefaultBroadcaster.class, "second");
        try {
            var latch = new CountDownLatch(1);
            var r1 = createResource(latch);
            var r2 = createResource(latch);

            broadcaster.addAtmosphereResource(r1);
            second.addAtmosphereResource(r1);
            broadcaster.addAtmosphereResource(r2);
            second.addAtmosphereResource(r2);

            assertEquals(2.0, registry.find("atmosphere.connections.active").gauge().value(),
                    "one active connection per resource, not per broadcaster membership");
            assertEquals(2.0, registry.find("atmosphere.connections.total").counter().count(),
                    "one total connection per resource, not per broadcaster membership");

            // leaving one broadcaster keeps the connection active in the other
            broadcaster.removeAtmosphereResource(r1);
            assertEquals(2.0, registry.find("atmosphere.connections.active").gauge().value(),
                    "connection still active while member of another broadcaster");

            // last broadcaster membership removed: connection is gone
            second.removeAtmosphereResource(r1);
            assertEquals(1.0, registry.find("atmosphere.connections.active").gauge().value(),
                    "connection ends once removed from its last broadcaster");
        } finally {
            second.destroy();
        }
    }

    @Test
    public void testDisconnectOnMultiBroadcasterResourceCountedOnce() throws Exception {
        var second = config.getBroadcasterFactory().get(DefaultBroadcaster.class, "second");
        try {
            var latch = new CountDownLatch(1);
            var ar = createResource(latch);
            broadcaster.addAtmosphereResource(ar);
            second.addAtmosphereResource(ar);

            ((AtmosphereResourceImpl) ar).dirtyClose();

            assertEquals(0.0, registry.find("atmosphere.connections.active").gauge().value(),
                    "disconnect ends one connection even when it belonged to several broadcasters");
            assertEquals(1.0, registry.find("atmosphere.connections.total").counter().count(),
                    "total counts the connection once");
            assertEquals(1.0, registry.find("atmosphere.connections.disconnects").counter().count(),
                    "disconnect is counted once");

            // late broadcaster removals after disconnect must not change the meters
            broadcaster.removeAtmosphereResource(ar);
            second.removeAtmosphereResource(ar);
            assertEquals(0.0, registry.find("atmosphere.connections.active").gauge().value());
            assertEquals(1.0, registry.find("atmosphere.connections.disconnects").counter().count());
        } finally {
            second.destroy();
        }
    }

    @Test
    public void testLateDisconnectOfTheOldConnectionKeepsTheReconnectedOneActive() throws Exception {
        var second = config.getBroadcasterFactory().get(DefaultBroadcaster.class, "second");
        try {
            var latch = new CountDownLatch(1);
            var old = createResource(latch, "client-1");
            var reconnected = createResource(latch, "client-1");
            assertEquals(old.uuid(), reconnected.uuid(), "a client reconnects under its tracking id");

            broadcaster.addAtmosphereResource(old);
            second.addAtmosphereResource(reconnected);
            assertEquals(2.0, registry.find("atmosphere.connections.total").counter().count(),
                    "a reconnect is a connection of its own");

            // The server notices the loss of the old connection only now.
            ((AtmosphereResourceImpl) old).dirtyClose();
            assertEquals(1.0, registry.find("atmosphere.connections.active").gauge().value(),
                    "the reconnected connection is still open");

            second.removeAtmosphereResource(reconnected);
            assertEquals(0.0, registry.find("atmosphere.connections.active").gauge().value());
        } finally {
            second.destroy();
        }
    }

    @Test
    public void testDestroyedBroadcasterReleasesItsMembers() throws Exception {
        var second = config.getBroadcasterFactory().get(DefaultBroadcaster.class, "second");
        var latch = new CountDownLatch(1);
        var inBoth = createResource(latch);
        var inSecond = createResource(latch);
        broadcaster.addAtmosphereResource(inBoth);
        second.addAtmosphereResource(inBoth);
        second.addAtmosphereResource(inSecond);
        assertEquals(2.0, registry.find("atmosphere.connections.active").gauge().value());

        second.destroy();
        assertEquals(1.0, registry.find("atmosphere.connections.active").gauge().value(),
                "only the member of the remaining broadcaster is still counted");
    }

    private AtmosphereResource createResource(CountDownLatch latch) throws IOException {
        return createResource(latch, "0");
    }

    @SuppressWarnings("deprecation")
    private AtmosphereResource createResource(CountDownLatch latch, String trackingId) throws IOException {
        return new AtmosphereResourceImpl(config,
                broadcaster,
                new AtmosphereRequestImpl.Builder()
                        .headers(Map.of(HeaderConfig.X_ATMOSPHERE_TRACKING_ID, trackingId)).build(),
                AtmosphereResponseImpl.newInstance(),
                mock(BlockingIOCometSupport.class),
                new AtmosphereHandler() {
                    @Override
                    public void onRequest(AtmosphereResource resource) throws IOException {}

                    @Override
                    public void onStateChange(AtmosphereResourceEvent event) throws IOException {
                        latch.countDown();
                    }

                    @Override
                    public void destroy() {}
                });
    }
}
