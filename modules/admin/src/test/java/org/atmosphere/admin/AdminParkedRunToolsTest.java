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
package org.atmosphere.admin;

import org.atmosphere.ai.ExecutionHandle;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.RunEventReplayBuffer;
import org.atmosphere.ai.resume.RunRegistries;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.mcp.registry.McpRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The parked-run admin tools read and act on the application the admin
 * serves, behind its authorizer: a denied call is refused and audited for
 * each of them, the list shows a run held parked, a run's output is returned
 * within its bound, and a cancel of a run that is not parked changes nothing.
 * The cancel of a parked run itself is pinned end to end in the AI module
 * ({@code ParkCancelAndGiveUpTest}).
 */
class AdminParkedRunToolsTest {

    private AtmosphereFramework framework;
    private AtmosphereAdmin admin;
    private McpRegistry registry;

    @BeforeEach
    void setUp() {
        framework = new AtmosphereFramework();
        admin = new AtmosphereAdmin(framework, 100);
        registry = new McpRegistry();
    }

    @AfterEach
    void tearDown() {
        RunRegistries.of(framework.getAtmosphereConfig()).clear();
    }

    // The MCP tool handler returns its result untyped; these tools all return a JSON object map.
    @SuppressWarnings("unchecked")
    private Map<String, Object> call(String tool, Map<String, Object> args, String principal) throws Exception {
        var handler = (McpRegistry.IdentityAwareToolHandler) registry.tools().get(tool).handler();
        return (Map<String, Object>) handler.execute(args, principal);
    }

    @Test
    void everyParkedRunToolIsRefusedAndAuditedWhenTheAuthorizerDenies() throws Exception {
        new AdminMcpBridge(admin, registry, ControlAuthorizer.DENY_ALL).registerWriteTools();
        DurableRuns.of(framework.getAtmosphereConfig()).parkedRuns().reserve("run-1", "/ai", null);

        assertEquals("unauthorized", call("atmosphere_list_parked_runs", Map.of(), "mallory").get("error"));
        assertEquals("unauthorized", call("atmosphere_run_output", Map.of("runId", "run-1"), "mallory").get("error"));
        assertEquals("unauthorized",
                call("atmosphere_cancel_parked_run", Map.of("runId", "run-1"), "mallory").get("error"));

        var actions = admin.auditLog().entries().stream().map(e -> e.action()).toList();
        assertEquals(3, actions.size(), actions.toString());
        assertTrue(actions.containsAll(List.of("list_parked_runs.denied", "run_output.denied",
                "cancel_parked_run.denied")), actions.toString());
        assertTrue(admin.auditLog().entries().stream().noneMatch(e -> e.success()));
        assertTrue(DurableRuns.of(framework.getAtmosphereConfig()).parkedRuns().holds("run-1"), "nothing changed");
    }

    @Test
    void theDefaultAuthorizerRefusesAnAnonymousCaller() throws Exception {
        new AdminMcpBridge(admin, registry, ControlAuthorizer.REQUIRE_PRINCIPAL).registerWriteTools();
        assertEquals("unauthorized", call("atmosphere_list_parked_runs", Map.of(), null).get("error"));
        assertEquals("unauthorized", call("atmosphere_cancel_parked_run", Map.of("runId", "r"), null).get("error"));
    }

    @Test
    void theListShowsARunHeldParked() throws Exception {
        new AdminMcpBridge(admin, registry, ControlAuthorizer.ALLOW_ALL).registerWriteTools();
        var parked = DurableRuns.of(framework.getAtmosphereConfig()).parkedRuns();
        assertTrue(parked.reserve("run-1", "/ai/chat", "conn-1"));
        var deadline = Instant.parse("2030-01-01T00:00:00Z");
        assertTrue(parked.question("run-1", "hin_000000000000000000000001", deadline));
        parked.parked("run-1");

        var result = call("atmosphere_list_parked_runs", Map.of(), "operator");

        var runs = (List<?>) result.get("runs");
        assertEquals(1, runs.size(), result.toString());
        var row = (Map<?, ?>) runs.get(0);
        assertEquals("run-1", row.get("runId"));
        assertEquals("PARKED", row.get("state"));
        assertEquals("/ai/chat", row.get("endpoint"));
        assertEquals("hin_000000000000000000000001", row.get("requestId"));
        assertEquals(deadline.toString(), row.get("deadline"));
        assertFalse(row.containsKey("memoryKey"), "the connection the run's memory is kept for is not listed");
        assertEquals(false, result.get("parkingEnabled"), "no park timers installed: parking is off");
    }

