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
package org.atmosphere.checkpoint;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins what is particular to the {@link SqliteEffectJournal}: its name and
 * default bounds. The contract it shares with every crash-durable journal
 * (two-phase commit, fold order, bounds, retention, the lease) is
 * {@link SqliteEffectJournalContractTest}.
 */
class SqliteEffectJournalTest {

    @TempDir
    Path tempDir;

    @Test
    void reportsRuntimeTruth() {
        try (var journal = new SqliteEffectJournal(tempDir.resolve("g.db"))) {
            assertTrue(journal.durable(), "SQLite journal is crash-durable");
            assertEquals("sqlite", journal.name());
            assertEquals(SqliteEffectJournal.DEFAULT_MAX_EFFECTS_PER_RUN, journal.maxEffectsPerRun());
        }
    }
}
