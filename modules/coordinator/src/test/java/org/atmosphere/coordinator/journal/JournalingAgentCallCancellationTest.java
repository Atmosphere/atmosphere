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
package org.atmosphere.coordinator.journal;

import org.atmosphere.coordinator.fleet.AgentLimits;
import org.atmosphere.coordinator.fleet.AgentProxy;
import org.atmosphere.coordinator.fleet.AgentResult;
import org.atmosphere.coordinator.fleet.DefaultAgentFleet;
import org.atmosphere.coordinator.fleet.DefaultAgentProxy;
import org.atmosphere.coordinator.transport.AgentTransport;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The journaling proxy returns a stage derived from the call it records.
 * Cancelling that stage must reach the call and stop its dispatch, and the
 * journal must record the cancel as such rather than with a null message.
 */
class JournalingAgentCallCancellationTest {

    @Test
    void cancellingAJournaledCallStopsTheDispatchAndRecordsTheCancel() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var transport = mock(AgentTransport.class);
        when(transport.isAvailable()).thenReturn(true);
        when(transport.send(any(), any(), any())).thenAnswer(inv -> {
            entered.countDown();
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return new AgentResult("slow", "work", "late", Map.of(), Duration.ZERO, true);
        });
        var proxies = new LinkedHashMap<String, AgentProxy>();
        proxies.put("slow", new DefaultAgentProxy("slow", "1.0.0", 1, true, 0, transport,
                List.of(), AgentLimits.withTimeout(Duration.ofSeconds(60))));
        var journal = new InMemoryCoordinationJournal();
        var fleet = new JournalingAgentFleet(new DefaultAgentFleet(proxies), journal, "dispatch");

        var future = fleet.agent("slow").callAsync("work", Map.of());
        assertTrue(entered.await(5, TimeUnit.SECONDS), "the dispatch must start");

        assertTrue(future.cancel(true));

        assertTrue(interrupted.await(5, TimeUnit.SECONDS),
                "cancelling the journaled stage must interrupt the in-flight dispatch");
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean recorded;
        do {
            recorded = journal.query(CoordinationQuery.all()).stream()
                    .anyMatch(e -> e instanceof CoordinationEvent.AgentFailed failed
                            && "Cancelled".equals(failed.error()));
            if (!recorded) {
                Thread.sleep(20);
            }
        } while (!recorded && System.nanoTime() < deadline);
        assertTrue(recorded, "the journal must record the cancelled call as Cancelled");
    }
}
