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

import org.atmosphere.ai.resume.EffectKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code committedSteps} on the {@link SqliteEffectJournal} reads the committed
 * human inputs through their partial index. The listing every journal keeps
 * (pending and committed steps, their order and paging) is
 * {@link SqliteEffectJournalContractTest}.
 */
class SqlitePendingStepsTest {

    @TempDir
    Path tempDir;

    @Test
    void committedHumanInputsAreReadThroughTheirPartialIndex() throws Exception {
        var db = tempDir.resolve("plan.db");
        try (var journal = new SqliteEffectJournal(db)) {
            journal.appendPending("r", EffectKind.HUMAN_INPUT, "q", "d");
            journal.commit("r", "q", "a");
        }
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + db);
             var stmt = connection.createStatement();
             var rs = stmt.executeQuery("EXPLAIN QUERY PLAN SELECT e.* FROM effect_journal e JOIN run_meta m "
                     + "ON m.run_id = e.run_id WHERE e.kind = 'HUMAN_INPUT' AND e.status = 'COMMITTED' "
                     + "AND m.status = 'RUNNING' ORDER BY e.run_id ASC, e.seq ASC LIMIT 10")) {
            var plan = new StringBuilder();
            while (rs.next()) {
                plan.append(rs.getString("detail")).append('\n');
            }
            assertTrue(plan.toString().contains("idx_effect_journal_committed_human_input"), plan.toString());
        }
    }
}
