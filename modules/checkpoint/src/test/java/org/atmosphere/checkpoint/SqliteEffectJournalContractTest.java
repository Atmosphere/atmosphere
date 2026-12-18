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

import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.test.AbstractEffectJournalContractTest;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;

/**
 * The {@link EffectJournal} contract against the {@link SqliteEffectJournal}:
 * each test's store is one database file, and a second journal opened in the
 * same test is another process sharing that file.
 */
class SqliteEffectJournalContractTest extends AbstractEffectJournalContractTest {

    @TempDir
    Path tempDir;

    @Override
    protected EffectJournal createJournal(int maxRuns, int maxEffectsPerRun, Clock clock) {
        return new SqliteEffectJournal(tempDir.resolve("runs.db"), maxRuns, maxEffectsPerRun, clock);
    }

    @Override
    protected String expectedName() {
        return "sqlite";
    }

    @Override
    protected int runCount(EffectJournal journal) {
        return ((SqliteEffectJournal) journal).runCount();
    }
}
