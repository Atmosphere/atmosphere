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
package org.atmosphere.agent.session;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight registry tracking active agent sessions. Thread-safe,
 * designed to be accessed from both agent handlers and the admin control
 * plane.
 *
 * <p>Uses a global singleton pattern (like {@code AgentRuntimeResolver})
 * so it can be accessed from any module without explicit wiring.</p>
 *
 * <p>An entry recorded with {@link #connected} belongs to the connection that
 * recorded it: a replaced connection that goes away later does not end the
 * entry of the one that took its place. A long-polling client has no
 * connection between two polls, so its entry is kept for {@link #BETWEEN_POLLS}
 * after a poll returns and is dropped when no other poll came. At most
 * {@link #MAX_SESSIONS} entries are kept; a connection past that is served but
 * not listed.</p>
 *
 * @since 4.0
 */
public final class AgentSessionRegistry {

    private static final AgentSessionRegistry INSTANCE = new AgentSessionRegistry();

    /** How long the entry of a client that is between two polls is kept. */
    static final Duration BETWEEN_POLLS = Duration.ofMinutes(2);

    /** The most entries kept. */
    static final int MAX_SESSIONS = 10_000;

    private final ConcurrentHashMap<String, Entry> sessions = new ConcurrentHashMap<>();

    /**
     * A listed session.
     *
     * @param info       what the listing shows
     * @param connection the connection that holds it, or {@code null} for one
     *                   recorded by id alone ({@link #sessionStarted})
     * @param pollEnded  when its last poll returned, or {@code null} while connected
     */
    private record Entry(SessionInfo info, Object connection, Instant pollEnded) {

        boolean expired(Instant now) {
            return pollEnded != null && pollEnded.plus(BETWEEN_POLLS).isBefore(now);
        }
    }

    /**
     * Snapshot of an active agent session.
     *
     * @param sessionId     the resource UUID
     * @param agentName     the agent that owns this session
     * @param transport     the transport type (WEBSOCKET, LONG_POLLING, etc.)
     * @param startTime     when the session was established
     * @param lastActivity  when the last message was received
     * @param messageCount  number of messages received
     */
    public record SessionInfo(String sessionId, String agentName, String transport,
                              Instant startTime, Instant lastActivity,
                              int messageCount) {
    }

    private AgentSessionRegistry() {
    }

    /** Get the global registry instance. */
    public static AgentSessionRegistry instance() {
        return INSTANCE;
    }

    /**
     * Record a new session.
     */
    public void sessionStarted(String sessionId, String agentName, String transport) {
        var now = Instant.now();
        record(sessionId, new Entry(new SessionInfo(
                sessionId, agentName, transport, now, now, 0), null, null));
    }

    /**
     * Record the session of an admitted connection. A client that comes back
     * under its id to the same agent, as each poll does, keeps the session's
     * start and message count.
     *
     * @param connection identifies the connection to {@link #disconnected} and
     *                   {@link #pollEnded}
     */
    public void connected(String sessionId, String agentName, String transport, Object connection) {
        var now = Instant.now();
        var known = sessions.get(sessionId);
        var info = known != null && !known.expired(now) && known.info().agentName().equals(agentName)
                ? new SessionInfo(sessionId, agentName, transport, known.info().startTime(),
                        known.info().lastActivity(), known.info().messageCount())
                : new SessionInfo(sessionId, agentName, transport, now, now, 0);
        record(sessionId, new Entry(info, connection, null));
    }

    /** End the session {@code connection} holds; one another connection took over is left. */
    public void disconnected(String sessionId, Object connection) {
        sessions.computeIfPresent(sessionId, (id, entry) ->
                entry.connection() == connection ? null : entry);
    }

    /** The poll {@code connection} returned: its client is expected back under the same id. */
    public void pollEnded(String sessionId, Object connection) {
        sessions.computeIfPresent(sessionId, (id, entry) -> entry.connection() == connection
                ? new Entry(entry.info(), connection, Instant.now()) : entry);
    }

    private void record(String sessionId, Entry entry) {
        if (sessions.size() >= MAX_SESSIONS && !sessions.containsKey(sessionId)) {
            dropExpired();
            if (sessions.size() >= MAX_SESSIONS) {
                return;
            }
        }
        sessions.put(sessionId, entry);
    }

    private void dropExpired() {
        var now = Instant.now();
        sessions.values().removeIf(entry -> entry.expired(now));
    }

    /**
     * Record a message received on an existing session.
     */
    public void messageReceived(String sessionId) {
        sessions.computeIfPresent(sessionId, (id, entry) -> {
            var info = entry.info();
            return new Entry(new SessionInfo(id, info.agentName(), info.transport(),
                    info.startTime(), Instant.now(), info.messageCount() + 1),
                    entry.connection(), entry.pollEnded());
        });
    }

    /**
     * Remove a session when the connection is closed.
     */
    public void sessionEnded(String sessionId) {
        sessions.remove(sessionId);
    }

    /**
     * Get all active sessions for a specific agent.
     */
    public List<SessionInfo> sessionsForAgent(String agentName) {
        return allSessions().stream()
                .filter(s -> s.agentName().equals(agentName))
                .toList();
    }

    /**
     * Get all active sessions across all agents.
     */
    public List<SessionInfo> allSessions() {
        dropExpired();
        return sessions.values().stream().map(Entry::info).toList();
    }

    /**
     * Get the total number of active sessions.
     */
    public int totalSessionCount() {
        dropExpired();
        return sessions.size();
    }

    /**
     * Get the number of active sessions for a specific agent.
     */
    public int sessionCount(String agentName) {
        return sessionsForAgent(agentName).size();
    }
}