    @Test
    void aRunsOutputIsReturnedWithinItsBound() throws Exception {
        new AdminMcpBridge(admin, registry, ControlAuthorizer.ALLOW_ALL).registerWriteTools();
        var buffer = new RunEventReplayBuffer("run-2", 1_000);
        var chunk = "x".repeat(10_000);
        for (int i = 0; i < 20; i++) {
            buffer.capture("streaming-text", chunk);
        }
        RunRegistries.of(framework.getAtmosphereConfig()).register("agent", "alice", "s1",
                ExecutionHandle.completed(), buffer, "run-2");

        var result = call("atmosphere_run_output", Map.of("runId", "run-2"), "operator");

        var events = (List<?>) result.get("events");
        var bytes = 0;
        for (var e : events) {
            var event = (Map<?, ?>) e;
            bytes += ((String) event.get("type")).length()
                    + ((String) event.get("payload")).getBytes(StandardCharsets.UTF_8).length;
        }
        assertTrue(bytes <= AdminMcpBridge.MAX_RUN_OUTPUT_BYTES, "bounded: " + bytes);
        assertEquals(6, events.size(), "as many whole events as fit");
        assertEquals(true, result.get("truncated"));
        assertEquals("no run missing on this node",
                call("atmosphere_run_output", Map.of("runId", "missing"), "operator").get("error"));
        assertTrue(call("atmosphere_run_output", Map.of(), "operator").get("error").toString()
                .startsWith("invalid argument"));
    }

    @Test
    void aCancelOfARunThatIsNotParkedChangesNothing() throws Exception {
        new AdminMcpBridge(admin, registry, ControlAuthorizer.ALLOW_ALL).registerWriteTools();

        var result = call("atmosphere_cancel_parked_run", Map.of("runId", "run-3"), "operator");

        assertEquals("NOT_PARKED", result.get("status"));
        var entry = admin.auditLog().entries().getFirst();
        assertEquals("cancel_parked_run", entry.action());
        assertEquals("run-3", entry.target());
        assertFalse(entry.success());
    }

    @Test
    void aCancelOfAParkedRunRecordsItFailedAndIsAuditedAsDone() throws Exception {
        new AdminMcpBridge(admin, registry, ControlAuthorizer.ALLOW_ALL).registerWriteTools();
        var journal = new org.atmosphere.ai.resume.InMemoryEffectJournal();
        var runs = DurableRuns.of(framework.getAtmosphereConfig());
        var spine = new org.atmosphere.ai.resume.DurableRunSpine(journal,
                new org.atmosphere.ai.resume.DurableRunConfig(true, java.time.Duration.ofMinutes(1), false), "node");
        runs.install(spine);
        try {
            // What a run parked on a question left in the journal.
            var step = org.atmosphere.ai.resume.EffectKeys.humanInput("run-4", "confirm", "alice", 0);
            journal.appendPending("run-4", org.atmosphere.ai.resume.EffectKind.HUMAN_INPUT, step, "question");
            var park = org.atmosphere.ai.resume.EffectKeys.humanInputPark(step);
            journal.appendPending("run-4", org.atmosphere.ai.resume.EffectKind.HUMAN_INPUT, park, "park");
            journal.commit("run-4", park, new org.atmosphere.ai.resume.ParkRecord("hin_000000000000000000000004",
                    Instant.now().plusSeconds(600)).encode());

            var result = call("atmosphere_cancel_parked_run", Map.of("runId", "run-4"), "operator");

            assertEquals("CANCELLED", result.get("status"));
            var question = journal.fold("run-4").stream().filter(e -> e.idempotencyKey().equals(step))
                    .findFirst().orElseThrow();
            assertEquals(org.atmosphere.ai.resume.EffectStatus.FAILED, question.status(),
                    "the question is recorded failed, not answered");
            assertFalse(runs.parkedInJournal("run-4"), "nothing is parked on it any more");
            assertTrue(journal.claimLease("run-4", "probe", java.time.Duration.ofMinutes(1)),
                    "its lease was given back");
            var entry = admin.auditLog().entries().getFirst();
            assertEquals("cancel_parked_run", entry.action());
            assertTrue(entry.success());
            assertEquals("NOT_PARKED",
                    call("atmosphere_cancel_parked_run", Map.of("runId", "run-4"), "operator").get("status"),
                    "cancelled once");
        } finally {
            runs.uninstall(spine);
        }
    }
}
