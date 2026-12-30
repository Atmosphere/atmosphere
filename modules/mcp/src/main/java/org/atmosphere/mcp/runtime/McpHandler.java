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
package org.atmosphere.mcp.runtime;

import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceEventListenerAdapter;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.mcp.protocol.Mcp2026;
import org.atmosphere.mcp.protocol.McpMethod;
import org.atmosphere.protocol.SseEvents;
import org.atmosphere.util.Utils;
import org.atmosphere.websocket.WebSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * {@link AtmosphereHandler} that bridges Atmosphere's transport layer with the
 * MCP JSON-RPC protocol. Supports three transports:
 * <ul>
 *   <li><b>Streamable HTTP</b> (MCP spec 2025-11-25) — POST for requests, GET for SSE notifications, DELETE to end session</li>
 *   <li><b>WebSocket</b> — full-duplex JSON-RPC via WebSocket frames</li>
 *   <li><b>SSE fallback</b> — Atmosphere's automatic WebSocket→SSE downgrade</li>
 * </ul>
 * Sessions survive transient disconnections: pending notifications are buffered
 * and replayed when a client reconnects with the same {@code Mcp-Session-Id}.
 * Idle sessions are evicted after a configurable TTL (default 30 min).
 * <p>
 * Registered at the MCP path resolved from {@code @Agent}.
 */
public final class McpHandler implements AtmosphereHandler {

    private static final Logger logger = LoggerFactory.getLogger(McpHandler.class);
    private static final String APPLICATION_JSON = "application/json";
    private static final String TEXT_EVENT_STREAM = "text/event-stream";
    /** Request attribute holding the sink a GET stream was attached to its session with. */
    private static final String STREAM_SINK_ATTRIBUTE = "org.atmosphere.mcp.streamSink";
    /** Request attribute: who the connection was authenticated as when it opened. */
    private static final String CONNECTION_PRINCIPAL_ATTRIBUTE = McpHandler.class.getName() + ".principal";
    private static final int DEFAULT_MAX_SESSIONS = 10_000;
    private static final int MAX_BODY_SIZE = 10 * 1024 * 1024;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Header name for MCP protocol version negotiation, required on all
     * post-handshake requests since spec 2025-06-18.
     */
    public static final String PROTOCOL_VERSION_HEADER = "MCP-Protocol-Version";

    private final McpProtocolHandler protocolHandler;
    private final Map<String, McpSession> sessions = new ConcurrentHashMap<>();
    /**
     * The open WebSocket that is each session's stream, by session id. Not by
     * resource uuid, which is the tracking id the client chose: the end of a
     * connection must not reach the session of another one that uses the same id.
     * Bounded by the sessions: an entry is removed when its session is closed,
     * which the end of its socket does.
     */
    private final Map<String, WebSocketStream> webSocketStreams = new ConcurrentHashMap<>();
    /** Tool calls one WebSocket may have running at once; past this a call is refused. */
    static final int MAX_WEBSOCKET_TOOL_CALLS = 16;
    private final long sessionTtlMs;
    private final int maxSessions;
    private final ScheduledExecutorService cleaner;
    /** Withdrawn by {@link #destroy()}; {@code null} without an application. */
    private final org.atmosphere.cpr.HandshakeRoles.Registration handshakeRoles;

    public McpHandler(McpProtocolHandler protocolHandler) {
        this(protocolHandler, McpSession.DEFAULT_TTL_MS, DEFAULT_MAX_SESSIONS);
    }

    public McpHandler(McpProtocolHandler protocolHandler, long sessionTtlMs) {
        this(protocolHandler, sessionTtlMs, DEFAULT_MAX_SESSIONS);
    }

