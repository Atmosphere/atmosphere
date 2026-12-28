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
package org.atmosphere.ai.tool;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tool called outside a model's turn (an MCP {@code tools/call}) passes the
 * same gates as one a model calls: with nobody to ask, a tool that needs an
 * approval does not run, and a tool that requires a role or a permission runs
 * only for a caller that holds it.
 */
class ToolExecutionHelperOutsideTurnTest {

    private final AtomicInteger runs = new AtomicInteger();

    @AfterEach
    void forgetAuthorizations() {
        ToolAuthorizationRegistry.unregister("delete_user");
    }

    private ToolDefinition.Builder tool(String name) {
        return ToolDefinition.builder(name, "test tool")
                .parameter("id", "an id", "string", true)
                .executor(args -> {
                    runs.incrementAndGet();
                    return Map.of("done", args.get("id"));
                });
    }

    /**
     * A tool stopped at its execution time limit did not run to its end,
     * whether it gave up on the interrupt or ignored it and returned late: its
     * late value is not handed back as a result.
     */
    @Test
    void aToolThatRunsPastItsTimeLimitIsReportedNotExecuted() {
        var late = ToolDefinition.builder("slow", "test tool")
                .parameter("id", "an id", "string", true)
                .executionTimeout(1)
                .executor(args -> {
                    var until = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(2_500);
                    while (System.nanoTime() < until) {
                        // Ignores the interrupt, as blocking I/O may.
                        Thread.interrupted();
                        Thread.onSpinWait();
                    }
                    return "late";
                })
                .build();
        var gaveUp = ToolDefinition.builder("slow_interruptible", "test tool")
                .parameter("id", "an id", "string", true)
                .executionTimeout(1)
                .executor(args -> {
                    Thread.sleep(5_000);
                    return "never";
                })
                .build();

        for (var slow : java.util.List.of(late, gaveUp)) {
            var refused = assertThrows(ToolNotExecutedException.class,
                    () -> ToolExecutionHelper.executeOutsideTurn(slow, Map.of("id", "A-1")), slow.name());
            assertTrue(refused.getMessage().contains("exceeded the 1s deadline"), refused.getMessage());
        }
    }

    /**
     * Whether a tool was stopped at its time limit is read from how the call
     * ended, not from its answer: a tool that returns, in time, a value that
     * reads like the time-limit answer ran, and its value is handed back.
     */
    @Test
    void aToolThatReturnsATextLikeTheTimeLimitAnswerRan() throws Exception {
        var text = "{\"error\":\"tool_timeout\",\"tool\":\"upstream\",\"note\":\"reported by the upstream job\"}";
        var reporting = ToolDefinition.builder("job_status", "test tool")
                .executor(args -> {
                    runs.incrementAndGet();
                    return text;
                })
                .build();

        assertEquals(text, ToolExecutionHelper.executeOutsideTurn(reporting, Map.of()));
        assertEquals(1, runs.get());
    }

    /** A tool that fails with such a text is reported with its own failure. */
    @Test
    void aToolThatFailsWithATextLikeTheTimeLimitAnswerIsReportedWithItsOwnFailure() {
        var failure = new ToolFailedException(
                "{\"error\":\"tool_timeout\",\"tool\":\"upstream\",\"note\":\"the upstream job timed out\"}");
        var failing = ToolDefinition.builder("job_status", "test tool")
                .executor(args -> {
                    throw failure;
                })
                .build();

        assertSame(failure, assertThrows(ToolFailedException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(failing, Map.of())));
    }

    @Test
    void anUngatedToolRunsAndReturnsItsOwnValue() throws Exception {
        var result = ToolExecutionHelper.executeOutsideTurn(tool("lookup").build(), Map.of("id", "A-1"));

        assertEquals(Map.of("done", "A-1"), result, "the tool's return value, not its text form");
        assertEquals(1, runs.get());
    }

    @Test
    void aToolThatNeedsAnApprovalIsRefused() {
        var refund = tool("issue_refund").requiresApproval("Refund this order?").build();

        var refused = assertThrows(ToolNotExecutedException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(refund, Map.of("id", "A-1")));

        assertTrue(refused.getMessage().contains("requires approval"), refused.getMessage());
        assertEquals(0, runs.get(), "a tool nobody approved must not run");
    }

    @Test
    void aToolThatRequiresARoleIsRefused() {
        ToolAuthorizationRegistry.register("delete_user", new ToolAuthorization(Set.of("admin"), Set.of()));

        var refused = assertThrows(ToolNotExecutedException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(tool("delete_user").build(), Map.of("id", "dave")));

        assertTrue(refused.getMessage().contains("insufficient authorization"), refused.getMessage());
        assertEquals(0, runs.get(), "a tool the caller has no role for must not run");
    }

    @Test
    void aToolThatRequiresARoleRunsForACallerThatHoldsIt() throws Exception {
        ToolAuthorizationRegistry.register("delete_user", new ToolAuthorization(Set.of("admin"), Set.of()));

        var result = ToolExecutionHelper.executeOutsideTurn(tool("delete_user").build(), Map.of("id", "dave"),
                Set.of("admin"), Set.of());

        assertEquals(Map.of("done", "dave"), result);
        assertEquals(1, runs.get());
    }

    @Test
    void aToolThatRequiresARoleIsRefusedForACallerWithAnotherRole() {
        ToolAuthorizationRegistry.register("delete_user", new ToolAuthorization(Set.of("admin"), Set.of()));

        var refused = assertThrows(ToolNotExecutedException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(tool("delete_user").build(), Map.of("id", "dave"),
                        Set.of("support"), Set.of()));

        assertTrue(refused.getMessage().contains("insufficient authorization"), refused.getMessage());
        assertEquals(0, runs.get());
    }

    @Test
    void aToolThatRequiresAPermissionRunsForACallerThatHoldsIt() throws Exception {
        ToolAuthorizationRegistry.register("delete_user",
                new ToolAuthorization(Set.of(), Set.of("users:delete")));

        assertThrows(ToolNotExecutedException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(tool("delete_user").build(), Map.of("id", "dave"),
                        Set.of("admin"), Set.of()));
        assertEquals(0, runs.get(), "a role is not the permission the tool asks for");

        ToolExecutionHelper.executeOutsideTurn(tool("delete_user").build(), Map.of("id", "dave"),
                Set.of(), Set.of("users:delete"));
        assertEquals(1, runs.get());
    }

    @Test
    void aRoleDoesNotStandInForAnApproval() {
        var refund = tool("issue_refund").requiresApproval("Refund this order?").build();

        var refused = assertThrows(ToolNotExecutedException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(refund, Map.of("id", "A-1"),
                        Set.of("admin"), Set.of()));

        assertTrue(refused.getMessage().contains("requires approval"), refused.getMessage());
        assertEquals(0, runs.get());
    }

    @Test
    void invalidArgumentsAreRefusedBeforeTheToolRuns() {
        var refused = assertThrows(ToolNotExecutedException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(tool("lookup").build(), Map.of()));

        assertTrue(refused.getMessage().startsWith("invalid_arguments: "), refused.getMessage());
        assertTrue(refused.getMessage().contains("'id'"), refused.getMessage());
        assertEquals(0, runs.get());
    }

    @Test
    void whatTheToolThrowsReachesTheCaller() {
        var failure = new IllegalStateException("out of stock");
        var failing = ToolDefinition.builder("order", "test tool")
                .executor(args -> {
                    throw failure;
                })
                .build();

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(failing, Map.of())));
    }
}
