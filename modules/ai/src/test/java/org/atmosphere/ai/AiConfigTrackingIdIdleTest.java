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
package org.atmosphere.ai;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * How long an idle tracking id stays its owner's is an application's knob,
 * and what else runs at a pass of the sweeper is its holder's to add and
 * remove.
 */
class AiConfigTrackingIdIdleTest {

    @Test
    void unsetIsTheDefault() {
        assertEquals(Duration.ofMinutes(10), AiConfig.trackingIdIdle(Map.of()));
    }

    @Test
    void acceptsTheSpellingsOfADuration() {
        assertEquals(Duration.ofMinutes(2), idle("2m"));
        assertEquals(Duration.ofSeconds(90), idle("90"));
        assertEquals(Duration.ofHours(1), idle("PT1H"));
    }

    @Test
    void aValueThatIsNotAPositiveDurationFallsBackToTheDefault() {
        assertEquals(AiConfig.DEFAULT_TRACKING_ID_IDLE, idle("soon"));
        assertEquals(AiConfig.DEFAULT_TRACKING_ID_IDLE, idle("-5s"));
        assertEquals(AiConfig.DEFAULT_TRACKING_ID_IDLE, idle("0"));
    }

    @Test
    void theKnobIsOneOfTheApplicationsKnobs() {
        assertEquals(1, AiConfig.knobs().stream()
                .filter(knob -> knob.property().equals(AiConfig.TRACKING_ID_IDLE_PROPERTY)).count());
    }

    @Test
    void aTaskRunsAtEachPassUntilItIsRemovedAndAFailingOneDoesNotStopTheOthers() {
        var runs = new AtomicInteger();
        Runnable failing = () -> {
            throw new IllegalStateException("a holder's task failed");
        };
        Runnable counting = runs::incrementAndGet;
        StreamingSessionSweeper.addTask(failing);
        StreamingSessionSweeper.addTask(counting);
        try {
            StreamingSessionSweeper.sweep();
            StreamingSessionSweeper.sweep();
            assertEquals(2, runs.get());
        } finally {
            StreamingSessionSweeper.removeTask(failing);
            StreamingSessionSweeper.removeTask(counting);
        }
        StreamingSessionSweeper.sweep();
        assertEquals(2, runs.get(), "a removed task runs no more");
    }

    private static Duration idle(String raw) {
        return AiConfig.trackingIdIdle(Map.of(AiConfig.TRACKING_ID_IDLE_PROPERTY, raw));
    }
}
