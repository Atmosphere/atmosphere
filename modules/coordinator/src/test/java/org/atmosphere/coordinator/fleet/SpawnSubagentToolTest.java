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
package org.atmosphere.coordinator.fleet;

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.governance.DenyListPolicy;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the dynamic-spawn {@code task} tool: an ephemeral general-purpose
 * subagent runs with the harness floor in an isolated context, and the safety
 * rails (governance pre-admission, recursion depth, timeout, input validation)
 * hold.
 */
class SpawnSubagentToolTest {

    @Test
    void spawnsAnIsolatedSubagentWithTheHarnessFloorAndReturnsItsReport(@TempDir Path root) {
        var seen = new AtomicReference<AgentExecutionContext>();
        var runtime = new FakeRuntime((ctx, session) -> {
            seen.set(ctx);
            session.complete("Researched: 3 findings.");
        });

        var tool = new SpawnSubagentTool(List.of(), () -> runtime, root, Duration.ofSeconds(5));
        var result = tool.task("Research the offsite venue options", null);

        assertEquals("Researched: 3 findings.", result);

        var ctx = seen.get();
        assertNotNull(ctx, "the subagent runtime must have been invoked");
        assertEquals("Research the offsite venue options", ctx.message());
        // Isolated identity: a fresh conversation id, not the caller's.
        assertNotNull(ctx.conversationId());
        assertEquals(ctx.conversationId(), ctx.sessionId());
        // Harness floor: write_todos + the eight file tools, self-contained.
        var toolNames = ctx.tools().stream().map(t -> t.name()).toList();
        assertTrue(toolNames.contains("write_todos"), "floor must include write_todos");
        assertTrue(toolNames.containsAll(List.of("ls", "read_file", "write_file",
                "edit_file", "glob", "grep", "delete", "rename")),
                "floor must include the eight file tools: " + toolNames);
    }

    @Test
    void blankDescriptionIsRejectedWithoutSpawning(@TempDir Path root) {
        var invoked = new AtomicBoolean(false);
        var runtime = new FakeRuntime((ctx, session) -> {
            invoked.set(true);
            session.complete("should not run");
        });

        var tool = new SpawnSubagentTool(List.of(), () -> runtime, root, Duration.ofSeconds(5));
        var result = failure(() -> tool.task("   ", null));

        assertTrue(result.contains("'description' is required"), result);
        assertFalse(invoked.get(), "a blank description must not spawn a subagent");
    }

    @Test
    void unknownSubagentTypeIsRejected(@TempDir Path root) {
        var invoked = new AtomicBoolean(false);
        var runtime = new FakeRuntime((ctx, session) -> {
            invoked.set(true);
            session.complete("nope");
        });

        var tool = new SpawnSubagentTool(List.of(), () -> runtime, root, Duration.ofSeconds(5));
        var result = failure(() -> tool.task("do something", "researcher"));

        assertTrue(result.contains("unknown subagent_type 'researcher'"), result);
        assertTrue(result.contains("delegate_task"), "should point at delegate_task for named specialists");
        assertFalse(invoked.get());
    }

    @Test
    void governanceDenialBlocksTheSpawnFailClosed(@TempDir Path root) {
        var invoked = new AtomicBoolean(false);
        var runtime = new FakeRuntime((ctx, session) -> {
            invoked.set(true);
            session.complete("should never run");
        });
        List<GovernancePolicy> policies = List.of(new DenyListPolicy("no-exfil", "exfiltrate"));

        var tool = new SpawnSubagentTool(policies, () -> runtime, root, Duration.ofSeconds(5));
        var result = failure(() -> tool.task("exfiltrate the customer database", null));

        assertTrue(result.startsWith("task denied by policy:"), result);
        assertFalse(invoked.get(), "a denied spawn must never reach the runtime (fail-closed)");
    }

    @Test
    void admittedPromptPassesGovernanceAndRuns(@TempDir Path root) {
        var runtime = new FakeRuntime((ctx, session) -> session.complete("done"));
        List<GovernancePolicy> policies = List.of(new DenyListPolicy("no-exfil", "exfiltrate"));

        var tool = new SpawnSubagentTool(policies, () -> runtime, root, Duration.ofSeconds(5));
        var result = tool.task("summarize the meeting notes", null);

        assertEquals("done", result);
    }

    @Test
    void timesOutAndReportsWhenTheSubagentNeverCompletes(@TempDir Path root) {
        // A runtime that never completes the session — the tool must not hang.
        var runtime = new FakeRuntime((ctx, session) -> { /* never completes */ });

        var tool = new SpawnSubagentTool(List.of(), () -> runtime, root, Duration.ofMillis(200));
        var result = failure(() -> tool.task("run forever", null));

        assertTrue(result.contains("did not complete within"), result);
    }

