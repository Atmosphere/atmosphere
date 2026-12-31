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

import org.atmosphere.admin.AtmosphereAdmin;
import org.atmosphere.admin.a2a.TaskController;
import org.atmosphere.admin.ai.AiRuntimeController;
import org.atmosphere.admin.coordinator.CoordinatorController;
import org.atmosphere.admin.mcp.McpController;
import org.atmosphere.admin.metrics.MetricsController;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.util.ClassUtils;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * REST controller exposing the Atmosphere Admin control plane read operations.
 * All endpoints are under {@code /api/admin/}.
 *
 * @since 4.0
 */
@AutoConfiguration
@RestController
@RequestMapping("/api/admin")
@ConditionalOnBean(AtmosphereAdmin.class)
public class AtmosphereAdminEndpoint {

    private final AtmosphereAdmin admin;
    private final org.springframework.core.env.Environment env;

    public AtmosphereAdminEndpoint(
            AtmosphereAdmin admin,
            org.springframework.core.env.Environment env) {
        this.admin = admin;
        this.env = env;
    }

    /**
     * Consulted on every mutating call — not cached — so an operator
     * can flip {@code atmosphere.admin.http-write-enabled=false} at
     * runtime (Spring's {@code @RefreshScope} or a live
     * {@code ConfigFileApplicationListener}) and every subsequent
     * write rejects without a restart. Resolved fresh per request; the
     * cost is one environment lookup per guardWrite call — negligible
     * next to the servlet dispatch.
     */
    boolean writeEnabled() {
        return Boolean.parseBoolean(
                env.getProperty("atmosphere.admin.http-write-enabled", "false"));
    }

    /**
     * Authorization gate for every mutating admin REST endpoint. Three
     * layers, evaluated in order:
     * <ol>
     *   <li><strong>Feature flag</strong> —
     *       {@code atmosphere.admin.http-write-enabled} must be {@code true}.
     *       Returns {@code 403} when disabled.</li>
     *   <li><strong>Authenticated principal</strong> — the servlet
     *       {@code HttpServletRequest.getUserPrincipal()} must be non-null
     *       and non-blank. Returns {@code 401} when anonymous.</li>
     *   <li><strong>{@link org.atmosphere.admin.ControlAuthorizer}</strong>
     *       installed on {@link AtmosphereAdmin} — an operator may plug in a
     *       role/scope/tenant check. Returns {@code 403} on deny.</li>
     * </ol>
     *
     * <p>Every decision is recorded in the control audit log so operators see
     * the complete picture: a denied one here, an allowed one by the handler
     * (or the controller it calls) once it has acted.</p>
     *
     * <p>Default deny per Correctness Invariant #6. The earlier
     * feature-flag-only gate let any anonymous caller mutate state once the
     * flag was flipped for machine access — the principal check closes that
     * hole.</p>
     */
    private ResponseEntity<Map<String, Object>> guardWrite(
            HttpServletRequest request, String action, String target) {
        if (!writeEnabled()) {
            admin.auditLog().record(null, action + ".denied.flag", target, false,
                    "atmosphere.admin.http-write-enabled=false");
            return ResponseEntity.status(403).body(Map.of(
                    "error", "Admin write operations disabled",
                    "hint", "Set atmosphere.admin.http-write-enabled=true to enable"));
        }
        // Principal resolution order mirrors AiEndpointHandler:
        //   1. servlet getUserPrincipal() (Spring Security, Jakarta Security)
        //   2. Atmosphere's own AuthInterceptor attribute (token-validated Principal)
        //   3. ai.userId request attribute (framework-set fallback)
        String principalName = null;
        if (request != null) {
            var principal = request.getUserPrincipal();
            if (principal != null && principal.getName() != null
                    && !principal.getName().isBlank()) {
                principalName = principal.getName();
            } else if (request.getAttribute("org.atmosphere.auth.principal")
                    instanceof java.security.Principal attrPrincipal
                    && attrPrincipal.getName() != null
                    && !attrPrincipal.getName().isBlank()) {
                principalName = attrPrincipal.getName();
            } else if (request.getAttribute("ai.userId") instanceof String s
                    && !s.isBlank()) {
                principalName = s;
            }
        }
        if (principalName == null) {
            admin.auditLog().record(null, action + ".denied.anonymous", target, false, null);
            return ResponseEntity.status(401).body(Map.of(
                    "error", "Authentication required for admin write operations"));
        }
        // Opt-in role authorization (atmosphere.admin.required-role), parity
        // with the Quarkus admin extension. When set, a caller authenticated by
        // the servlet security layer (Spring Security / Jakarta Security — e.g. a
        // JWT whose authorities Spring maps onto isUserInRole) must additionally
        // carry that role. The X-Atmosphere-Auth token path (which sets the
        // org.atmosphere.auth.principal attribute when AdminApiAuthFilter wraps
        // the request) and the ai.userId attribute are not role-bearing and stay
        // governed by the ControlAuthorizer below, so the gate fires only for a
        // container-security principal. Default off — existing deployments are
        // unaffected.
        var requiredRole = requiredRole();
        if (requiredRole != null && isContainerSecurityPrincipal(request)
                && !request.isUserInRole(requiredRole)) {
            admin.auditLog().record(principalName, action + ".denied.role", target, false,
                    "missing role: " + requiredRole);
            return ResponseEntity.status(403).body(Map.of(
                    "error", "Forbidden: caller lacks required role"));
        }
        var authorizer = admin.authorizer();
        if (!authorizer.authorize(action, target, principalName)) {
            admin.auditLog().record(principalName, action + ".denied.authz", target, false, null);
            return ResponseEntity.status(403).body(Map.of(
                    "error", "Forbidden"));
        }
        return null;
    }

