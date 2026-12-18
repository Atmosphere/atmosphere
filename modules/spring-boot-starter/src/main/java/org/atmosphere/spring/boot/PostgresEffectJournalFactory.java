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
package org.atmosphere.spring.boot;

import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.checkpoint.CheckpointCipher;
import org.atmosphere.checkpoint.postgres.PostgresEffectJournal;

import javax.sql.DataSource;

/**
 * Isolated construction of the {@link PostgresEffectJournal} of
 * {@code atmosphere-checkpoint-postgres} for the durable-execution spine, with
 * {@code atmosphere.durable-runs.journal=postgres}. Kept in its own class so it
 * is class-loaded only after the autoconfig has confirmed the optional module
 * is on the classpath, as {@link SqliteEffectJournalFactory} is.
 * Package-private: an implementation detail of
 * {@code AtmosphereAiAutoConfiguration}'s durable-run wiring.
 */
final class PostgresEffectJournalFactory {

    private PostgresEffectJournalFactory() {
    }

    /**
     * Opens the journal over the application's {@link DataSource}, which it
     * never closes, with a cipher {@link SqliteEffectJournalFactory#resolveCipher}
     * returned.
     */
    static EffectJournal create(DataSource dataSource, int maxRuns, int maxEffectsPerRun, Object cipher) {
        return new PostgresEffectJournal(dataSource, maxRuns, maxEffectsPerRun, (CheckpointCipher) cipher);
    }
}
