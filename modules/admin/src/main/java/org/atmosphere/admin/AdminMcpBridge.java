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

import org.atmosphere.auth.TokenValidator;
import org.atmosphere.mcp.registry.McpRegistry;
import org.atmosphere.mcp.registry.McpRegistry.ParamEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/**
 * Registers Atmosphere Admin control plane operations as MCP tools,
 * enabling AI-manages-AI scenarios where an operator agent can inspect
 * and control the fleet.
 *
 * <p>Read tools ({@link #registerReadTools}) describe the application, and most
 * answer any caller. The ones that return recorded content (the audit log, the
 * coordination journal, A2A tasks) are gated by a {@link ControlAuthorizer} of
 * their own, as the HTTP reads of the same content are gated. Write tools
 * ({@link #registerWriteTools}) are gated by the {@link ControlAuthorizer}. A
 * bridge given a required role asks a caller the container authenticated for it
 * before either authorizer, and a caller an Atmosphere token authenticated when
 * the bridge is told not to exempt it.</p>
 *
 * @since 4.0
 */
public final class AdminMcpBridge {

    private static final Logger logger = LoggerFactory.getLogger(AdminMcpBridge.class);

    private final AtmosphereAdmin admin;
    private final McpRegistry registry;
    private final ControlAuthorizer authorizer;
    private final ControlAuthorizer contentReadAuthorizer;
    private final Supplier<String> requiredRole;
    private final BiPredicate<TokenValidator, String> tokenExemption;

    /** A bridge whose write tools and content reads are gated by one authorizer. */
    public AdminMcpBridge(AtmosphereAdmin admin, McpRegistry registry,
                           ControlAuthorizer authorizer) {
        this(admin, registry, authorizer, authorizer);
    }

    /**
     * @param admin                 the admin of the application to expose
     * @param registry              where the tools are registered
     * @param authorizer            gates the write tools
     * @param contentReadAuthorizer gates the read tools that return recorded
     *                              content: {@code atmosphere_audit_log}
     *                              (action {@code read_audit_log}),
     *                              {@code atmosphere_query_journal}
     *                              ({@code query_journal}) and
     *                              {@code atmosphere_list_tasks}
     *                              ({@code list_tasks})
     */
    public AdminMcpBridge(AtmosphereAdmin admin, McpRegistry registry,
                           ControlAuthorizer authorizer, ControlAuthorizer contentReadAuthorizer) {
        this(admin, registry, authorizer, contentReadAuthorizer, () -> null);
    }

    /**
     * A bridge that asks no caller an Atmosphere token authenticated for the role.
     *
     * @param admin                 the admin of the application to expose
     * @param registry              where the tools are registered
     * @param authorizer            gates the write tools
     * @param contentReadAuthorizer gates the read tools that return recorded
     *                              content
     * @param requiredRole          the role a caller the container
     *                              authenticated needs for the tools the two
     *                              authorizers gate, asked before them; read on
     *                              each call, {@code null} or blank for none
     */
    public AdminMcpBridge(AtmosphereAdmin admin, McpRegistry registry,
                           ControlAuthorizer authorizer, ControlAuthorizer contentReadAuthorizer,
                           Supplier<String> requiredRole) {
        this(admin, registry, authorizer, contentReadAuthorizer, requiredRole, (validator, token) -> true);
    }

    /**
     * @param admin                 the admin of the application to expose
     * @param registry              where the tools are registered
     * @param authorizer            gates the write tools
     * @param contentReadAuthorizer gates the read tools that return recorded
     *                              content
     * @param requiredRole          the role an authenticated caller needs for
     *                              the tools the two authorizers gate, asked
     *                              before them; read on each call, {@code null}
     *                              or blank for none
     * @param tokenExemption        whether a caller an Atmosphere token
     *                              authenticated is not asked for the role; see
     *                              {@link McpRegistry.RoleGatedToolHandler#exemptsTokenCaller}
     *                              for what it is given, {@code null} included
     */
    public AdminMcpBridge(AtmosphereAdmin admin, McpRegistry registry,
                           ControlAuthorizer authorizer, ControlAuthorizer contentReadAuthorizer,
                           Supplier<String> requiredRole, BiPredicate<TokenValidator, String> tokenExemption) {
        this.requiredRole = requiredRole;
        this.tokenExemption = tokenExemption;
        this.admin = admin;
        this.registry = registry;
        this.authorizer = authorizer;
        this.contentReadAuthorizer = contentReadAuthorizer;
    }

