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
package org.atmosphere.admin.metrics;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricsControllerTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MetricsController controller = new MetricsController(registry);

    /** AtmosphereMetrics.install registers none of these: a zero would contradict a room with members. */
    @Test
    void aFigureNobodyMeasuresIsLeftOut() {
        var snapshot = controller.snapshot();

        for (var key : new String[] {"rooms", "cache", "backpressure"}) {
            assertFalse(snapshot.containsKey(key), key + " is not measured: " + snapshot.get(key));
        }
    }

    @Test
    void aMeasuredFigureIsReported() {
        Gauge.builder("atmosphere.rooms.active", () -> 2).register(registry);
        Gauge.builder("atmosphere.cache.size", () -> 5).register(registry);
        FunctionCounter.builder("atmosphere.backpressure.drops", this, t -> 7).register(registry);

        var snapshot = controller.snapshot();

        assertEquals(Map.of("active", 2.0), snapshot.get("rooms"));
        assertEquals(Map.of("size", 5.0, "hits", 0.0, "misses", 0.0, "evictions", 0.0), snapshot.get("cache"));
        assertEquals(Map.of("drops", 7.0, "disconnects", 0.0), snapshot.get("backpressure"));
    }

    /** Micrometer's global registry, before the application adds a backend to it. */
    @Test
    void aRegistryThatKeepsNoValueReportsNone() {
        var composite = new CompositeMeterRegistry();
        composite.add(new CompositeMeterRegistry());
        var messages = composite.counter("atmosphere.messages.broadcast");
        messages.increment();
        var overComposite = new MetricsController(composite);

        assertEquals(Set.of("error"), overComposite.snapshot().keySet());
        assertEquals(List.of(), overComposite.listMeters());

        composite.add(registry);
        messages.increment(3);
        assertEquals(Map.of("broadcast", 3.0, "delivered", 0.0), overComposite.snapshot().get("messages"));
        assertEquals(1, overComposite.listMeters().size());
    }

    @Test
    void percentilesAreLeftOutOnceTheirWindowIsEmpty() {
        var clock = new MockClock();
        var timed = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
        Timer.builder("atmosphere.ai.prompt.duration").publishPercentiles(0.5, 0.99).register(timed)
                .record(Duration.ofSeconds(17));
        var overClock = new MetricsController(timed);
        assertTrue(ai(overClock).keySet().containsAll(Set.of("promptLatencyP50Ms", "promptLatencyP99Ms")),
                ai(overClock).toString());

        clock.add(Duration.ofHours(1));

        assertEquals(17000.0, ai(overClock).get("promptLatencyMeanMs"));
        assertFalse(ai(overClock).containsKey("promptLatencyP50Ms"), ai(overClock).toString());
        assertFalse(ai(overClock).containsKey("promptLatencyP99Ms"), ai(overClock).toString());
    }

    private static Map<?, ?> ai(MetricsController metrics) {
        return (Map<?, ?>) metrics.snapshot().get("ai");
    }
}
