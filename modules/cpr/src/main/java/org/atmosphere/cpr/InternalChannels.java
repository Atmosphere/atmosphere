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
package org.atmosphere.cpr;

import org.atmosphere.util.Utils;

/**
 * The broadcasters the framework keeps for itself, by the prefix of their id:
 * the channels it relays its own messages between nodes on, and the one it sends
 * the admin events on. What arrives on one is trusted as the framework's, and
 * what is sent there is not for everybody, so a client must neither publish to
 * it, subscribe to it nor create it. The admin event handler alone puts the
 * clients it serves on the channel of the admin events.
 *
 * <p>Whatever takes a broadcaster's id from outside the application (a request
 * path, a message's topic, a tool's argument) refuses the ids
 * {@link #isInternal} answers {@code true} for, with its own error for a
 * destination that does not exist or is not allowed. A
 * {@link BroadcasterFactory} does not: the framework itself looks these
 * broadcasters up there, and it does not know who asks.</p>
 *
 * <p>Ids are compared exactly, as {@link BroadcasterFactory} does: another
 * case, a doubled slash or an encoded character names another broadcaster. A
 * cluster broadcaster whose transport does not tell two such ids apart keeps the
 * messages of an internal channel to it, as {@code KafkaBroadcaster} does.</p>
 *
 * @since 4.0
 */
public final class InternalChannels {

    /** The prefix of an internal channel's id. An application must not use it for its own paths. */
    public static final String PREFIX = "/__atmosphere/";

    private InternalChannels() {
    }

    /**
     * Whether {@code broadcasterId} is reserved to the framework.
     *
     * @param broadcasterId the id of a broadcaster, or {@code null}
     * @return whether it names an internal channel
     */
    public static boolean isInternal(Object broadcasterId) {
        return broadcasterId != null && broadcasterId.toString().startsWith(PREFIX);
    }

    /**
     * Whether {@code request} asks for a path that names an internal channel. A
     * templated or wildcard service gives each path a broadcaster of its own,
     * named after the decoded path ({@link Utils#pathInfo}) or after the
     * request URI, so both are looked at.
     *
     * @param request the request
     * @return whether it must be answered as a path nothing is mapped to
     */
    public static boolean isRequestedBy(AtmosphereRequest request) {
        return isInternal(Utils.pathInfo(request)) || isInternal(request.getRequestURI());
    }

    /**
     * Whether {@code broadcaster}, as it is now, carries nothing to other
     * nodes: one of the runtime's own broadcasters with no
     * {@link ClusterBroadcastFilter}. A cluster broadcaster (Redis, Kafka, ...)
     * lives outside the runtime's package; a filter added later is not seen.
     *
     * @param broadcaster the broadcaster of a channel meant to reach other nodes
     * @return whether its messages stay on this node
     */
    public static boolean isNodeLocal(Broadcaster broadcaster) {
        if (!Broadcaster.class.getPackageName().equals(broadcaster.getClass().getPackageName())) {
            return false;
        }
        var config = broadcaster.getBroadcasterConfig();
        return config == null || config.filters().stream().noneMatch(ClusterBroadcastFilter.class::isInstance);
    }
}