    /**
     * Register all read-only MCP tools.
     */
    public void registerReadTools() {
        registry.registerTool("atmosphere_overview",
                "Get system overview: connections, broadcasters, agents, tasks, runtime status",
                args -> admin.overview());

        registry.registerTool("atmosphere_list_broadcasters",
                "List all active Atmosphere broadcasters with ID, class, and resource count",
                args -> admin.framework().listBroadcasters());

        registry.registerTool("atmosphere_list_resources",
                "List all connected resources (WebSocket/SSE clients) with UUID, transport, and status",
                args -> admin.framework().listResources());

        registry.registerTool("atmosphere_list_agents",
                "List all registered @Agent endpoints with name, version, and protocol support",
                args -> admin.agents().listAgents());

        registry.registerTool("atmosphere_agent_sessions",
                "List active sessions for a specific agent",
                List.of(new ParamEntry("name", "Agent name", true, String.class)),
                args -> {
                    var name = (String) args.get("name");
                    return admin.agents().listSessions(name);
                });

        registry.registerTool("atmosphere_list_handlers",
                "List all registered Atmosphere handlers with their URL paths",
                args -> admin.framework().listHandlers());

        registry.registerTool("atmosphere_list_interceptors",
                "List all interceptors in the Atmosphere processing chain",
                args -> admin.framework().listInterceptors());

        registry.registerTool("atmosphere_audit_log",
                "List recent control plane audit log entries",
                List.of(),
                roleGated("read_audit_log", List.of(), (args, principal) ->
                        readContent("read_audit_log", "*", principal, () -> admin.auditLog().entries(100))));

        // Optional subsystem tools
        registerOptionalReadTools();

        logger.info("Atmosphere Admin: registered {} read MCP tools", 8);
    }

    /**
     * {@code tool} with the role the admin asks of a caller the container
     * authenticated, or a token without the exemption, as an HTTP write or gated read asks it. The refusal is
     * recorded as {@code <action>.denied.role}, on the first of
     * {@code targetArguments} the call gives.
     */
    private McpRegistry.RoleGatedToolHandler roleGated(String action, List<String> targetArguments,
                                                       McpRegistry.IdentityAwareToolHandler tool) {
        return new McpRegistry.RoleGatedToolHandler() {
            @Override
            public String requiredRole() {
                return requiredRole.get();
            }

            @Override
            public boolean exemptsTokenCaller(TokenValidator validator, String token) {
                return tokenExemption.test(validator, token);
            }

            @Override
            public Object execute(Map<String, Object> arguments, String principal) throws Exception {
                return tool.execute(arguments, principal);
            }

            @Override
            public Object refuse(Map<String, Object> arguments, String principal, String role) {
                var target = targetArguments.stream().map(arguments::get)
                        .filter(java.util.Objects::nonNull).findFirst().map(Object::toString).orElse("*");
                admin.auditLog().record(principal, action + ".denied.role", target, false,
                        "missing role: " + role);
                return Map.of("error", "Forbidden: caller lacks required role");
            }

            @Override
            public boolean isError(Object result) {
                return result instanceof Map<?, ?> map && map.size() == 1 && map.containsKey("error");
            }
        };
    }

    /**
     * Run a read of recorded content for a caller the content-read authorizer
     * lets through, and record it. A call without a principal is not recorded,
     * refused or not: any client can make such calls, and their entries would
     * push out those of the writes.
     */
    private Object readContent(String action, String target, String principal,
                               java.util.function.Supplier<Object> read) {
        if (!contentReadAuthorizer.authorize(action, target, principal)) {
            logger.debug("Refused MCP content read {} on {}", action, target);
            if (principal != null) {
                admin.auditLog().record(principal, action + ".denied", target, false, null);
            }
            return Map.of("error", "unauthorized");
        }
        var content = read.get();
        if (principal != null) {
            admin.auditLog().record(principal, action, target, true, null);
        }
        return content;
    }