    public McpHandler(McpProtocolHandler protocolHandler, long sessionTtlMs, int maxSessions) {
        this.protocolHandler = protocolHandler;
        this.sessionTtlMs = sessionTtlMs;
        this.maxSessions = maxSessions;
        this.cleaner = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = Thread.ofPlatform().daemon().name("mcp-session-cleaner").unstarted(r);
            return t;
        });
        this.cleaner.scheduleAtFixedRate(this::evictExpiredSessions,
                sessionTtlMs, Math.max(sessionTtlMs / 2, 60_000L), TimeUnit.MILLISECONDS);
        this.handshakeRoles = protocolHandler == null ? null : protocolHandler.registerHandshakeRoles();
    }

    /**
     * Return the underlying {@link McpProtocolHandler} backing this handler.
     */
    public McpProtocolHandler protocolHandler() {
        return protocolHandler;
    }

    @Override
    public void onRequest(AtmosphereResource resource) throws IOException {
        var request = resource.getRequest();
        var response = resource.getResponse();

        // MCP 2025-11-25 clarification: invalid Origin → HTTP 403, not 400.
        // We treat "no Origin" as benign (non-browser clients); a present
        // but non-matching Origin against a configured allowlist is the
        // case the spec is targeting. Allowlist lives on the request
        // attribute "org.atmosphere.mcp.allowedOrigins" (List<String>);
        // when absent, no enforcement (back-compat with existing deployments).
        if (!isOriginAllowed(request)) {
            response.setStatus(403);
            response.setContentType(APPLICATION_JSON);
            response.getWriter().write(
                    "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,\"message\":\"Forbidden Origin\"}}");
            return;
        }

        // OAuth resource-server enforcement (MCP authorization spec, RFC 9728).
        // McpAuthorization.authenticate() accepts a framework-set principal
        // (Spring Security oauth2ResourceServer / AuthInterceptor) OR validates
        // the Authorization: Bearer token against a configured TokenValidator.
        // Default-deny (Invariant #6): unauthenticated ⇒ 401 + WWW-Authenticate
        // so the client can discover the authorization server.
        var auth = protocolHandler.authorization();
        if (auth.enabled() && !auth.authenticate(request)) {
            response.setStatus(401);
            response.setHeader("WWW-Authenticate", auth.wwwAuthenticate());
            response.setContentType(APPLICATION_JSON);
            response.getWriter().write(unauthorized(request));
            return;
        }

        var method = request.getMethod();

        switch (method.toUpperCase()) {
            case "POST" -> handlePost(resource);
            case "GET" -> handleGet(resource);
            case "DELETE" -> handleDelete(resource);
            default -> {
                response.setStatus(405);
                response.getWriter().write("{\"error\":\"Method not allowed\"}");
            }
        }
    }

    /**
     * The answer to a caller that is not authenticated. An HTTP response goes
     * with its request; a WebSocket carries many, so there the answer names the
     * {@code id} of the message it is for, when the message has one.
     */
    private static String unauthorized(org.atmosphere.cpr.AtmosphereRequest request) {
        var answer = new LinkedHashMap<String, Object>();
        answer.put("jsonrpc", "2.0");
        if (request.getAttribute(FrameworkConfig.WEBSOCKET_MESSAGE) != null) {
            var id = messageId(request);
            if (id != null) {
                answer.put("id", id);
            }
        }
        var error = new LinkedHashMap<String, Object>();
        error.put("code", -32001);
        error.put("message", "Unauthorized");
        answer.put("error", error);
        return MAPPER.writeValueAsString(answer);
    }

    private static JsonNode messageId(org.atmosphere.cpr.AtmosphereRequest request) {
        try {
            var body = readBody(request);
            var message = body != null ? MAPPER.readTree(body) : null;
            var id = message != null ? message.get("id") : null;
            return id != null && (id.isString() || id.isNumber()) ? id : null;
        } catch (IOException | JacksonException e) {
            logger.debug("An unauthenticated WebSocket message is not JSON", e);
            return null;
        }
    }

    /** The body of {@code request}; {@code null} when it is over {@link #MAX_BODY_SIZE}. */
    private static String readBody(org.atmosphere.cpr.AtmosphereRequest request) throws IOException {
        var reader = request.getReader();
        var sb = new StringBuilder();
        var buf = new char[4096];
        int n;
        while ((n = reader.read(buf)) != -1) {
            if (sb.length() + n > MAX_BODY_SIZE) {
                return null;
            }
            sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    /**
     * Validate the {@code Origin} header against an optional allowlist.
     * Returns {@code true} when there is no allowlist configured, when no
     * {@code Origin} header is present (non-browser clients), or when the
     * presented Origin is in the allowlist.
     */
    @SuppressWarnings("unchecked")
    private boolean isOriginAllowed(org.atmosphere.cpr.AtmosphereRequest request) {
        var origin = request.getHeader("Origin");
        if (origin == null || origin.isEmpty()) {
            return true;
        }
        var allowed = (List<String>) request.getAttribute("org.atmosphere.mcp.allowedOrigins");
        if (allowed == null || allowed.isEmpty()) {
            return true;
        }
        return allowed.contains(origin);
    }

    /**
     * After the initialize handshake, MCP 2025-06-18 requires the client to
     * echo the negotiated protocol revision in {@code MCP-Protocol-Version}
     * on every subsequent HTTP request. A missing or mismatched header on a
     * known session yields HTTP 400 so misconfigured clients fail loud.
     *
     * @return {@code true} if the request may proceed, {@code false} if a
     *         response has already been written (caller should return).
     */
    private boolean enforceProtocolVersionHeader(AtmosphereResource resource, McpSession session) throws IOException {
        if (session == null || !session.isInitialized()) {
            // Pre-handshake (initialize itself) — no enforcement
            return true;
        }
        var negotiated = session.protocolVersion();
        if (negotiated == null) {
            return true;
        }
        var presented = resource.getRequest().getHeader(PROTOCOL_VERSION_HEADER);
        if (presented == null) {
            // Tolerant for back-compat: spec says clients SHOULD send it; we
            // don't fail-close here to avoid breaking existing 2025-03-26 clients
            // that don't know about the header. Once this is widely adopted we
            // can promote to fail-closed.
            return true;
        }
        if (!presented.equals(negotiated)) {
            var response = resource.getResponse();
            response.setStatus(400);
            response.setContentType(APPLICATION_JSON);
            // JSON-encode via Jackson so a malicious header value (e.g. one
            // containing `"` or backslashes) cannot break out of the message
            // string and inject extra JSON fields. CodeQL flags raw string
            // concatenation of user-controlled headers (java/xss).
            response.getWriter().write(MAPPER.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "error", Map.of(
                            "code", -32600,
                            "message", "MCP-Protocol-Version mismatch: session="
                                    + negotiated + ", header=" + presented))));
            return false;
        }
        return true;
    }

    /**
     * POST — Streamable HTTP: client sends JSON-RPC request, server responds with JSON or SSE.
     */
    private void handlePost(AtmosphereResource resource) throws IOException {
        var request = resource.getRequest();
        var response = resource.getResponse();

        // Reject oversized bodies early via Content-Length
        var contentLengthStr = request.getHeader("Content-Length");
        if (contentLengthStr != null) {
            try {
                long contentLength = Long.parseLong(contentLengthStr);
                if (contentLength > MAX_BODY_SIZE) {
                    response.setStatus(413);
                    response.setContentType(APPLICATION_JSON);
                    response.getWriter().write(
                            "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,\"message\":\"Request body too large\"}}");
                    return;
                }
            } catch (NumberFormatException ignored) {
                // Malformed Content-Length; bounded read below will protect
            }
        }

        // Read request body with size limit
        var body = readBody(request);
        if (body == null) {
            response.setStatus(413);
            response.setContentType(APPLICATION_JSON);
            response.getWriter().write(
                    "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,\"message\":\"Request body too large\"}}");
            return;
        }

        if (body.isEmpty()) {
            response.setStatus(400);
            response.setContentType(APPLICATION_JSON);
            response.getWriter().write("{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32700,\"message\":\"Empty body\"}}");
            return;
        }

        // SEP-2243 (MCP 2026-07-28): when the stateless client mirrors the
        // method/target into the Mcp-Method/Mcp-Name routing headers, they MUST
        // agree with the body so a load balancer can dispatch on headers alone.
        var headerMismatch = validateOperabilityHeaders(body,
                request.getHeader(Mcp2026.HEADER_MCP_METHOD),
                request.getHeader(Mcp2026.HEADER_MCP_NAME));
        if (headerMismatch != null) {
            response.setStatus(400);
            response.setContentType(APPLICATION_JSON);
            response.getWriter().write(MAPPER.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "error", Map.of("code", -32600, "message", headerMismatch))));
            return;
        }

        // Restore session from Mcp-Session-Id header if present
        var sessionId = request.getHeader(McpSession.SESSION_ID_HEADER);
        McpSession existingSession = null;
        if (sessionId != null) {
            existingSession = sessions.get(sessionId);
            if (existingSession != null) {
                request.setAttribute(McpSession.ATTRIBUTE_KEY, existingSession);
            }
        }

        // MCP 2025-06-18: protocol version header enforcement on post-handshake POSTs
        if (!enforceProtocolVersionHeader(resource, existingSession)) {
            return;
        }

        if (callToolOffTheSocketThread(resource, body)) {
            return;
        }

        var jsonResponse = protocolHandler.handleMessage(resource, body);

        // After handleMessage, check if a new session was created (initialize)
        var session = (McpSession) request.getAttribute(McpSession.ATTRIBUTE_KEY);
        if (session != null) {
            try {
                sessions.compute(session.sessionId(), (id, existing) -> {
                    if (existing != null) return existing;
                    if (sessions.size() >= maxSessions) {
                        throw new IllegalStateException("Too many sessions");
                    }
                    return session;
                });
            } catch (IllegalStateException e) {
                response.setStatus(503);
                response.setContentType(APPLICATION_JSON);
                response.getWriter().write(
                        "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32000,\"message\":\"Too many sessions\"}}");
                return;
            }
            session.touch();
            response.setHeader(McpSession.SESSION_ID_HEADER, session.sessionId());
        }

        if (jsonResponse == null) {
            // Notification (no id) — respond with 202 Accepted
            response.setStatus(202);
            attachWebSocketStream(resource, session);
            return;
        }

        var accept = request.getHeader("Accept");
        if (accept != null && accept.contains(TEXT_EVENT_STREAM)) {
            // SSE format, written past the SSE interceptor so an Accept of
            // exactly text/event-stream does not frame the event twice
            SseEvents.begin(response);
            SseEvents.write(response, SseEvents.message(jsonResponse));
        } else {
            // Plain JSON
            response.setStatus(200);
            response.setContentType(APPLICATION_JSON);
            McpSession.StreamSink writer = message -> {
                response.getWriter().write(message);
                response.getWriter().flush();
            };
            if (session != null && webSocketStream(resource) != null) {
                // One socket carries this answer and the requests tool threads
                // write on the session's stream: do not let them interleave.
                session.writeSerialized(writer, jsonResponse);
            } else {
                writer.send(jsonResponse);
            }
        }
        attachWebSocketStream(resource, session);
    }

    /**
     * SEP-2243 operability-header consistency check for the stateless
     * Streamable-HTTP transport. When {@code Mcp-Method} is present the server
     * MUST reject any disagreement with the JSON-RPC body (and likewise
     * {@code Mcp-Name} against the addressed tool/resource/prompt), so a router
     * can trust the headers without reading the body. Returns an error message
     * to send back, or {@code null} when the headers are absent or consistent.
     * A body that fails to parse here returns {@code null} so the protocol
     * handler can surface the parse error through the normal path.
     */
    private String validateOperabilityHeaders(String body, String methodHeader, String nameHeader) {
        if (methodHeader == null) {
            return null;
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(body);
        } catch (RuntimeException e) {
            logger.trace("Mcp-Method header present but body did not parse; "
                    + "deferring to protocol handler for the parse error", e);
            return null;
        }
        var bodyMethod = node.has("method") && node.get("method").isString()
                ? node.get("method").stringValue() : null;
        if (bodyMethod == null || !bodyMethod.equals(methodHeader)) {
            return "Mcp-Method header '" + methodHeader + "' does not match body method '"
                    + bodyMethod + "'";
        }
        if (nameHeader != null) {
            var bodyName = operationName(bodyMethod, node.get("params"));
            if (bodyName != null && !bodyName.equals(nameHeader)) {
                return "Mcp-Name header '" + nameHeader + "' does not match body target '"
                        + bodyName + "'";
            }
        }
        return null;
    }

    /**
     * The tool/resource/prompt name a request targets, used for the
     * {@code Mcp-Name} consistency check. Returns {@code null} for methods that
     * do not address a named entity.
     */
    private static String operationName(String method, JsonNode params) {
        if (params == null) {
            return null;
        }
        return switch (method) {
            case McpMethod.TOOLS_CALL, McpMethod.PROMPTS_GET ->
                    params.has("name") && params.get("name").isString()
                            ? params.get("name").stringValue() : null;
            case McpMethod.RESOURCES_READ ->
                    params.has("uri") && params.get("uri").isString()
                            ? params.get("uri").stringValue() : null;
            default -> null;
        };
    }

    /**
     * GET — Opens SSE stream for server-initiated notifications.
     */
    private void handleGet(AtmosphereResource resource) throws IOException {
        var request = resource.getRequest();
        var response = resource.getResponse();

        // Restore session from header
        var sessionId = request.getHeader(McpSession.SESSION_ID_HEADER);
        McpSession session = null;
        if (sessionId != null) {
            session = sessions.get(sessionId);
            if (session != null) {
                request.setAttribute(McpSession.ATTRIBUTE_KEY, session);
                session.touch();
                response.setHeader(McpSession.SESSION_ID_HEADER, session.sessionId());
            }
        }
        if (!enforceProtocolVersionHeader(resource, session)) {
            return;
        }

        // The bearer token is validated here, past every interceptor: so is
        // whether the connection may take over the one open under its tracking id.
        if (heldByAnotherPrincipal(resource)) {
            refuseConnection(resource);
            return;
        }

        // SSE notification stream or WebSocket upgrade
        response.setContentType(TEXT_EVENT_STREAM);
        response.setCharacterEncoding("UTF-8");
        resource.suspend();
        if (isWebSocket(resource)) {
            // One replaced by a newer connection under its tracking id is closed
            // without onStateChange being told, and its session ends all the same.
            resource.addEventListener(new AtmosphereResourceEventListenerAdapter() {
                @Override
                public void onDisconnect(AtmosphereResourceEvent event) {
                    detachWebSocketStream(resource);
                }
            });
        }

        // This stream becomes the session's: messages queued while the client
        // was disconnected are replayed on it, and server-initiated requests
        // issued from now on are written to it as they are issued.
        if (session != null) {
            // A WebSocket upgrade that names its session carries frames, not SSE events.
            McpSession.StreamSink sink = isWebSocket(resource)
                    ? message -> SseEvents.deliver(resource, message)
                    : message -> SseEvents.write(response, SseEvents.message(message));
            request.setAttribute(STREAM_SINK_ATTRIBUTE, sink);
            session.attachStream(sink);
            logger.debug("GET stream attached to MCP session {}", sessionId);
        }
    }

    /**
     * Whether the MCP connection open under this one's tracking id, which this
     * one would replace, was authenticated as somebody else. Records who this one
     * is authenticated as for the next. A connection nobody was authenticated on
     * is replaced by any other, as its tracking id is all there is to know it by.
     */
    private static boolean heldByAnotherPrincipal(AtmosphereResource resource) {
        var request = resource.getRequest();
        var principal = Utils.principalName(request);
        request.setAttribute(CONNECTION_PRINCIPAL_ATTRIBUTE, principal);
        var config = resource.getAtmosphereConfig();
        if (config == null || config.resourcesFactory() == null) {
            return false;
        }
        var live = config.resourcesFactory().findResource(resource.uuid()).orElse(null);
        if (live == null || live == resource || live.isCancelled()) {
            return false;
        }
        try {
            var held = live.getRequest();
            var holder = held != null ? held.getAttribute(CONNECTION_PRINCIPAL_ATTRIBUTE) : null;
            return holder != null && !holder.equals(principal);
        } catch (IllegalStateException e) {
            // It ended meanwhile: nothing is left to take over.
            logger.trace("The connection open under a tracking id ended while it was read", e);
            return false;
        }
    }

    /**
     * Refuse a connection under another principal's tracking id: {@code 403} to
     * an HTTP transport, and the connection is closed. It is closed under a uuid
     * of its own ({@link AtmosphereResourceImpl#renewUuid}), so that its end
     * removes nothing of the connection that holds the id.
     */
    private static void refuseConnection(AtmosphereResource resource) throws IOException {
        // Not logged with the id or the principals: they are another user's.
        logger.debug("Refusing an MCP connection: it names a tracking id held by another principal");
        if (resource instanceof AtmosphereResourceImpl impl) {
            impl.renewUuid();
        }
        if (!isWebSocket(resource)) {
            resource.getResponse().setStatus(403);
        }
        resource.close();
    }

    /**
     * DELETE — Terminates MCP session.
     */
    private void handleDelete(AtmosphereResource resource) throws IOException {
        var request = resource.getRequest();
        var response = resource.getResponse();
        var sessionId = request.getHeader(McpSession.SESSION_ID_HEADER);

        McpSession session = null;
        if (sessionId != null) {
            session = sessions.get(sessionId);
        }
        if (!enforceProtocolVersionHeader(resource, session)) {
            return;
        }

        if (sessionId != null) {
            var removed = sessions.remove(sessionId);
            if (removed != null) {
                // Fail any in-flight server-initiated request so callers
                // awaiting an elicitation response unblock (Invariant #2).
                var cancelled = closeSession(removed);
                logger.info("MCP session terminated: {} ({} pending server request(s) cancelled)",
                        sessionId, cancelled);
            }
        }

        response.setStatus(204);
    }

    @Override
    public void onStateChange(AtmosphereResourceEvent event) throws IOException {
        var resource = event.getResource();
        if (event.isCancelled() || event.isClosedByClient() || event.isClosedByApplication()) {
            logger.debug("MCP connection closed: {}", resource.uuid());
            var stream = sessionStream(resource);
            if (stream != null) {
                stream.session().detachStream(stream.sink());
            }
            detachWebSocketStream(resource);
            return;
        }

        // Everything here was broadcast and is written to the client. What a
        // client sends on its WebSocket reaches onRequest: a broadcast must not
        // be taken for it, or it would run with the rights of whoever receives it.
        var message = event.getMessage();
        if (message instanceof String text) {
            deliver(resource, text);
        } else if (message instanceof List<?> list) {
            for (var item : list) {
                if (item instanceof String text) {
                    deliver(resource, text);
                }
            }
        }
    }

    /**
     * Write a broadcast to {@code resource}. {@link SseEvents#deliver} frames it
     * once on an SSE stream and leaves it unchanged on a WebSocket. A session's
     * stream is also written by server-initiated requests and answers from tool
     * threads: the write shares the session's lock.
     */
    private void deliver(AtmosphereResource resource, String text) throws IOException {
        var stream = sessionStream(resource);
        var webSocket = stream == null ? webSocketStream(resource) : null;
        var session = stream != null ? stream.session() : webSocket != null ? webSocket.session() : null;
        if (session != null) {
            session.writeSerialized(m -> SseEvents.deliver(resource, m), text);
        } else {
            SseEvents.deliver(resource, text);
        }
    }

    private record SessionStream(McpSession session, McpSession.StreamSink sink) {
    }

    /** A WebSocket that is its session's stream, with the tool calls it has running. */
    private record WebSocketStream(McpSession session, McpSession.StreamSink sink, Semaphore toolCalls) {
    }

    /** The session and sink a GET stream was attached with, or {@code null} for any other resource. */
    private static SessionStream sessionStream(AtmosphereResource resource) {
        var request = resource.getRequest();
        if (request == null
                || !(request.getAttribute(McpSession.ATTRIBUTE_KEY) instanceof McpSession session)
                || !(request.getAttribute(STREAM_SINK_ATTRIBUTE) instanceof McpSession.StreamSink sink)) {
            return null;
        }
        return new SessionStream(session, sink);
    }

    /**
     * Handle a message the client of {@code resource} sent. Never call it with
     * a broadcast: it runs with the client's rights.
     */
    public void processMessage(AtmosphereResource resource, String message) throws IOException {
        if (!callToolOffTheSocketThread(resource, message)) {
            respond(resource, protocolHandler.handleMessage(resource, message));
        }
    }

    /**
     * Run a {@code tools/call} that arrived on a WebSocket on its own virtual
     * thread, and write its answer on the socket when it returns. The
     * container hands a connection's frames to the handler one at a time, so
     * a tool that waits for the client (an elicitation, a sampling request, a
     * roots listing) on the frame's thread would also hold back the frame
     * carrying the client's answer, and wait out its timeout. Streamable HTTP
     * needs none of this: every POST has its own thread.
     *
     * <p>Only once the socket is its session's stream, and at most
     * {@link #MAX_WEBSOCKET_TOOL_CALLS} at a time per socket; a call past that
     * is refused with a JSON-RPC error (Invariant #3). Answers may therefore
     * arrive out of request order, which JSON-RPC allows: each carries its
     * request's id.</p>
     *
     * @return whether the message was taken; {@code false} leaves it to the caller
     */
    private boolean callToolOffTheSocketThread(AtmosphereResource resource, String message)
            throws IOException {
        var stream = webSocketStream(resource);
        if (stream == null) {
            return false;
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(message);
        } catch (RuntimeException e) {
            // Malformed: the protocol handler answers it with PARSE_ERROR.
            return false;
        }
        if (!node.isObject() || !McpMethod.TOOLS_CALL.equals(node.path("method").asString(null))
                || !node.hasNonNull("id")) {
            return false;
        }
        var session = stream.session();
        if (!stream.toolCalls().tryAcquire()) {
            session.writeSerialized(stream.sink(), MAPPER.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", MAPPER.treeToValue(node.get("id"), Object.class),
                    "error", Map.of("code", -32000, "message",
                            "Too many tool calls in flight on this connection (max "
                                    + MAX_WEBSOCKET_TOOL_CALLS + ")"))));
            return true;
        }
        try {
            Thread.ofVirtual().name("mcp-ws-tool-" + session.sessionId()).start(() -> {
                try {
                    var answer = protocolHandler.handleMessage(resource, message);
                    if (answer != null) {
                        session.sendOrQueue(answer);
                    }
                } catch (RuntimeException e) {
                    logger.warn("MCP tool call on WebSocket {} failed: {}", resource.uuid(), e.toString());
                    logger.debug("MCP tool call failure", e);
                } finally {
                    stream.toolCalls().release();
                }
            });
        } catch (RuntimeException e) {
            stream.toolCalls().release();
            throw e;
        }
        return true;
    }

    /**
     * Write the answer to a message {@link #processMessage} received on a WebSocket, under the session's
     * stream lock once the socket is the session's stream, then attach it.
     */
    private void respond(AtmosphereResource resource, String response) throws IOException {
        var session = resource.getRequest() != null
                && resource.getRequest().getAttribute(McpSession.ATTRIBUTE_KEY) instanceof McpSession s
                ? s : null;
        if (response != null) {
            McpSession.StreamSink writer = message -> SseEvents.deliver(resource, message);
            if (session != null && webSocketStream(resource) != null) {
                session.writeSerialized(writer, response);
            } else {
                writer.send(response);
            }
        }
        attachWebSocketStream(resource, session);
    }

    /**
     * Make a WebSocket the stream of the session it carries, once. Only a
     * Streamable HTTP GET used to attach a stream, so a server-initiated
     * request ({@code elicitation/create}, {@code sampling/createMessage},
     * {@code roots/list}) issued for a WebSocket client stayed queued and its
     * tool timed out. The connection is full duplex, so it carries the
     * server's requests as well as its answers; messages queued for the
     * session before this are written now, in order. Called after the answer
     * to the message that created the session is written, so
     * {@code initialize}'s answer comes first.
     */
    private void attachWebSocketStream(AtmosphereResource resource, McpSession session) {
        if (session == null || session.isClosed() || !isWebSocket(resource)
                || resource.getRequest().getAttribute(STREAM_SINK_ATTRIBUTE) != null) {
            // A WebSocket upgrade that named its session is attached by handleGet.
            return;
        }
        var attached = new boolean[1];
        var stream = webSocketStreams.computeIfAbsent(session.sessionId(), id -> {
            attached[0] = true;
            return new WebSocketStream(session, message -> SseEvents.deliver(resource, message),
                    new Semaphore(MAX_WEBSOCKET_TOOL_CALLS));
        });
        if (attached[0]) {
            session.attachStream(stream.sink());
            logger.debug("WebSocket {} attached as the stream of MCP session {}",
                    resource.uuid(), session.sessionId());
        }
        if (session.isClosed()) {
            // Closed while it was attached: what closed it found no entry to remove.
            webSocketStreams.remove(session.sessionId());
        }
    }

    /**
     * The session a WebSocket created and carries, or {@code null}. One whose
     * upgrade named its session is attached to it by {@link #handleGet} instead,
     * and the session outlives it.
     */
    private static McpSession ownSession(AtmosphereResource resource) {
        var request = resource.getRequest();
        return isWebSocket(resource) && request != null
                && request.getAttribute(STREAM_SINK_ATTRIBUTE) == null
                && request.getAttribute(McpSession.ATTRIBUTE_KEY) instanceof McpSession session
                ? session : null;
    }

    /** The stream {@link #attachWebSocketStream} made of this WebSocket, or {@code null}. */
    private WebSocketStream webSocketStream(AtmosphereResource resource) {
        var session = ownSession(resource);
        return session != null ? webSocketStreams.get(session.sessionId()) : null;
    }

    /**
     * End the session a closing WebSocket created. No later connection can
     * name it (a WebSocket client sends no {@code Mcp-Session-Id}), so it is
     * removed and closed now: its pending server requests fail instead of
     * waiting out each tool's timeout (Invariant #2), and it gives back its
     * slot under {@code maxSessions} instead of holding it until expiry.
     */
    private void detachWebSocketStream(AtmosphereResource resource) {
        var session = ownSession(resource);
        if (session == null) {
            return;
        }
        sessions.remove(session.sessionId(), session);
        var cancelled = closeSession(session);
        logger.debug("MCP session {} closed with its WebSocket {} ({} pending server request(s) cancelled)",
                session.sessionId(), resource.uuid(), cancelled);
    }

    /**
     * Close a session and settle the tasks it owns: once it is closed no
     * request can reach them (Invariant #2).
     *
     * @return the number of pending server-initiated requests cancelled
     */
    private int closeSession(McpSession session) {
        var cancelled = session.close();
        webSocketStreams.remove(session.sessionId());
        var tasks = protocolHandler.taskManager()
                .release(McpTaskManager.Owner.session(session.sessionId()), "Session closed");
        if (tasks > 0) {
            logger.debug("MCP session {} closed: {} running task(s) cancelled", session.sessionId(), tasks);
        }
        return cancelled;
    }

    /**
     * Whether the resource is an open WebSocket or one of its frames. The
     * transport alone does not tell: it is what the request's headers say, and an
     * HTTP client that offers any upgrade ({@code Upgrade: h2c}) reads as one.
     */
    private static boolean isWebSocket(AtmosphereResource resource) {
        var request = resource.getRequest();
        return resource.transport() == AtmosphereResource.TRANSPORT.WEBSOCKET
                && request != null && request.getAttribute(WebSocket.WEBSOCKET_SUSPEND) != null;
    }

    /**
     * Returns the session store (visible for testing).
     */
    public Map<String, McpSession> sessions() {
        return sessions;
    }

    /** Number of WebSockets that are their session's stream, for tests. */
    int webSocketStreamCount() {
        return webSocketStreams.size();
    }

    @Override
    public void destroy() {
        cleaner.shutdownNow();
        if (handshakeRoles != null) {
            handshakeRoles.close();
        }
        // Drain rather than clear() so every session's in-flight
        // server-initiated requests are failed instead of dropped
        // un-completed (Invariant #2).
        for (var sessionId : Set.copyOf(sessions.keySet())) {
            var session = sessions.remove(sessionId);
            if (session != null) {
                closeSession(session);
            }
        }
        webSocketStreams.clear();
        logger.debug("McpHandler destroyed");
    }

    /**
     * Remove every session idle past the TTL, failing its in-flight
     * server-initiated requests. Scheduled on the cleaner thread;
     * package-private so tests can drive a pass deterministically instead of
     * racing the fixed-rate schedule.
     *
     * @return the number of sessions evicted
     */
    int evictExpiredSessions() {
        var evicted = 0;
        var it = sessions.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (entry.getValue().isExpired(sessionTtlMs)) {
                it.remove();
                evicted++;
                var cancelled = closeSession(entry.getValue());
                logger.info("Evicted expired MCP session: {} ({} pending server request(s) cancelled)",
                        entry.getKey(), cancelled);
            }
        }
        return evicted;
    }
}