    /**
     * Resolve the authenticated caller's name using the same order as
     * {@code guardWrite}. Must only be called on a request that already
     * passed guardWrite — so principalName is guaranteed non-null.
     */
    private static String resolvePrincipalName(HttpServletRequest request) {
        var principal = request.getUserPrincipal();
        if (principal != null && principal.getName() != null
                && !principal.getName().isBlank()) {
            return principal.getName();
        }
        if (request.getAttribute("org.atmosphere.auth.principal")
                instanceof java.security.Principal attrPrincipal
                && attrPrincipal.getName() != null) {
            return attrPrincipal.getName();
        }
        if (request.getAttribute("ai.userId") instanceof String s) {
            return s;
        }
        return "unknown";
    }

    /**
     * Resolve the opt-in admin role requirement
     * ({@code atmosphere.admin.required-role}). Returns {@code null} —
     * meaning no role gate — when the property is unset or blank.
     * Consulted per request like {@link #writeEnabled()} so an operator
     * can tighten the gate at runtime without a restart.
     */
    String requiredRole() {
        return AtmosphereAdminAutoConfiguration.requiredRole(env);
    }

    /**
     * True when the request was authenticated by the servlet security
     * layer (Spring Security / Jakarta Security) rather than the
     * Atmosphere {@code X-Atmosphere-Auth} token path. Only the former
     * is role-bearing, so only it is subject to the role gate.
     *
     * <p>The token path is identified by the
     * {@code org.atmosphere.auth.principal} request attribute that
     * {@code AdminApiAuthFilter} sets when it wraps the request — a
     * container-security principal sets {@code getUserPrincipal()} but
     * never that attribute.</p>
     */
    private static boolean isContainerSecurityPrincipal(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        var principal = request.getUserPrincipal();
        if (principal == null || principal.getName() == null
                || principal.getName().isBlank()) {
            return false;
        }
        return request.getAttribute("org.atmosphere.auth.principal") == null;
    }

    // ── System Overview ──

    @GetMapping("/overview")
    public Map<String, Object> overview() {
        return admin.overview();
    }

    // ── Framework ──

    @GetMapping("/broadcasters")
    public List<Map<String, Object>> listBroadcasters() {
        return admin.framework().listBroadcasters();
    }