    /**
     * Register write MCP tools (destructive operations, gated by authorizer).
     */
    public void registerWriteTools() {
        // Each write tool reads the authenticated MCP caller's principal from
        // the identity-aware 2-arg ToolHandler contract — passing it straight
        // through to ControlAuthorizer.authorize so the default
        // REQUIRE_PRINCIPAL gate actually fires. The earlier null-principal
        // form either permanently denied every call (under REQUIRE_PRINCIPAL)
        // or opened every call (under ALLOW_ALL) depending on wiring.
        registry.registerTool("atmosphere_broadcast",
                "Broadcast a message to all subscribers of a specific broadcaster",
                List.of(
                        new ParamEntry("broadcasterId", "Target broadcaster ID", true, String.class),
                        new ParamEntry("message", "Message to broadcast", true, String.class)),
                roleGated("broadcast", List.of("broadcasterId"), (args, principal) -> {
                    var id = (String) args.get("broadcasterId");
                    var msg = (String) args.get("message");
                    if (!authorizer.authorize("broadcast", id, principal)) {
                        admin.auditLog().record(principal, "broadcast.denied", id, false, null);
                        return Map.of("error", "unauthorized");
                    }
                    var success = admin.framework().broadcast(id, msg);
                    admin.auditLog().record(principal, "broadcast", id, success, msg);
                    return Map.of("success", success);
                }));

        registry.registerTool("atmosphere_disconnect_resource",
                "Disconnect a specific client by resource UUID",
                List.of(new ParamEntry("uuid", "Resource UUID to disconnect", true, String.class)),
                roleGated("disconnect", List.of("uuid"), (args, principal) -> {
                    var uuid = (String) args.get("uuid");
                    if (!authorizer.authorize("disconnect", uuid, principal)) {
                        admin.auditLog().record(principal, "disconnect.denied", uuid, false, null);
                        return Map.of("error", "unauthorized");
                    }
                    var success = admin.framework().disconnectResource(uuid);
                    admin.auditLog().record(principal, "disconnect", uuid, success, null);
                    return Map.of("success", success);
                }));

        registry.registerTool("atmosphere_destroy_broadcaster",
                "Destroy a broadcaster and disconnect all its subscribers",
                List.of(new ParamEntry("broadcasterId", "Broadcaster ID to destroy", true, String.class)),
                roleGated("destroy_broadcaster", List.of("broadcasterId"), (args, principal) -> {
                    var id = (String) args.get("broadcasterId");
                    if (!authorizer.authorize("destroy_broadcaster", id, principal)) {
                        admin.auditLog().record(principal, "destroy_broadcaster.denied",
                                id, false, null);
                        return Map.of("error", "unauthorized");
                    }
                    var success = admin.framework().destroyBroadcaster(id);
                    admin.auditLog().record(principal, "destroy_broadcaster", id, success, null);
                    return Map.of("success", success);
                }));

        registry.registerTool("atmosphere_cancel_task",
                "Cancel an in-flight A2A task",
                List.of(new ParamEntry("taskId", "Task ID to cancel", true, String.class)),
                roleGated("cancel_task", List.of("taskId"), (args, principal) -> {
                    var taskId = (String) args.get("taskId");
                    if (!authorizer.authorize("cancel_task", taskId, principal)) {
                        admin.auditLog().record(principal, "cancel_task.denied",
                                taskId, false, null);
                        return Map.of("error", "unauthorized");
                    }
                    var controller = admin.<org.atmosphere.admin.a2a.TaskController>taskController();
                    if (controller == null) {
                        return Map.of("error", "A2A module not available");
                    }
                    var success = controller.cancelTask(taskId);
                    admin.auditLog().record(principal, "cancel_task", taskId, success, null);
                    return Map.of("success", success);
                }));

        registry.registerTool("atmosphere_resume_run",
                "Re-drive a crashed durable agent run from its journal (admin-authorized)",
                List.of(new ParamEntry("runId", "Run ID to re-drive", true, String.class)),
                roleGated("resume_run", List.of("runId"), (args, principal) -> {
                    var runId = (String) args.get("runId");
                    if (!authorizer.authorize("resume_run", runId, principal)) {
                        admin.auditLog().record(principal, "resume_run.denied", runId, false, null);
                        return Map.of("error", "unauthorized");
                    }
                    // The run is re-driven through the spine and endpoints of the
                    // application this admin serves, never another's.
                    var framework = admin.atmosphereFramework();
                    var application = framework != null ? framework.getAtmosphereConfig() : null;
                    var runs = application != null
                            ? org.atmosphere.ai.resume.DurableRuns.of(application) : null;
                    var spine = runs != null ? runs.spine() : org.atmosphere.ai.resume.DurableRunSpineHolder.get();
                    if (!spine.enabled()) {
                        return Map.of("error", "durable runs are not enabled");
                    }
                    var session = new org.atmosphere.ai.resume.CapturingRunSession(runId);
                    var resumer = runs != null ? runs.resumer()
                            : new org.atmosphere.ai.resume.DurableRunResumer(spine);
                    var status = resumer.resumeAsAdmin(runId, session);
                    var success = status == org.atmosphere.ai.resume.DurableRunResumer.Status.RESUMED;
                    admin.auditLog().record(principal, "resume_run", runId, success, status.name());
                    return Map.of("status", status.name(), "output", session.text());
                }));

        // Session tape read tool — optional AI module, registered like the
        // other optional-module tools.
        registerTapeReadTool();

        // Parked-run tools — optional AI module, gated like the tape tool.
        var parkedRunTools = registerParkedRunTools();

        logger.info("Atmosphere Admin: registered {} write MCP tools (authorizer-gated){}", 5 + (parkedRunTools ? 1 : 0),
                parkedRunTools ? ", and 2 parked-run read tools gated the same way" : "");
    }

