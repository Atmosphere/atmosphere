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
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code pendingSteps} on the {@link SqliteEffectJournal}: only
 * {@code PENDING} steps of the asked kind in runs not marked terminal, in run
 * id then {@code seq} order, paged by a cursor that visits each step once,
 * with a bounded page size, and listed again after a reopen; and
 * {@code committedSteps} the same for {@code COMMITTED} steps, the committed
 * human inputs read through their partial index.
 */
class SqlitePendingStepsTest {

    @TempDir
    Path tempDir;

    private static List<String> keys(EffectJournal.PendingPage page) {
        return page.steps().stream().map(e -> e.runId() + "/" + e.idempotencyKey()).toList();
    }

    @Test
    void listsOnlyPendingStepsOfTheKindInRunsNotTerminalAcrossAReopen() {
        var db = tempDir.resolve("runs.db");
        try (var journal = new SqliteEffectJournal(db)) {
            assertTrue(journal.listsPendingSteps());
            journal.appendPending("b", EffectKind.HUMAN_INPUT, "q1", "d");
            journal.appendPending("b", EffectKind.TOOL_CALL, "t1", "d");
            journal.appendPending("b", EffectKind.HUMAN_INPUT, "q2", "d");
            journal.commit("b", "q2", "answer");
            journal.appendPending("b", EffectKind.HUMAN_INPUT, "q3", "d");
            journal.markFailed("b", "q3", "withdrawn");
            journal.appendPending("a", EffectKind.HUMAN_INPUT, "q1", "d");
            journal.appendPending("done", EffectKind.HUMAN_INPUT, "q1", "d");
            journal.markTerminal("done", EffectStatus.COMMITTED);
        }
        try (var reopened = new SqliteEffectJournal(db)) {
            var page = reopened.pendingSteps(EffectKind.HUMAN_INPUT, 10);
            assertEquals(List.of("a/q1", "b/q1"), keys(page));
            assertFalse(page.hasNext());
            page.steps().forEach(e -> assertEquals(EffectStatus.PENDING, e.status()));
            assertEquals(List.of("b/t1"), keys(reopened.pendingSteps(EffectKind.TOOL_CALL, 10)));
        }
    }

    @Test
    void pagingVisitsEveryStepOnceAcrossAndWithinRuns() {
        try (var journal = new SqliteEffectJournal(tempDir.resolve("paging.db"))) {
            var expected = new ArrayList<String>();
            for (var run : List.of("r1", "r2", "r3")) {
                for (int i = 0; i < 3; i++) {
                    journal.appendPending(run, EffectKind.HUMAN_INPUT, "q" + i, "d");
                    expected.add(run + "/q" + i);
                }
            }
            var seen = new ArrayList<String>();
            var page = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2);
            assertEquals(List.of("r1/q0", "r1/q1"), keys(page), "the first boundary falls inside a run");
            seen.addAll(keys(page));
            int pages = 1;
            while (page.hasNext()) {
                page = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2, page.next());
                seen.addAll(keys(page));
                pages++;
                if (pages == 2) {
                    assertEquals(List.of("r1/q2", "r2/q0"), keys(page), "a page spans the end of a run");
                }
            }
            assertEquals(expected, seen);
            assertEquals(5, pages);
        }
    }

    @Test
    void aStepCommittedWhilePagingIsNotListedAgain() {
        try (var journal = new SqliteEffectJournal(tempDir.resolve("moving.db"))) {
            for (int i = 0; i < 4; i++) {
                journal.appendPending("r", EffectKind.HUMAN_INPUT, "q" + i, "d");
            }
            var first = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2);
            journal.commit("r", "q2", "answer");
            var second = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2, first.next());
            assertEquals(List.of("r/q3"), keys(second));
        }
    }

    @Test
    void thePageSizeIsBounded() {
        try (var journal = new SqliteEffectJournal(tempDir.resolve("bound.db"))) {
            assertThrows(IllegalArgumentException.class, () -> journal.pendingSteps(EffectKind.HUMAN_INPUT, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> journal.pendingSteps(EffectKind.HUMAN_INPUT, EffectJournal.MAX_PENDING_PAGE + 1));
            for (int i = 0; i < EffectJournal.MAX_PENDING_PAGE + 10; i++) {
                journal.appendPending("r" + i, EffectKind.HUMAN_INPUT, "q", "d");
            }
            var page = journal.pendingSteps(EffectKind.HUMAN_INPUT, EffectJournal.MAX_PENDING_PAGE);
            assertEquals(EffectJournal.MAX_PENDING_PAGE, page.steps().size());
            assertEquals(10, journal.pendingSteps(EffectKind.HUMAN_INPUT, 500, page.next()).steps().size());
        }
    }

    @Test
    void committedStepsListsOnlyCommittedStepsOfTheKindInRunsNotTerminalAcrossAReopen() {
        var db = tempDir.resolve("committed.db");
        try (var journal = new SqliteEffectJournal(db)) {
            assertTrue(journal.listsCommittedSteps());
            journal.appendPending("b", EffectKind.HUMAN_INPUT, "q1", "d");
            journal.appendPending("b", EffectKind.TOOL_CALL, "t1", "d");
            journal.commit("b", "t1", "r");
            journal.appendPending("b", EffectKind.HUMAN_INPUT, "q2", "d");
            journal.commit("b", "q2", "answer");
            journal.appendPending("b", EffectKind.HUMAN_INPUT, "q3", "d");
            journal.markFailed("b", "q3", "withdrawn");
            journal.appendPending("a", EffectKind.HUMAN_INPUT, "q1", "d");
            journal.commit("a", "q1", "answer");
            journal.appendPending("done", EffectKind.HUMAN_INPUT, "q1", "d");
            journal.commit("done", "q1", "x");
            journal.markTerminal("done", EffectStatus.FAILED);
        }
        try (var reopened = new SqliteEffectJournal(db)) {
            var page = reopened.committedSteps(EffectKind.HUMAN_INPUT, 10, null);
            assertEquals(List.of("a/q1", "b/q2"), keys(page));
            assertFalse(page.hasNext());
            page.steps().forEach(e -> assertEquals(EffectStatus.COMMITTED, e.status()));
            assertEquals("answer", page.steps().get(0).resultPayload(), "the payload is read back");
            assertEquals(List.of("b/t1"), keys(reopened.committedSteps(EffectKind.TOOL_CALL, 10, null)));
            assertThrows(IllegalArgumentException.class,
                    () -> reopened.committedSteps(EffectKind.HUMAN_INPUT, EffectJournal.MAX_PENDING_PAGE + 1, null));
        }
    }

    @Test
    void committedStepsPageEveryStepOnce() {
        try (var journal = new SqliteEffectJournal(tempDir.resolve("committed-paging.db"))) {
            var expected = new ArrayList<String>();
            for (var run : List.of("r1", "r2", "r3")) {
                for (int i = 0; i < 3; i++) {
                    journal.appendPending(run, EffectKind.HUMAN_INPUT, "q" + i, "d");
                    journal.commit(run, "q" + i, "a");
                    expected.add(run + "/q" + i);
                }
            }
            var seen = new ArrayList<String>();
            var page = journal.committedSteps(EffectKind.HUMAN_INPUT, 2, null);
            seen.addAll(keys(page));
            while (page.hasNext()) {
                page = journal.committedSteps(EffectKind.HUMAN_INPUT, 2, page.next());
                seen.addAll(keys(page));
            }
            assertEquals(expected, seen);
        }
    }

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