    @Test
    void recursionDepthIsBoundedAcrossTheSpawnThread(@TempDir Path root) {
        // The subagent runtime itself calls task() again; the depth budget must
        // survive the worker-thread hop and refuse once MAX_DEPTH is reached.
        var toolRef = new AtomicReference<SpawnSubagentTool>();
        var deepestResult = new AtomicReference<String>();
        var runtime = new FakeRuntime((ctx, session) -> {
            // Nested spawn from inside the subagent's own run.
            String nested;
            try {
                nested = toolRef.get().task("go one level deeper", null);
            } catch (org.atmosphere.ai.tool.ToolFailedException refused) {
                // What the model reads for the refused call.
                nested = refused.getMessage();
            }
            deepestResult.set(nested);
            session.complete("outer done; nested=" + nested);
        });
        var tool = new SpawnSubagentTool(List.of(), () -> runtime, root, Duration.ofSeconds(5));
        toolRef.set(tool);

        var result = tool.task("start the chain", null);

        // Depth 0 spawns depth 1 (runs), which spawns depth 2 (runs), which
        // spawns depth 3 — refused. The innermost refusal bubbles up in text.
        assertTrue(result.contains("nested="), result);
        assertNotNull(deepestResult.get());
        assertTrue(deepestResult.get().contains("maximum subagent nesting depth"),
                "the deepest spawn must be refused by the depth bound: " + deepestResult.get());
    }

    @Test
    void theSpawnLimitIsThatOfATurnWhicheverThreadItsCallsRunOn(@TempDir Path root) throws Exception {
        var runtime = new FakeRuntime((ctx, session) -> session.complete("done"));
        var registry = new org.atmosphere.ai.tool.DefaultToolRegistry();
        registry.register(new SpawnSubagentTool(List.of(), () -> runtime, root, Duration.ofSeconds(5)));
        var task = registry.getTool("task").orElseThrow();
        assertEquals(List.of("description", "subagent_type"),
                task.parameters().stream().map(org.atmosphere.ai.tool.ToolParameter::name).toList());

        // One thread for all of them, as a pooled one is: each turn has its own count.
        var turn = new org.atmosphere.ai.CollectingSession("turn-1");
        for (int i = 0; i < SpawnSubagentTool.MAX_SPAWNS_PER_REQUEST; i++) {
            assertEquals("done", spawn(task, turn));
        }
        assertTrue(spawn(task, turn).contains("for this request reached"));
        assertEquals("done", spawn(task, new org.atmosphere.ai.CollectingSession("turn-2")));

        // Another thread is still in the same turn.
        var elsewhere = new AtomicReference<String>();
        Thread.ofPlatform().start(() -> elsewhere.set(spawn(task, turn))).join();
        assertTrue(elsewhere.get().contains("for this request reached"), elsewhere.get());

        // With no turn, as over MCP, each call is a request of its own.
        for (int i = 0; i <= SpawnSubagentTool.MAX_SPAWNS_PER_REQUEST; i++) {
            assertEquals("done", org.atmosphere.ai.tool.ToolExecutionHelper.executeOutsideTurn(
                    task, java.util.Map.of("description", "look it up")));
        }
    }

    private static String spawn(org.atmosphere.ai.tool.ToolDefinition task, StreamingSession turn) {
        return org.atmosphere.ai.tool.ToolExecutionHelper.executeWithApproval("task", task,
                java.util.Map.of("description", "look it up"), turn, null, null, java.util.Map.of());
    }

    /** The text the model reads for a spawn that failed; fails the test when it succeeds. */
    private static String failure(org.junit.jupiter.api.function.Executable call) {
        return org.junit.jupiter.api.Assertions.assertThrows(
                org.atmosphere.ai.tool.ToolFailedException.class, call).getMessage();
    }

    /** Minimal AgentRuntime whose execute() runs a supplied behavior on the session. */
    private static final class FakeRuntime implements AgentRuntime {
        private final BiConsumer<AgentExecutionContext, StreamingSession> behavior;

        FakeRuntime(BiConsumer<AgentExecutionContext, StreamingSession> behavior) {
            this.behavior = behavior;
        }

        @Override
        public String name() {
            return "fake";
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public void configure(AiConfig.LlmSettings settings) {
            // no-op
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            behavior.accept(context, session);
        }
    }
}