    /** The most of a run's output {@code atmosphere_run_output} returns, in UTF-8 bytes. */
    static final int MAX_RUN_OUTPUT_BYTES = 64 * 1024;

    /**
     * Register the tools over the runs of this admin's application parked on
     * a human's question: {@code atmosphere_list_parked_runs} and
     * {@code atmosphere_run_output}, which read, and
     * {@code atmosphere_cancel_parked_run}, which ends a parked run as
     * cancelled. All three are on the authorizer-gated surface (default deny,
     * Correctness Invariant #6): a parked run's question and output are the
     * run owner's, not the fleet's. Each reads the application this admin
     * serves ({@code DurableRuns.of(config)}, {@code RunRegistries.of(config)}),
     * never a process-wide default, and reports an application with no
     * framework or no durable runs as such. Skipped when the optional AI module
     * is not on the classpath; AI types appear only inside handler bodies.
     *
     * @return whether the tools were registered
     */
    private boolean registerParkedRunTools() {
        try {
            Class.forName("org.atmosphere.ai.resume.ParkWakes");
        } catch (ClassNotFoundException e) {
            logger.trace("Could not register parked-run MCP tools", e);
            return false;
        }

        registry.registerTool("atmosphere_list_parked_runs",
                "List the runs of this application held on this node while parked on a human's question: "
                        + "run id, state, endpoint, question request id and deadline",
                List.of(),
                roleGated("list_parked_runs", List.of(), (args, principal) -> {
                    if (!authorizer.authorize("list_parked_runs", "*", principal)) {
                        admin.auditLog().record(principal, "list_parked_runs.denied", "*", false, null);
                        return Map.of("error", "unauthorized");
                    }
                    var application = application();
                    if (application == null) {
                        return Map.of("error", "no application");
                    }
                    var runs = org.atmosphere.ai.resume.DurableRuns.of(application);
                    var rows = new java.util.ArrayList<Map<String, Object>>();
                    for (var parked : runs.parkWakes().list()) {
                        // The parked record has nullable fields (Map.of rejects nulls).
                        var row = new java.util.LinkedHashMap<String, Object>();
                        row.put("runId", parked.runId());
                        row.put("state", parked.state().name());
                        row.put("endpoint", parked.endpointPath());
                        row.put("requestId", parked.requestId());
                        row.put("deadline", parked.deadline() != null ? parked.deadline().toString() : null);
                        rows.add(row);
                    }
                    admin.auditLog().record(principal, "list_parked_runs", "*", true, "runs=" + rows.size());
                    return Map.of("parkingEnabled", runs.parkingAvailable(), "runs", rows);
                }));

        registry.registerTool("atmosphere_run_output",
                "Read what a run of this application sent, from its replay buffer on this node, "
                        + "at most " + MAX_RUN_OUTPUT_BYTES + " bytes",
                List.of(new ParamEntry("runId", "Run ID to read", true, String.class)),
                roleGated("run_output", List.of("runId"), (args, principal) -> {
                    var runId = (String) args.get("runId");
                    if (runId == null || runId.isBlank()) {
                        return Map.of("error", "invalid argument: runId is required");
                    }
                    if (!authorizer.authorize("run_output", runId, principal)) {
                        admin.auditLog().record(principal, "run_output.denied", runId, false, null);
                        return Map.of("error", "unauthorized");
                    }
                    var application = application();
                    if (application == null) {
                        return Map.of("error", "no application");
                    }
                    var run = org.atmosphere.ai.resume.RunRegistries.of(application).lookupReplayable(runId);
                    if (run.isEmpty()) {
                        admin.auditLog().record(principal, "run_output", runId, false, "not found");
                        return Map.of("error", "no run " + runId + " on this node");
                    }
                    var buffer = run.get().replayBuffer();
                    var events = new java.util.ArrayList<Map<String, Object>>();
                    var bytes = 0;
                    var truncated = false;
                    for (var event : buffer.snapshot()) {
                        var payload = event.payload() != null ? event.payload() : "";
                        var size = event.type().length()
                                + payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                        if (bytes + size > MAX_RUN_OUTPUT_BYTES) {
                            truncated = true;
                            break;
                        }
                        bytes += size;
                        events.add(Map.of("seq", event.sequence(), "type", event.type(), "payload", payload));
                    }
                    var result = new java.util.LinkedHashMap<String, Object>();
                    result.put("runId", runId);
                    result.put("done", run.get().isDone());
                    result.put("parkedOn", buffer.parkedOn());
                    result.put("events", events);
                    result.put("truncated", truncated);
                    admin.auditLog().record(principal, "run_output", runId, true,
                            "events=" + events.size() + (truncated ? ", truncated" : ""));
                    return result;
                }));

        registry.registerTool("atmosphere_cancel_parked_run",
                "End a run of this application parked on a human's question as cancelled: its question "
                        + "and the run are recorded failed, its client is sent a cancelled frame",
                List.of(new ParamEntry("runId", "Parked run ID to cancel", true, String.class)),
                roleGated("cancel_parked_run", List.of("runId"), (args, principal) -> {
                    var runId = (String) args.get("runId");
                    if (runId == null || runId.isBlank()) {
                        return Map.of("error", "invalid argument: runId is required");
                    }
                    if (!authorizer.authorize("cancel_parked_run", runId, principal)) {
                        admin.auditLog().record(principal, "cancel_parked_run.denied", runId, false, null);
                        return Map.of("error", "unauthorized");
                    }
                    var application = application();
                    if (application == null) {
                        return Map.of("error", "no application");
                    }
                    var outcome = org.atmosphere.ai.resume.DurableRuns.of(application).parkWakes().cancel(runId);
                    var success = outcome == org.atmosphere.ai.resume.ParkWakes.CancelOutcome.CANCELLED;
                    admin.auditLog().record(principal, "cancel_parked_run", runId, success, outcome.name());
                    return Map.of("status", outcome.name());
                }));

        logger.debug("Atmosphere Admin: registered 3 parked-run MCP tools (authorizer-gated)");
        return true;
    }

