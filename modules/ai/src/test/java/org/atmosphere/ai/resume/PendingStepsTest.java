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

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EffectJournal#pendingSteps} on the {@link InMemoryEffectJournal}:
 * only {@code PENDING} steps of the asked kind in runs not marked terminal,
 * in run id then {@code seq} order, paged by a cursor that visits each step
 * once, with a bounded page size; {@link EffectJournal#committedSteps} the
 * same for {@code COMMITTED} steps.
 */
class PendingStepsTest {

    private final InMemoryEffectJournal journal = new InMemoryEffectJournal();

    private static List<String> keys(EffectJournal.PendingPage page) {
        return page.steps().stream().map(e -> e.runId() + "/" + e.idempotencyKey()).toList();
    }

    @Test
    void listsOnlyPendingStepsOfTheKindInRunsNotTerminal() {
        assertTrue(journal.listsPendingSteps());
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q1", "d");
        journal.appendPending("b", EffectKind.TOOL_CALL, "t1", "d");          // another kind
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q2", "d");
        journal.commit("b", "q2", "answer");                                 // committed
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q3", "d");
        journal.markFailed("b", "q3", "withdrawn");                          // failed
        journal.appendPending("a", EffectKind.HUMAN_INPUT, "q1", "d");
        journal.appendPending("done", EffectKind.HUMAN_INPUT, "q1", "d");
        journal.commit("done", "q1", "x");
        journal.appendPending("done", EffectKind.HUMAN_INPUT, "q2", "d");
        journal.markTerminal("done", EffectStatus.FAILED);                   // terminal run

        var page = journal.pendingSteps(EffectKind.HUMAN_INPUT, 10);

        assertEquals(List.of("a/q1", "b/q1"), keys(page), "run id order, pending human inputs only");
        assertFalse(page.hasNext(), "a page that is not full is the last");
        assertNull(page.next());
        page.steps().forEach(e -> assertEquals(EffectStatus.PENDING, e.status()));
        assertEquals(List.of("b/t1"), keys(journal.pendingSteps(EffectKind.TOOL_CALL, 10)), "the kind filters");
    }

    @Test
    void aStepWithdrawnThenAskedAgainStaysFailedAndIsNotListed() {
        // appendPending on an existing key keeps its status: a re-asked
        // question that was marked failed is not pending until it commits.
        journal.appendPending("r", EffectKind.HUMAN_INPUT, "q", "d");
        journal.markFailed("r", "q", "withdrawn");
        journal.appendPending("r", EffectKind.HUMAN_INPUT, "q", "d");

        assertEquals(EffectStatus.FAILED, journal.fold("r").get(0).status());
        assertTrue(journal.pendingSteps(EffectKind.HUMAN_INPUT, 10).steps().isEmpty());
    }

    @Test
    void pagingVisitsEveryStepOnceAcrossAndWithinRuns() {
        var expected = new ArrayList<String>();
        for (var run : List.of("r1", "r2", "r3")) {
            for (int i = 0; i < 3; i++) {
                journal.appendPending(run, EffectKind.HUMAN_INPUT, "q" + i, "d");
                expected.add(run + "/q" + i);
            }
        }
        var seen = new ArrayList<String>();
        var page = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2);
        int pages = 1;
        seen.addAll(keys(page));
        assertEquals(List.of("r1/q0", "r1/q1"), keys(page), "the first boundary falls inside a run");
        while (page.hasNext()) {
            page = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2, page.next());
            seen.addAll(keys(page));
            pages++;
            if (pages == 2) {
                assertEquals(List.of("r1/q2", "r2/q0"), keys(page), "a page spans the end of a run");
            }
        }
        assertEquals(expected, seen, "every step once, in order");
        assertEquals(5, pages, "nine steps in pages of two");
    }

    @Test
    void aFullLastPageIsFollowedByAnEmptyOne() {
        journal.appendPending("r", EffectKind.HUMAN_INPUT, "q0", "d");
        journal.appendPending("r", EffectKind.HUMAN_INPUT, "q1", "d");

        var page = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2);
        assertTrue(page.hasNext());
        assertEquals(new EffectJournal.PendingCursor("r", 1), page.next());
        var after = journal.pendingSteps(EffectKind.HUMAN_INPUT, 2, page.next());
        assertTrue(after.steps().isEmpty());
        assertFalse(after.hasNext());
    }

    @Test
    void thePageSizeIsBounded() {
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

    @Test
    void aJournalThatCannotListSaysSoAndRefuses() {
        var plain = new ForwardingJournal(journal);
        assertFalse(plain.listsPendingSteps());
        assertThrows(UnsupportedOperationException.class, () -> plain.pendingSteps(EffectKind.HUMAN_INPUT, 10));
        assertFalse(EffectJournal.NOOP.listsPendingSteps());
        assertFalse(plain.listsCommittedSteps());
        assertThrows(UnsupportedOperationException.class,
                () -> plain.committedSteps(EffectKind.HUMAN_INPUT, 10, null));
        assertFalse(EffectJournal.NOOP.listsCommittedSteps());
    }

    @Test
    void committedStepsListsOnlyCommittedStepsOfTheKindInRunsNotTerminal() {
        assertTrue(journal.listsCommittedSteps());
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q1", "d");         // pending
        journal.appendPending("b", EffectKind.TOOL_CALL, "t1", "d");
        journal.commit("b", "t1", "r");                                        // another kind
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q2", "d");
        journal.commit("b", "q2", "answer");
        journal.appendPending("b", EffectKind.HUMAN_INPUT, "q3", "d");
        journal.markFailed("b", "q3", "withdrawn");                            // failed
        journal.appendPending("a", EffectKind.HUMAN_INPUT, "q1", "d");
        journal.commit("a", "q1", "answer");
        journal.appendPending("done", EffectKind.HUMAN_INPUT, "q1", "d");
        journal.commit("done", "q1", "x");
        journal.markTerminal("done", EffectStatus.COMMITTED);                  // terminal run

        var page = journal.committedSteps(EffectKind.HUMAN_INPUT, 10, null);

        assertEquals(List.of("a/q1", "b/q2"), keys(page), "run id order, committed human inputs only");
        assertFalse(page.hasNext());
        page.steps().forEach(e -> assertEquals(EffectStatus.COMMITTED, e.status()));
        assertEquals(List.of("b/t1"), keys(journal.committedSteps(EffectKind.TOOL_CALL, 10, null)));
        assertThrows(IllegalArgumentException.class, () -> journal.committedSteps(EffectKind.HUMAN_INPUT, 0, null));
    }

    @Test
    void committedStepsPageEveryStepOnce() {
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
        assertEquals(expected, seen, "every step once, in order");
    }
}
