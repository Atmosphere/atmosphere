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
package org.atmosphere.ai.resume;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RunRegistry#rehydrate(java.util.function.Predicate)} leaves out the
 * runs its predicate accepts: they are not registered, not counted, and so
 * not swept out of the journal; {@link RunRegistry#rehydrate()} still
 * rehydrates them all.
 */
class RehydrateSkipTest {

    private static final Instant CREATED = Instant.parse("2026-12-01T00:00:00Z");

    private static InMemoryRunJournal journalWith(String... runIds) {
        var journal = new InMemoryRunJournal();
        for (var runId : runIds) {
            journal.recordRun(new RunJournal.RunRecord(runId, "agent", "alice", "sess", CREATED));
            journal.appendEvent(runId, new RunEvent(0, "token", "hi", CREATED));
        }
        return journal;
    }

    @Test
    void skippedRunsAreNeitherRegisteredNorCounted() {
        var journal = journalWith("keep-1", "parked", "keep-2");
        var registry = new RunRegistry(Clock.systemUTC(), RunRegistry.DEFAULT_TTL, journal);
        var tested = new ArrayList<String>();

        int count = registry.rehydrate(runId -> {
            tested.add(runId);
            return Set.of("parked").contains(runId);
        });

        assertEquals(2, count);
        assertTrue(registry.lookup("keep-1").isPresent());
        assertTrue(registry.lookup("keep-2").isPresent());
        assertTrue(registry.lookup("parked").isEmpty(), "a skipped run is not registered");
        assertEquals(3, tested.size(), "every persisted run is offered to the predicate");
    }

    @Test
    void aSkippedRunIsNotSweptOutOfTheJournal() {
        var journal = journalWith("keep", "parked");
        // Past the TTL: every registered run is expired, and sweeping a
        // registered run removes it from the journal.
        var clock = Clock.fixed(CREATED.plus(Duration.ofDays(1)), ZoneOffset.UTC);
        var registry = new RunRegistry(clock, RunRegistry.DEFAULT_TTL, journal);

        assertEquals(1, registry.rehydrate("parked"::equals));
        assertEquals(1, registry.sweepExpired(), "only the rehydrated run is swept");

        assertEquals(List.of("parked"), journal.loadAll().stream().map(RunJournal.RunRecord::runId).toList(),
                "the swept run left the journal, the skipped one stayed");
        assertEquals(List.of("hi"), journal.loadEvents("parked").stream().map(RunEvent::payload).toList(),
                "the skipped run keeps exactly what it recorded");
    }

    @Test
    void theNoArgumentFormRehydratesEveryRun() {
        var registry = new RunRegistry(Clock.systemUTC(), RunRegistry.DEFAULT_TTL, journalWith("a", "b"));
        assertEquals(2, registry.rehydrate());
        assertTrue(registry.lookup("a").isPresent());
        assertTrue(registry.lookup("b").isPresent());
    }

    @Test
    void aNullPredicateIsRefused() {
        var registry = new RunRegistry(Clock.systemUTC(), RunRegistry.DEFAULT_TTL, journalWith("a"));
        assertThrows(NullPointerException.class, () -> registry.rehydrate(null));
    }
}