    /** The configuration of the application this admin serves, {@code null} without a framework. */
    private org.atmosphere.cpr.AtmosphereConfig application() {
        var framework = admin.atmosphereFramework();
        return framework != null ? framework.getAtmosphereConfig() : null;
    }

    /**
     * Register the {@code atmosphere_read_tape} tool. The tool is read-only,
     * but tape content is recorded pre-redaction, so it stays on the
     * authorizer-gated surface (default deny — Correctness Invariant #6)
     * rather than the ALLOW_ALL read surface. The store is resolved at call
     * time from the AI module's {@code TapeSupport} holder; when no tape is
     * installed the tool reports it as disabled (runtime truth — Correctness
     * Invariant #5). Registration is skipped when the optional AI module is
     * not on the classpath. AI types appear only inside handler bodies, never
     * in method signatures, so reflecting over this class without the AI
     * module present cannot trigger a {@code NoClassDefFoundError}.
     */
    private void registerTapeReadTool() {
        try {
            Class.forName("org.atmosphere.ai.tape.TapeSupport");
        } catch (ClassNotFoundException e) {
            logger.trace("Could not register tape MCP tool", e);
            return;
        }

        registry.registerTool("atmosphere_read_tape",
                "Read the session tape: list recorded AI runs by tapeId/status, or cursor-read "
                        + "one run's steps with (runId, fromSeq, max)",
                List.of(
                        new ParamEntry("runId", "Run ID to read steps from (omit to list runs)",
                                false, String.class),
                        new ParamEntry("fromSeq", "First step sequence number to read (default 0)",
                                false, String.class),
                        new ParamEntry("max", "Max steps to return; <= 0 for no cap (default 100)",
                                false, String.class),
                        new ParamEntry("tapeId", "Filter runs by conversation tape ID",
                                false, String.class),
                        new ParamEntry("status", "Filter runs by status: OPEN, COMPLETED, ERROR, "
                                + "CANCELLED or ABANDONED", false, String.class),
                        new ParamEntry("limit", "Max runs to list (default 50)",
                                false, String.class)),
                roleGated("read_tape", List.of("runId", "tapeId"), (args, principal) -> {
                    var runId = (String) args.get("runId");
                    var tapeId = (String) args.get("tapeId");
                    var target = runId != null ? runId : (tapeId != null ? tapeId : "*");
                    if (!authorizer.authorize("read_tape", target, principal)) {
                        admin.auditLog().record(principal, "read_tape.denied", target, false, null);
                        return Map.of("error", "unauthorized");
                    }
                    var store = org.atmosphere.ai.tape.TapeSupport.installedStore();
                    if (store.isEmpty()) {
                        return Map.of("error", "session tape is not enabled");
                    }
                    try {
                        if (runId != null) {
                            var fromSeqStr = (String) args.get("fromSeq");
                            var maxStr = (String) args.get("max");
                            long fromSeq = fromSeqStr != null ? Long.parseLong(fromSeqStr) : 0L;
                            int max = maxStr != null ? Integer.parseInt(maxStr) : 100;
                            var steps = store.get().readSteps(runId, fromSeq, max);
                            var stepList = new java.util.ArrayList<Map<String, Object>>(steps.size());
                            long nextSeq = fromSeq;
                            for (var step : steps) {
                                stepList.add(Map.of(
                                        "seq", step.seq(),
                                        "kind", step.kind(),
                                        "payload", step.payload(),
                                        "ts", step.ts()));
                                nextSeq = step.seq() + 1;
                            }
                            admin.auditLog().record(principal, "read_tape", runId, true,
                                    "steps=" + stepList.size());
                            return Map.of("runId", runId, "steps", stepList, "nextSeq", nextSeq);
                        }
                        var statusStr = (String) args.get("status");
                        var limitStr = (String) args.get("limit");
                        var status = statusStr != null
                                ? org.atmosphere.ai.tape.TapeStatus.valueOf(
                                        statusStr.trim().toUpperCase(java.util.Locale.ROOT))
                                : null;
                        int limit = limitStr != null ? Integer.parseInt(limitStr) : 50;
                        var runs = store.get().listRuns(
                                new org.atmosphere.ai.tape.TapeQuery(tapeId, status, limit));
                        var runList = new java.util.ArrayList<Map<String, Object>>(runs.size());
                        for (var run : runs) {
                            // TapeRun has nullable fields (Map.of rejects nulls).
                            var row = new java.util.LinkedHashMap<String, Object>();
                            row.put("runId", run.runId());
                            row.put("tapeId", run.tapeId());
                            row.put("sessionId", run.sessionId());
                            row.put("resourceUuid", run.resourceUuid());
                            row.put("userId", run.userId());
                            row.put("endpoint", run.endpoint());
                            row.put("model", run.model());
                            row.put("runtimeName", run.runtimeName());
                            row.put("startedAt", run.startedAt());
                            row.put("status", run.status().name());
                            row.put("endedAt", run.endedAt());
                            row.put("stepCount", run.stepCount());
                            row.put("droppedSteps", run.droppedSteps());
                            row.put("truncated", run.truncated());
                            row.put("parentRunId", run.parentRunId());
                            runList.add(row);
                        }
                        admin.auditLog().record(principal, "read_tape", target, true,
                                "runs=" + runList.size());
                        return Map.of("runs", runList);
                    } catch (IllegalArgumentException e) {
                        // Malformed cursor number or unknown status — caller
                        // input, reported as such (Correctness Invariant #4).
                        return Map.of("error", "invalid argument: " + e.getMessage());
                    }
                }));

        logger.debug("Atmosphere Admin: registered tape read MCP tool (authorizer-gated)");
    }

