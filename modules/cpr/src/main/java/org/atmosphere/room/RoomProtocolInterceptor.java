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
package org.atmosphere.room;

import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceEventListenerAdapter;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.handler.AnnotatedProxy;
import org.atmosphere.interceptor.InvokationOrder;
import org.atmosphere.room.auth.RoomAuth;
import org.atmosphere.room.auth.RoomAuthorizer;
import org.atmosphere.room.protocol.RoomProtocolCodec;
import org.atmosphere.room.protocol.RoomProtocolMessage;
import org.atmosphere.util.IOUtils;
import org.atmosphere.util.ReaderInputStream;
import org.atmosphere.util.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Bridges the atmosphere.js client room protocol to the server-side
 * {@link Room} API. Intercepts JSON messages from clients, decodes them
 * via {@link RoomProtocolCodec}, and routes them to the appropriate
 * {@link Room} operations.
 *
 * <p>This interceptor runs with {@link InvokationOrder.PRIORITY#BEFORE_DEFAULT}
 * priority so it processes messages before
 * {@link org.atmosphere.interceptor.BroadcastOnPostAtmosphereInterceptor}.</p>
 *
 * <p>Register manually or annotate with
 * {@link org.atmosphere.config.service.AtmosphereInterceptorService} for
 * auto-scanning:</p>
 * <pre>{@code
 * framework.interceptor(new RoomProtocolInterceptor());
 * }</pre>
 *
 * @since 4.0
 */
public class RoomProtocolInterceptor extends AtmosphereInterceptorAdapter {

    private static final Logger logger = LoggerFactory.getLogger(RoomProtocolInterceptor.class);

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /**
     * Init-param: the largest HTTP request body, in bytes, read as a room
     * command. This interceptor sees every POST; a longer body is left unread for
     * the handler. WebSocket frames are bounded by the container's WebSocket
     * message size instead.
     */
    public static final String MAX_BODY_BYTES_PARAM = "org.atmosphere.room.protocol.maxBytes";

    /** Default {@link #MAX_BODY_BYTES_PARAM}: 1 MiB. */
    static final int DEFAULT_MAX_BODY_BYTES = 1024 * 1024;

    private RoomManager roomManager;
    private AtmosphereConfig config;
    /** By class, or by handler when its authorizer has none that can be loaded. Never removed from. */
    private final ConcurrentMap<Class<?>, RoomAuthorizer> authorizers = new ConcurrentHashMap<>();
    /** Proxies that hide what their object declares, each reported once. */
    private final Set<Class<?>> reportedProxies = ConcurrentHashMap.newKeySet();
    private volatile long scannedRegistrations = -1;
    private int maxBodyBytes = DEFAULT_MAX_BODY_BYTES;

    /**
     * One {@link DropAnnouncer} per (resource, room) membership, keyed by
     * {@link #membershipKey}. Bounded by live memberships: an entry is removed
     * on explicit leave (with its listener) and when the connection drops.
     */
    private final ConcurrentMap<String, DropAnnouncer> dropAnnouncers = new ConcurrentHashMap<>();

    /**
     * Rooms whose {@link Room#onPresence} LEAVE events this interceptor already
     * hears. Weak, so a destroyed room is not pinned by this set.
     */
    private final Set<Room> watchedRooms = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));

    @Override
    public void configure(AtmosphereConfig config) {
        this.roomManager = RoomManager.getOrCreate(config.framework());
        this.maxBodyBytes = maxBodyBytes(config);

        this.config = config;
        scanAuthorizers();

        logger.info("RoomProtocolInterceptor configured");
    }

    @Override
    public Action inspect(AtmosphereResource r) {
        var request = r.getRequest();
        var body = readBody(r, request);

        if (body == null || body.isBlank()) {
            return Action.CONTINUE;
        }

        // Only handle JSON that looks like a room protocol message
        var trimmed = body.trim();
        if (!trimmed.startsWith("{")) {
            return Action.CONTINUE;
        }

        RoomProtocolMessage message;
        try {
            message = RoomProtocolCodec.decode(trimmed);
        } catch (Exception e) {
            logger.debug("Not a room protocol message: {}", e.getMessage());
            return Action.CONTINUE;
        }

        var connection = connectionOf(r);
        switch (message) {
            case RoomProtocolMessage.Join join -> handleJoin(connection, join);
            case RoomProtocolMessage.Leave leave -> handleLeave(connection, leave);
            case RoomProtocolMessage.Broadcast broadcast -> handleBroadcast(connection, broadcast);
            case RoomProtocolMessage.Direct direct -> handleDirect(connection, direct);
            case RoomProtocolMessage.Typing typing -> handleTyping(connection, typing);
        }

        // Consume the message — don't let downstream interceptors re-broadcast
        return Action.CANCELLED;
    }

    /**
     * The connection a room frame belongs to. A frame that arrives over a
     * WebSocket, or over WebTransport, which is bridged onto the WebSocket
     * processor, is dispatched on a resource created for that one frame: it
     * has the connection's uuid, is never suspended and is gone once the frame
     * is handled. Joining that resource put a resource that was never
     * suspended into the room's broadcaster ({@code DefaultBroadcaster} warned
     * "is not suspended ... Suspend first" on every join) and hung the drop
     * announcer on a resource whose disconnect never fires. The suspended
     * connection is the member; a frame from any other transport is handled on
     * its own resource, as before.
     */
    private static AtmosphereResource connectionOf(AtmosphereResource r) {
        if (r instanceof AtmosphereResourceImpl && Utils.webSocketMessage(r)) {
            return Utils.websocketResource(r);
        }
        return r;
    }

    @Override
    public PRIORITY priority() {
        return InvokationOrder.BEFORE_DEFAULT;
    }

    private void handleJoin(AtmosphereResource r, RoomProtocolMessage.Join join) {
        if (!authorize(r, join.room(), RoomAction.JOIN)) {
            sendError(r, join.room(), "Unauthorized");
            return;
        }
        var room = roomManager.room(join.room());

        var member = join.memberId() != null
                ? new RoomMember(join.memberId(), join.metadata())
                : null;

        // Either side of room.join() would do: the announcer carries the member
        // it announces, and whichever of its disconnect listener and the room's
        // LEAVE watcher (DefaultRoom's own auto-leave) fires first announces once.
        announceDropOf(r, join.room(), room, member);

        // A room with history replays it from its history store below. What
        // the room's cache holds for this connection would be written by
        // room.join() as well, so it is taken out first: the room's messages
        // in it are replayed from history, once; anything else is sent after.
        var history = room instanceof DefaultRoom defaultRoom && defaultRoom.historySize() > 0
                ? defaultRoom : null;
        var held = history != null ? takeCached(r, history) : List.<Object>of();

        if (member != null) {
            room.join(r, member);
        } else {
            room.join(r);
        }

        // Send join ack with current member list
        var members = new ArrayList<>(room.memberInfo().values());
        var ack = RoomProtocolCodec.encodeJoinAck(join.room(), members);
        sendToResource(r, ack);

        // Broadcast presence to other members
        var presence = RoomProtocolCodec.encodePresence(join.room(), "join", member);
        room.broadcast(presence, r);

        // Replay history: what came after the client's sinceId cursor, or,
        // for a client joining without one (a new member), all the room keeps.
        if (history != null) {
            replayHistorySince(r, history, join);
            for (var message : held) {
                if (!isRoomMessage(message)) {
                    sendToResource(r, message.toString());
                }
            }
        }

        logger.debug("Handled JOIN for {} in room '{}'", r.uuid(), join.room());
    }

    private void replayHistorySince(AtmosphereResource r, DefaultRoom room,
                                    RoomProtocolMessage.Join join) {
        long sinceId = join.sinceId() != null ? join.sinceId() : 0L;
        var entries = room.historySince(sinceId);
        for (var entry : entries) {
            var encoded = RoomProtocolCodec.encodeMessage(
                    join.room(), entry.id(), entry.fromMemberId(), entry.data());
            sendToResource(r, encoded);
        }
        if (logger.isDebugEnabled()) {
            logger.debug("Replayed {} entries to {} (sinceId={})",
                    entries.size(), r.uuid(), sinceId);
        }
    }

    private void handleLeave(AtmosphereResource r, RoomProtocolMessage.Leave leave) {
        // A member may always leave. Nobody else has anything to leave, or to tell the room.
        if (!roomManager.exists(leave.room()) || !isMember(r, leave.room())) {
            logger.debug("{} is not in room '{}', nothing to leave", r.uuid(), leave.room());
            return;
        }
        var room = roomManager.room(leave.room());

        // Look up member info before leaving (for presence broadcast)
        var member = room.memberOf(r).orElse(null);

        // An explicit leave is announced below; the disconnect that follows
        // must not announce it a second time.
        var announcer = dropAnnouncers.remove(membershipKey(r, leave.room()));
        if (announcer != null) {
            r.removeEventListener(announcer);
        }

        room.leave(r);

        // Broadcast leave presence to remaining members
        var presence = RoomProtocolCodec.encodePresence(leave.room(), "leave", member);
        room.broadcast(presence);

        logger.debug("Handled LEAVE for {} in room '{}'", r.uuid(), leave.room());
    }

    /** By connection id: a long-polling client leaves with another request than the one it joined on. */
    private boolean isMember(AtmosphereResource r, String roomName) {
        var room = roomManager.room(roomName);
        return dropAnnouncers.containsKey(membershipKey(r, roomName)) || room.memberOf(r).isPresent()
                || room.members().stream().anyMatch(member -> member.uuid().equals(r.uuid()));
    }

    private void handleBroadcast(AtmosphereResource r, RoomProtocolMessage.Broadcast broadcast) {
        if (!authorize(r, broadcast.room(), RoomAction.BROADCAST)) {
            sendError(r, broadcast.room(), "Unauthorized");
            return;
        }
        var room = roomManager.room(broadcast.room());

        // Look up sender's member ID for the "from" field
        var fromId = room.memberOf(r).map(RoomMember::id).orElse(null);
        long id = (room instanceof DefaultRoom defaultRoom) ? defaultRoom.nextMessageId() : 0L;
        var encoded = RoomProtocolCodec.encodeMessage(broadcast.room(), id, fromId, broadcast.data());
        if (room instanceof DefaultRoom defaultRoom) {
            defaultRoom.recordHistory(id, fromId, broadcast.data());
        }
        room.broadcast(encoded, r);

        logger.debug("Handled BROADCAST from {} in room '{}'", r.uuid(), broadcast.room());
    }

    private void handleDirect(AtmosphereResource r, RoomProtocolMessage.Direct direct) {
        if (!authorize(r, direct.room(), RoomAction.SEND_TO)) {
            sendError(r, direct.room(), "Unauthorized");
            return;
        }
        var room = roomManager.room(direct.room());

        // Resolve member ID to resource UUID
        var targetUuid = resolveTargetUuid(room, direct.targetId());
        if (targetUuid.isEmpty()) {
            sendError(r, direct.room(), "Member not found: " + direct.targetId());
            return;
        }

        var fromId = room.memberOf(r).map(RoomMember::id).orElse(null);
        var encoded = RoomProtocolCodec.encodeMessage(direct.room(), fromId, direct.data());
        room.sendTo(encoded, targetUuid.get());

        logger.debug("Handled DIRECT from {} to {} in room '{}'",
                r.uuid(), direct.targetId(), direct.room());
    }

    private void handleTyping(AtmosphereResource r, RoomProtocolMessage.Typing typing) {
        if (!authorize(r, typing.room(), RoomAction.BROADCAST)) {
            sendError(r, typing.room(), "Unauthorized");
            return;
        }
        var room = roomManager.room(typing.room());
        var memberId = room.memberOf(r).map(RoomMember::id).orElse(null);
        var encoded = RoomProtocolCodec.encodeTyping(typing.room(), memberId, typing.typing());
        room.broadcast(encoded, r);

        logger.debug("Handled TYPING ({}) from {} in room '{}'",
                typing.typing(), r.uuid(), typing.room());
    }

    /**
     * Arrange for the remaining members to receive a wire {@code presence/leave}
     * when {@code r}'s connection drops without a leave frame — a closed tab or
     * a lost network, i.e. most real departures. DefaultRoom already untracks
     * the resource on disconnect, but only server-side {@link PresenceEvent}
     * listeners heard about it, so every other member's presence view (the
     * Console's "N online" chip, atmosphere.js {@code AtmosphereRooms}) kept
     * counting a member that was gone. A re-join on the same connection keeps
     * the one announcer and refreshes the member identity it announces.
     */
    private void announceDropOf(AtmosphereResource r, String roomName, Room room, RoomMember member) {
        // Any other way the resource leaves the room (the broadcaster dropping
        // it, a server-side room.leave()) announces too, and retires the
        // entry, so a connection whose lifecycle never reports a disconnect
        // does not strand one here.
        if (watchedRooms.add(room)) {
            room.onPresence(event -> {
                if (event.type() == PresenceEvent.Type.LEAVE && event.member() != null) {
                    var pending = dropAnnouncers.get(membershipKey(event.member(), roomName));
                    if (pending != null) {
                        pending.announce();
                    }
                }
            });
        }
        var key = membershipKey(r, roomName);
        var announcer = dropAnnouncers.computeIfAbsent(key, k -> {
            var created = new DropAnnouncer(k, roomName, room, r);
            r.addEventListener(created);
            return created;
        });
        announcer.member = member;
    }

    private static String membershipKey(AtmosphereResource r, String roomName) {
        return r.uuid() + '\u0000' + roomName;
    }

    /** Announces a dropped connection's departure; fires at most once. */
    private final class DropAnnouncer extends AtmosphereResourceEventListenerAdapter {
        private final String key;
        private final String roomName;
        private final Room room;
        private final AtmosphereResource resource;
        private volatile RoomMember member;

        DropAnnouncer(String key, String roomName, Room room, AtmosphereResource resource) {
            this.key = key;
            this.roomName = roomName;
            this.room = room;
            this.resource = resource;
        }

        @Override
        public void onDisconnect(AtmosphereResourceEvent event) {
            announce();
        }

        @Override
        public void onClose(AtmosphereResourceEvent event) {
            announce();
        }

        void announce() {
            // remove(key, this) is the close-once guard: onDisconnect, onClose and
            // the room's LEAVE event can each fire, and an explicit leave
            // already removed the entry.
            if (!dropAnnouncers.remove(key, this)) {
                return;
            }
            resource.removeEventListener(this);
            try {
                room.broadcast(RoomProtocolCodec.encodePresence(roomName, "leave", member), resource);
                logger.debug("Announced dropped connection {} leaving room '{}'", resource.uuid(), roomName);
            } catch (RuntimeException e) {
                // A room destroyed under the connection has nobody left to tell.
                logger.debug("Could not announce {} leaving room '{}'", resource.uuid(), roomName, e);
            }
        }
    }

    private boolean authorize(AtmosphereResource r, String roomName, RoomAction action) {
        try {
            // A handler may be registered, or replaced, after this interceptor was configured.
            if (config.framework().handlerRegistry().registrations() != scannedRegistrations) {
                scanAuthorizers();
            }
            for (var authorizer : authorizers.values()) {
                if (!authorizer.authorize(r, roomName, action)) {
                    return false;
                }
            }
            return true;
        } catch (Exception | LinkageError e) {
            logger.warn("Authorization error for {} in room '{}': {}",
                    r.uuid(), roomName, e.getMessage());
            return false;
        }
    }

    private Optional<String> resolveTargetUuid(Room room, String memberId) {
        for (var entry : room.memberInfo().entrySet()) {
            if (entry.getValue().id().equals(memberId)) {
                return Optional.of(entry.getKey());
            }
        }
        return Optional.empty();
    }

    /** Take what the room's cache holds for {@code r}'s connection. */
    private static List<Object> takeCached(AtmosphereResource r, DefaultRoom room) {
        var cache = room.broadcaster().getBroadcasterConfig().getBroadcasterCache();
        if (cache == null) {
            return List.of();
        }
        var cached = cache.retrieveFromCache(room.broadcaster().getID(), r.uuid());
        return cached != null ? cached : List.of();
    }

    /**
     * Whether {@code message} is a room message the history store recorded
     * (a {@code message} frame carrying a server-assigned id).
     */
    private static boolean isRoomMessage(Object message) {
        try {
            var node = JSON.readTree(message.toString());
            var type = node.path("type");
            return node.isObject() && type.isString() && "message".equals(type.asString())
                    && node.path("id").asLong(0) > 0;
        } catch (RuntimeException e) {
            logger.trace("Cached frame is not JSON: {}", message, e);
            return false;
        }
    }

    private void sendToResource(AtmosphereResource r, String message) {
        try {
            r.getResponse().write(message);
            r.getResponse().flushBuffer();
        } catch (IOException e) {
            logger.warn("Failed to send message to {}: {}", r.uuid(), e.getMessage());
        }
    }

    private void sendError(AtmosphereResource r, String room, String message) {
        sendToResource(r, RoomProtocolCodec.encodeError(room, message));
    }

    private String readBody(AtmosphereResource r, AtmosphereRequest request) {
        // Try WebSocket body first
        var body = request.body();
        if (body != null && body.hasString()) {
            return body.asString();
        }
        if (body != null && !body.isEmpty()) {
            // Bytes another interceptor already cached: in memory, nothing left to read.
            if (body.byteLength() > maxBodyBytes) {
                return null;
            }
            try {
                return IOUtils.readEntirelyAsString(r).toString();
            } catch (IOException e) {
                logger.debug("Failed to read request body: {}", e.getMessage());
                return null;
            }
        }

        // Fall back to reading from input stream (HTTP).
        //
        // Reading consumes the stream, so the content has to be written back for
        // whoever runs next. Without that, this interceptor drains the body and a
        // downstream @Message handler re-reads a closed stream and fails with
        // "Stream closed" — which means a chat message sent over long-polling or
        // SSE never reaches the annotated method at all, while the same message
        // over WebSocket works because there the body is already cached.
        // HeartbeatInterceptor puts back the bytes it peeks at for the same reason.
        //
        // This interceptor sees every POST, not only room commands, so it reads at
        // most maxBodyBytes + 1 bytes: a longer body is not a room command and is
        // put back unread for the handler, which applies its own limit.
        boolean readGetBody = r.getAtmosphereConfig().getInitParameter(ApplicationConfig.READ_GET_BODY, false);
        if (!readGetBody && "GET".equalsIgnoreCase(request.getMethod())) {
            return null;
        }
        if (request.getContentLength() > maxBodyBytes) {
            return null;
        }
        try {
            InputStream stream;
            try {
                stream = request.getInputStream();
            } catch (IllegalStateException ex) {
                logger.trace("", ex);
                var reader = request.getReader();
                stream = reader != null ? new ReaderInputStream(reader) : null;
            }
            if (stream == null) {
                return null;
            }
            byte[] head = stream.readNBytes(maxBodyBytes + 1);
            if (head.length > maxBodyBytes) {
                request.body(new SequenceInputStream(new ByteArrayInputStream(head), stream));
                logger.debug("Body of {} is larger than {} bytes: not a room command", r.uuid(), maxBodyBytes);
                return null;
            }
            if (head.length == 0) {
                return null;
            }
            var content = new String(head, Charset.defaultCharset());
            request.body(content);
            return content;
        } catch (IOException e) {
            logger.debug("Failed to read request body: {}", e.getMessage());
            return null;
        }
    }

    private static int maxBodyBytes(AtmosphereConfig config) {
        String value = config.getInitParameter(MAX_BODY_BYTES_PARAM);
        if (value == null) {
            return DEFAULT_MAX_BODY_BYTES;
        }
        try {
            int max = Integer.parseInt(value.trim());
            if (max > 0 && max < Integer.MAX_VALUE) {
                return max;
            }
        } catch (NumberFormatException e) {
            logger.trace("", e);
        }
        logger.warn("{}={} is not a usable size, using {}", MAX_BODY_BYTES_PARAM, value, DEFAULT_MAX_BODY_BYTES);
        return DEFAULT_MAX_BODY_BYTES;
    }

    /**
     * Adds the authorizers of the application's handlers to those already in use,
     * which keep their instance. One that cannot be created refuses everything: the
     * application asked for its rooms to be protected.
     */
    private synchronized void scanAuthorizers() {
        long registrations = config.framework().handlerRegistry().registrations();
        for (var wrapper : config.handlers().values()) {
            var type = target(wrapper.atmosphereHandler()).getClass();
            var declared = roomAuths(type);
            declared.forEach(auth -> addAuthorizer(auth, type));
            if (declared.isEmpty() && Proxy.isProxyClass(type) && reportedProxies.add(type)) {
                logger.warn("{} is a proxy: a @RoomAuth on the class behind it is not seen and does not apply. "
                        + "Declare it on an interface the proxy implements", type.getName());
            }
        }
        scannedRegistrations = registrations;
    }

    private void addAuthorizer(RoomAuth auth, Class<?> handler) {
        Class<?> declared = handler;
        try {
            // Throws when the class is missing.
            var type = auth.authorizer();
            declared = type;
            if (authorizers.containsKey(type)) {
                return;
            }
            var authorizer = config.framework().newClassInstance(RoomAuthorizer.class, type);
            if (authorizer != null) {
                authorizers.put(type, authorizer);
                logger.info("Using RoomAuthorizer: {}", type.getName());
                return;
            }
            logger.error("The RoomAuthorizer of {} was not created: every room operation is refused", handler.getName());
        } catch (Exception | LinkageError e) {
            if (!authorizers.containsKey(declared)) {
                logger.error("The RoomAuthorizer of {} cannot be created: every room operation is refused",
                        handler.getName(), e);
            }
        }
        authorizers.putIfAbsent(declared, (resource, room, action) -> false);
    }

    /** The application's own object: a {@code @ManagedService} is registered through a proxy. */
    private static Object target(AtmosphereHandler handler) {
        return handler instanceof AnnotatedProxy proxy && proxy.target() != null ? proxy.target() : handler;
    }

    /**
     * What the class declares itself, else all that it inherits: a container may
     * put a subclass or a proxy in front of the handler.
     */
    private static Set<RoomAuth> roomAuths(Class<?> type) {
        var own = type.getAnnotation(RoomAuth.class);
        if (own != null) {
            return Set.of(own);
        }
        var inherited = new LinkedHashSet<RoomAuth>();
        if (type.getSuperclass() != null) {
            inherited.addAll(roomAuths(type.getSuperclass()));
        }
        for (var i : type.getInterfaces()) {
            inherited.addAll(roomAuths(i));
        }
        return inherited;
    }

    @Override
    public String toString() {
        return "RoomProtocolInterceptor";
    }
}