    @GetMapping("/broadcasters/detail")
    public ResponseEntity<Map<String, Object>> getBroadcaster(@RequestParam("id") String id) {
        return admin.framework().getBroadcaster(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/resources")
    public List<Map<String, Object>> listResources() {
        return admin.framework().listResources();
    }

    @GetMapping("/handlers")
    public List<Map<String, Object>> listHandlers() {
        return admin.framework().listHandlers();
    }

    @GetMapping("/interceptors")
    public List<Map<String, Object>> listInterceptors() {
        return admin.framework().listInterceptors();
    }

    // ── Framework Write Operations ──

    @PostMapping("/broadcasters/broadcast")
    public ResponseEntity<Map<String, Object>> broadcast(
            HttpServletRequest request,
            @RequestBody Map<String, String> body) {
        var id = body.get("broadcasterId");
        var message = body.get("message");
        var denied = guardWrite(request, "broadcast", id);
        if (denied != null) return denied;
        if (id == null || message == null) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", "missing 'broadcasterId' or 'message' field"));
        }
        var principalName = resolvePrincipalName(request);
        var success = admin.framework().broadcast(id, message);
        admin.auditLog().record(principalName, "broadcast", id, success, message);
        if (success) {
            return ResponseEntity.ok(Map.of("status", "broadcast sent"));
        }
        return ResponseEntity.notFound().build();
    }

    @PostMapping("/broadcasters/unicast")
    public ResponseEntity<Map<String, Object>> unicast(
            HttpServletRequest request,
            @RequestBody Map<String, String> body) {
        var id = body.get("broadcasterId");
        var uuid = body.get("uuid");
        var message = body.get("message");
        var target = id != null && uuid != null ? id + "/" + uuid : id;
        var denied = guardWrite(request, "unicast", target);
        if (denied != null) return denied;
        if (id == null || uuid == null || message == null) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", "missing 'broadcasterId', 'uuid', or 'message' field"));
        }
        var principalName = resolvePrincipalName(request);
        var success = admin.framework().unicast(id, uuid, message);
        admin.auditLog().record(principalName, "unicast", target, success, message);
        if (success) {
            return ResponseEntity.ok(Map.of("status", "unicast sent"));
        }
        return ResponseEntity.notFound().build();
    }

    @DeleteMapping("/broadcasters/destroy")
    public ResponseEntity<Map<String, Object>> destroyBroadcaster(
            HttpServletRequest request,
            @RequestParam("id") String id) {
        var denied = guardWrite(request, "destroy_broadcaster", id);
        if (denied != null) return denied;
        var principalName = resolvePrincipalName(request);
        var success = admin.framework().destroyBroadcaster(id);
        admin.auditLog().record(principalName, "destroy_broadcaster", id, success, null);
        if (success) {
            return ResponseEntity.ok(Map.of("status", "broadcaster destroyed"));
        }
        return ResponseEntity.notFound().build();
    }

    @DeleteMapping("/resources/{uuid}")
    public ResponseEntity<Map<String, Object>> disconnectResource(
            HttpServletRequest request,
            @PathVariable("uuid") String uuid) {
        var denied = guardWrite(request, "disconnect", uuid);
        if (denied != null) return denied;
        var principalName = resolvePrincipalName(request);
        var success = admin.framework().disconnectResource(uuid);
        admin.auditLog().record(principalName, "disconnect", uuid, success, null);
        if (success) {
            return ResponseEntity.ok(Map.of("status", "resource disconnected"));
        }
        return ResponseEntity.notFound().build();
    }

    @PostMapping("/resources/{uuid}/resume")
    public ResponseEntity<Map<String, Object>> resumeResource(
            HttpServletRequest request,
            @PathVariable("uuid") String uuid) {
        var denied = guardWrite(request, "resume", uuid);
        if (denied != null) return denied;
        var principalName = resolvePrincipalName(request);
        var success = admin.framework().resumeResource(uuid);
        admin.auditLog().record(principalName, "resume", uuid, success, null);
        if (success) {
            return ResponseEntity.ok(Map.of("status", "resource resumed"));
        }
        return ResponseEntity.notFound().build();
    }