    @SuppressWarnings("unchecked")
    private void registerOptionalReadTools() {
        // Coordinator tools
        var coordinator = admin.coordinatorController();
        if (coordinator != null) {
            try {
                var listMethod = coordinator.getClass().getMethod("listCoordinators");
                registry.registerTool("atmosphere_list_coordinators",
                        "List all coordinator fleets with agent counts",
                        args -> {
                            try {
                                return (List<Map<String, Object>>) listMethod.invoke(coordinator);
                            } catch (Exception e) {
                                return List.of();
                            }
                        });

                var queryMethod = coordinator.getClass().getMethod(
                        "queryJournal", String.class, String.class,
                        java.time.Instant.class, java.time.Instant.class, int.class);
                registry.registerTool("atmosphere_query_journal",
                        "Query the coordination journal for agent dispatch events",
                        List.of(
                                new ParamEntry("coordinationId", "Filter by coordination ID", false, String.class),
                                new ParamEntry("agent", "Filter by agent name", false, String.class),
                                new ParamEntry("limit", "Max results (default 50)", false, String.class)),
                        roleGated("query_journal", List.of("coordinationId"), (args, principal) -> {
                            var coordId = (String) args.get("coordinationId");
                            return readContent("query_journal", coordId != null ? coordId : "*", principal, () -> {
                                try {
                                    var agent = (String) args.get("agent");
                                    var limitStr = (String) args.get("limit");
                                    int limit = limitStr != null ? Integer.parseInt(limitStr) : 50;
                                    return queryMethod.invoke(coordinator, coordId, agent, null, null, limit);
                                } catch (Exception e) {
                                    logger.debug("atmosphere_query_journal failed", e);
                                    return List.of();
                                }
                            });
                        }));
            } catch (NoSuchMethodException e) {
                logger.trace("Could not register coordinator MCP tools", e);
            }
        }

        // Task tools
        var taskCtrl = admin.taskController();
        if (taskCtrl != null) {
            try {
                var listMethod = taskCtrl.getClass().getMethod("listTasks", String.class);
                registry.registerTool("atmosphere_list_tasks",
                        "List A2A tasks, optionally filtered by context ID",
                        List.of(new ParamEntry("contextId", "Filter by context ID", false, String.class)),
                        roleGated("list_tasks", List.of("contextId"), (args, principal) -> {
                            var contextId = (String) args.get("contextId");
                            return readContent("list_tasks", contextId != null ? contextId : "*", principal, () -> {
                                try {
                                    return listMethod.invoke(taskCtrl, contextId);
                                } catch (Exception e) {
                                    logger.debug("atmosphere_list_tasks failed", e);
                                    return List.of();
                                }
                            });
                        }));
            } catch (NoSuchMethodException e) {
                logger.trace("Could not register task MCP tools", e);
            }
        }

        // AI runtime tools
        var aiCtrl = admin.aiRuntimeController();
        if (aiCtrl != null) {
            try {
                var listMethod = aiCtrl.getClass().getMethod("listRuntimes");
                registry.registerTool("atmosphere_list_runtimes",
                        "List available AI runtimes with capabilities",
                        args -> {
                            try {
                                return (List<Map<String, Object>>) listMethod.invoke(aiCtrl);
                            } catch (Exception e) {
                                return List.of();
                            }
                        });

                var metricsMethod = aiCtrl.getClass().getMethod("getActiveRuntime");
                registry.registerTool("atmosphere_ai_metrics",
                        "Get the active AI runtime and its capabilities",
                        args -> {
                            try {
                                return (Map<String, Object>) metricsMethod.invoke(aiCtrl);
                            } catch (Exception e) {
                                return Map.of();
                            }
                        });
            } catch (NoSuchMethodException e) {
                logger.trace("Could not register AI MCP tools", e);
            }
        }

        // MCP registry tools
        var mcpCtrl = admin.mcpController();
        if (mcpCtrl != null) {
            try {
                var toolsMethod = mcpCtrl.getClass().getMethod("listTools");
                registry.registerTool("atmosphere_list_mcp_tools",
                        "List all registered MCP tools with descriptions and parameters",
                        args -> {
                            try {
                                return (List<Map<String, Object>>) toolsMethod.invoke(mcpCtrl);
                            } catch (Exception e) {
                                return List.of();
                            }
                        });
            } catch (NoSuchMethodException e) {
                logger.trace("Could not register MCP registry tools", e);
            }
        }

        // Verifier tools (static plan-and-verify "Guardians" stack). All three
        // are read-only: summary/examples describe the active chain, and the
        // check tool routes to VerifierController.dryCheck — it plans and
        // verifies a goal but NEVER executes it, so no tool fires from an MCP
        // read call. The mutating path (VerifierController.check, which runs a
        // clean plan) stays behind the admin write gate and is intentionally
        // not bridged here (Correctness Invariant #6).
        var verifierCtrl = admin.verifierController();
        if (verifierCtrl != null) {
            try {
                var summaryMethod = verifierCtrl.getClass().getMethod("summary");
                registry.registerTool("atmosphere_verifier_summary",
                        "Describe the active static plan-and-verify chain: verifier names, "
                                + "the resolved SMT solver, and the declarative policy "
                                + "(allowlist, taint rules, numeric invariants)",
                        args -> {
                            try {
                                return (Map<String, Object>) summaryMethod.invoke(verifierCtrl);
                            } catch (Exception e) {
                                logger.trace("atmosphere_verifier_summary invocation failed", e);
                                return Map.of();
                            }
                        });

                var examplesMethod = verifierCtrl.getClass().getMethod("examples");
                registry.registerTool("atmosphere_verifier_examples",
                        "List the example goals this deployment ships for the verifier",
                        args -> {
                            try {
                                return (List<Map<String, Object>>) examplesMethod.invoke(verifierCtrl);
                            } catch (Exception e) {
                                logger.trace("atmosphere_verifier_examples invocation failed", e);
                                return List.of();
                            }
                        });

                var dryCheckMethod = verifierCtrl.getClass().getMethod("dryCheck", String.class);
                registry.registerTool("atmosphere_verifier_check",
                        "Plan a goal and run every verifier over the resulting plan WITHOUT "
                                + "executing it. Returns the plan AST, per-verifier pass/fail "
                                + "verdicts, and the merged violations (status verified|refused). "
                                + "Read-only: no tool fires",
                        List.of(new ParamEntry("goal",
                                "The natural-language goal to plan and verify", true, String.class)),
                        args -> {
                            try {
                                return (Map<String, Object>) dryCheckMethod.invoke(
                                        verifierCtrl, args.get("goal"));
                            } catch (Exception e) {
                                logger.trace("atmosphere_verifier_check invocation failed", e);
                                return Map.of("status", "error",
                                        "error", "verifier invocation failed");
                            }
                        });
            } catch (NoSuchMethodException e) {
                logger.trace("Could not register verifier MCP tools", e);
            }
        }
    }
}
