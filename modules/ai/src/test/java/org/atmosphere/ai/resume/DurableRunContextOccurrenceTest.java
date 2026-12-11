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

import static org.junit.jupiter.api.Assertions.assertEquals;

class DurableRunContextOccurrenceTest {

    private static DurableRunContext context() {
        return new DurableRunContext("run-1", EffectJournal.NOOP, false, "owner");
    }

    @Test
    void theSameStepCountsFromZeroInCallOrder() {
        var ctx = context();
        assertEquals(0, ctx.nextOccurrence(EffectKind.TOOL_CALL, "search\0{}"));
        assertEquals(1, ctx.nextOccurrence(EffectKind.TOOL_CALL, "search\0{}"));
        assertEquals(2, ctx.nextOccurrence(EffectKind.TOOL_CALL, "search\0{}"));
    }

    @Test
    void stepsOfDifferentKindsOrDiscriminatorsDoNotShareACursor() {
        var ctx = context();
        assertEquals(0, ctx.nextOccurrence(EffectKind.TOOL_CALL, "a"));
        assertEquals(0, ctx.nextOccurrence(EffectKind.APPROVAL, "a"));
        assertEquals(0, ctx.nextOccurrence(EffectKind.TOOL_CALL, "b"));
        assertEquals(1, ctx.nextOccurrence(EffectKind.TOOL_CALL, "a"));
        assertEquals(1, ctx.nextOccurrence(EffectKind.APPROVAL, "a"));
    }

    @Test
    void toolAndApprovalCursorsStayIndependentAndMatchTheGenericOne() {
        var ctx = context();
        assertEquals(0, ctx.nextToolOccurrence("delete_row", "h"));
        assertEquals(0, ctx.nextApprovalOccurrence("delete_row", "h"));
        assertEquals(1, ctx.nextToolOccurrence("delete_row", "h"));
        // The tool cursor is the generic TOOL_CALL cursor for "name\0argsHash".
        assertEquals(2, ctx.nextOccurrence(EffectKind.TOOL_CALL, "delete_row\0h"));
        assertEquals(1, ctx.nextApprovalOccurrence("delete_row", "h"));
    }

    @Test
    void aReplayContextReproducesTheFirstDrivesOrdinals() {
        var first = context();
        var replay = new DurableRunContext("run-1", EffectJournal.NOOP, true, "owner");
        for (var step : new String[] {"x", "y", "x", "x", "y"}) {
            assertEquals(first.nextOccurrence(EffectKind.TOOL_CALL, step),
                    replay.nextOccurrence(EffectKind.TOOL_CALL, step));
        }
    }
}
