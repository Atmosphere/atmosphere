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
package org.atmosphere.checkpoint.postgres;

import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.test.AbstractEffectJournalContractTest;
import org.atmosphere.checkpoint.CheckpointCipher;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

import javax.sql.DataSource;
import java.time.Clock;

/**
 * The {@link EffectJournal} contract against the {@link PostgresEffectJournal}
 * on a real PostgreSQL: each test's store is a set of tables of its own, and a
 * second journal opened in the same test is another node on that database.
 */
class PostgresEffectJournalContractTest extends AbstractEffectJournalContractTest {

    private static DataSource dataSource;

    private String prefix;

    @BeforeAll
    static void database() {
        dataSource = PostgresTestDatabase.dataSource();
    }

    @BeforeEach
    void freshTables() {
        prefix = PostgresTestDatabase.freshPrefix();
    }

    @Override
    protected EffectJournal createJournal(int maxRuns, int maxEffectsPerRun, Clock clock) {
        return new PostgresEffectJournal(dataSource, prefix, maxRuns, maxEffectsPerRun, clock,
                CheckpointCipher.NONE);
    }

    @Override
    protected boolean expectsNodePresence() {
        return true;
    }

    @Override
    protected String expectedName() {
        return "postgres";
    }

    @Override
    protected int runCount(EffectJournal journal) {
        return ((PostgresEffectJournal) journal).runCount();
    }
}
