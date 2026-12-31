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

/**
 * Actions that can be performed on a {@link Room}. Used by
 * {@link org.atmosphere.room.auth.RoomAuthorizer} to authorize operations.
 *
 * @since 4.0
 */
public enum RoomAction {
    JOIN,
    /** Not asked for a client's own leave: a member may always leave. */
    LEAVE,
    /** Sending to the whole room, a typing notice included. */
    BROADCAST,
    SEND_TO
}
