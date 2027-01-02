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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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
}