    // ── A2A Task Write Operations ──

    @PostMapping("/tasks/{taskId}/cancel")
    public ResponseEntity<Map<String, Object>> cancelTask(
            HttpServletRequest request,
            @PathVariable("taskId") String taskId) {
        var denied = guardWrite(request, "cancel_task", taskId);
        if (denied != null) return denied;
        TaskController controller = admin.taskController();
        if (controller == null) {
            return ResponseEntity.notFound().build();
        }
        var principalName = resolvePrincipalName(request);
        var success = controller.cancelTask(taskId);
        admin.auditLog().record(principalName, "cancel_task", taskId, success, null);
        if (success) {
            return ResponseEntity.ok(Map.of("status", "task canceled"));
        }
        return ResponseEntity.notFound().build();
    }

    // ── Agents ──

    @GetMapping("/agents")
    public List<Map<String, Object>> listAgents() {
        return admin.agents().listAgents();
    }

    @GetMapping("/agents/{name}")
    public ResponseEntity<Map<String, Object>> getAgent(@PathVariable("name") String name) {
        return admin.agents().getAgent(name)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/agents/{name}/sessions")
    public List<Map<String, Object>> listAgentSessions(@PathVariable("name") String name) {
        return admin.agents().listSessions(name);
    }

    // ── Coordinators ──

    @GetMapping("/coordinators")
    public ResponseEntity<List<Map<String, Object>>> listCoordinators() {
        CoordinatorController controller = admin.coordinatorController();
        if (controller == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(controller.listCoordinators());
    }

    @GetMapping("/coordinators/{name}/fleet")
    public ResponseEntity<Map<String, Object>> getFleet(@PathVariable("name") String name) {
        CoordinatorController controller = admin.coordinatorController();
        if (controller == null) {
            return ResponseEntity.notFound().build();
        }
        return controller.getFleet(name)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/journal")
    public ResponseEntity<List<Map<String, Object>>> queryJournal(
            @RequestParam(value = "coordinationId", required = false) String coordinationId,
            @RequestParam(value = "agent", required = false) String agentName,
            @RequestParam(value = "since", required = false) String since,
            @RequestParam(value = "until", required = false) String until,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        CoordinatorController controller = admin.coordinatorController();
        if (controller == null) {
            return ResponseEntity.ok(List.of());
        }
        Instant sinceInstant = null;
        Instant untilInstant = null;
        try {
            if (since != null) sinceInstant = Instant.parse(since);
            if (until != null) untilInstant = Instant.parse(until);
        } catch (java.time.format.DateTimeParseException e) {
            return ResponseEntity.badRequest().body(List.of(Map.of(
                    "error", "Invalid timestamp: " + e.getMessage())));
        }
        return ResponseEntity.ok(
                controller.queryJournal(coordinationId, agentName, sinceInstant, untilInstant, limit));
    }

    @GetMapping("/journal/{coordinationId}")
    public ResponseEntity<List<Map<String, Object>>> getJournalEvents(
            @PathVariable("coordinationId") String coordinationId) {
        CoordinatorController controller = admin.coordinatorController();
        if (controller == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(
                controller.queryJournal(coordinationId, null, null, null, 0));
    }

    @GetMapping("/journal/{coordinationId}/log")
    public ResponseEntity<String> getJournalLog(
            @PathVariable("coordinationId") String coordinationId) {
        CoordinatorController controller = admin.coordinatorController();
        if (controller == null) {
            return ResponseEntity.notFound().build();
        }
        return controller.getJournalLog(coordinationId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    // ── A2A Tasks ──

    @GetMapping("/tasks")
    public ResponseEntity<List<Map<String, Object>>> listTasks(
            @RequestParam(value = "contextId", required = false) String contextId) {
        TaskController controller = admin.taskController();
        if (controller == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(controller.listTasks(contextId));
    }

    @GetMapping("/tasks/{taskId}")
    public ResponseEntity<Map<String, Object>> getTask(@PathVariable("taskId") String taskId) {
        TaskController controller = admin.taskController();
        if (controller == null) {
            return ResponseEntity.notFound().build();
        }
        return controller.getTask(taskId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    // ── AI Runtimes ──

    @GetMapping("/runtimes")
    public ResponseEntity<List<Map<String, Object>>> listRuntimes() {
        AiRuntimeController controller = admin.aiRuntimeController();
        if (controller == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(controller.listRuntimes());
    }

    @GetMapping("/runtimes/active")
    public ResponseEntity<Map<String, Object>> getActiveRuntime() {
        AiRuntimeController controller = admin.aiRuntimeController();
        if (controller == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(controller.getActiveRuntime());
    }

    // ── MCP Registry ──

    @GetMapping("/mcp/tools")
    public ResponseEntity<List<Map<String, Object>>> listMcpTools() {
        McpController controller = admin.mcpController();
        if (controller == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(controller.listTools());
    }

    @GetMapping("/mcp/resources")
    public ResponseEntity<List<Map<String, Object>>> listMcpResources() {
        McpController controller = admin.mcpController();
        if (controller == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(controller.listResources());
    }

    @GetMapping("/mcp/prompts")
    public ResponseEntity<List<Map<String, Object>>> listMcpPrompts() {
        McpController controller = admin.mcpController();
        if (controller == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(controller.listPrompts());
    }

    // ── Metrics / Observability ──

    @GetMapping("/metrics")
    public ResponseEntity<Map<String, Object>> metricsSnapshot() {
        MetricsController controller = admin.metricsController();
        if (controller == null) {
            return ResponseEntity.ok(Map.of("error", "No Micrometer registry, or several and none is primary"));
        }
        return ResponseEntity.ok(controller.snapshot());
    }

    @GetMapping("/metrics/all")
    public ResponseEntity<List<Map<String, Object>>> allMeters() {
        MetricsController controller = admin.metricsController();
        if (controller == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(controller.listMeters());
    }

    // ── Audit Log ──

    @GetMapping("/audit")
    public List<org.atmosphere.admin.ControlAuditLog.AuditEntry> listAuditEntries(
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        return admin.auditLog().entries(limit);
    }

    /**
     * Whether the optional {@code atmosphere-ai} tape package is on the
     * classpath. Probed once, without force-loading the tape types, so this
     * always-active admin controller ({@code @ConditionalOnBean(AtmosphereAdmin)})
     * registers even on samples that don't carry {@code atmosphere-ai} (an
     * optional starter dependency). A direct reference to a tape type in a
     * controller method signature would make Spring's {@code getDeclaredMethods}
     * reflection force-load the tape package at bean registration and crash
     * those samples with {@link NoClassDefFoundError}. The tape reads live in
     * {@link TapeAdminSupport}, reached only through the guarded bodies below.
     */
    private static final boolean TAPE_ON_CLASSPATH = tapeOnClasspath();

    private static boolean tapeOnClasspath() {
        try {
            ClassUtils.forName("org.atmosphere.ai.tape.TapeSupport",
                    AtmosphereAdminEndpoint.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError absent) {
            return false; // atmosphere-ai not on this sample's classpath
        }
    }

    /**
     * Session tape — list recorded AI runs (newest first), optionally filtered
     * by {@code tapeId} / {@code status}. Reads the installed
     * {@link org.atmosphere.ai.tape.TapeStore} via {@link TapeAdminSupport};
     * returns an empty list when the tape is disabled or {@code atmosphere-ai}
     * is absent (runtime truth). The tape holds pre-redaction content, so this
     * endpoint sits behind the content-read-auth gate (see
     * {@code AtmosphereAdminAutoConfiguration.AdminApiAuthFilter} — Invariant #6).
     */
    @GetMapping("/tape/runs")
    public ResponseEntity<List<Map<String, Object>>> tapeRuns(
            @RequestParam(value = "tapeId", required = false) String tapeId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        if (!TAPE_ON_CLASSPATH) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(TapeAdminSupport.runs(tapeId, status, limit));
    }

    // ── Lineage (per-turn attribution) ──

    @GetMapping("/ai/lineage")
    public ResponseEntity<List<Map<String, Object>>> lineageRecent(
            @RequestParam(value = "limit", required = false, defaultValue = "50") int limit) {
        org.atmosphere.admin.ai.LineageController controller = admin.lineageController();
        if (controller == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(controller.recent(limit));
    }

    @GetMapping("/ai/lineage/status")
    public ResponseEntity<Map<String, Object>> lineageStatus() {
        org.atmosphere.admin.ai.LineageController controller = admin.lineageController();
        if (controller == null) {
            return ResponseEntity.ok(Map.of("recorder", "none"));
        }
        return ResponseEntity.ok(controller.status());
    }

    // ── Dev Inspector (inner-loop, dev-only) ──
    // Mirrors the Spring Boot 4 starter so the same configuration and the same
    // e2e assertions hold on both starters (Correctness Invariant #7). The read
    // returns prompt/response content, so it is listed in the filter's
    // recorded-content rule and is default-DENY without a principal.

    @GetMapping("/ai/dev/inspector")
    public ResponseEntity<List<org.atmosphere.ai.devinspector.DevInspectorEntry>> devInspectorRecent(
            @RequestParam(value = "limit", required = false, defaultValue = "50") int limit) {
        org.atmosphere.admin.ai.DevInspectorController controller = admin.devInspectorController();
        if (controller == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(controller.recent(limit));
    }

    @DeleteMapping("/ai/dev/inspector")
    public ResponseEntity<Map<String, Object>> devInspectorClear(HttpServletRequest request) {
        var guard = guardWrite(request, "ai.dev.inspector.clear", "dev-inspector");
        if (guard != null) {
            return guard;
        }
        org.atmosphere.admin.ai.DevInspectorController controller = admin.devInspectorController();
        if (controller == null) {
            return ResponseEntity.status(503).body(Map.of("error", "Dev inspector not wired"));
        }
        controller.clear();
        admin.auditLog().record(resolvePrincipalName(request), "ai.dev.inspector.clear",
                "dev-inspector", true, null);
        return ResponseEntity.ok(Map.of("cleared", true));
    }

    /**
     * Session tape — the ordered steps of one run, from {@code fromSeq}
     * (default 0) up to {@code max} (default 500). Pre-redaction content, gated
     * like {@link #tapeRuns}.
     */
    @GetMapping("/tape/runs/{runId}/steps")
    public ResponseEntity<Map<String, Object>> tapeSteps(
            @PathVariable("runId") String runId,
            @RequestParam(value = "fromSeq", defaultValue = "0") long fromSeq,
            @RequestParam(value = "max", defaultValue = "500") int max) {
        if (!TAPE_ON_CLASSPATH) {
            return ResponseEntity.ok(Map.of("runId", runId, "steps", List.of()));
        }
        return ResponseEntity.ok(TapeAdminSupport.steps(runId, fromSeq, max));
    }

    /**
     * Session tape — deterministically replay a recorded run as a coordination
     * tree: the run plus its fan-out children (linked by {@code parentRunId}),
     * reconstructed from the tape with no model in the loop. Pre-redaction
     * content, gated like {@link #tapeRuns}.
     */
    @GetMapping("/tape/runs/{runId}/replay")
    public ResponseEntity<Map<String, Object>> tapeReplay(@PathVariable("runId") String runId) {
        if (!TAPE_ON_CLASSPATH) {
            return ResponseEntity.ok(Map.of("runId", runId, "present", false));
        }
        return ResponseEntity.ok(TapeAdminSupport.replay(runId));
    }
}
