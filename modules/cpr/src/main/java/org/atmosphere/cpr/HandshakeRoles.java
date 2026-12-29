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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.Principal;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The roles an application asks the callers of its WebSockets for.
 *
 * <p>A Jakarta WebSocket endpoint can ask the container whether a caller has a
 * role while the handshake is negotiated and not after it, and cannot ask which
 * roles the caller has. What will ask {@code isUserInRole} on a WebSocket's
 * request therefore {@linkplain #register registers} the roles beforehand: each
 * handshake asks the container for those, and the request of the connection, and
 * of each of its messages, answers from what was granted then. A role that was
 * not registered at the time of the handshake is refused on the connection, as
 * is any role when the container cannot be asked.</p>
 *
 * <p>The answer is the one of the handshake, like the principal: a role given or
 * taken away later counts from the caller's next connection.</p>
 *
 * <p>One per application, see {@link AtmosphereConfig#handshakeRoles()}.</p>
 *
 * @since 4.0.84
 */
public final class HandshakeRoles {

    private static final Logger logger = LoggerFactory.getLogger(HandshakeRoles.class);

    /** Registrations one application may hold. */
    static final int MAX_SOURCES = 1_024;
    /** Roles one handshake asks the container for. */
    static final int MAX_ROLES = 64;

    private final List<Source> sources = new CopyOnWriteArrayList<>();
    private final AtomicBoolean tooManyRolesLogged = new AtomicBoolean();

    HandshakeRoles() {
    }

    /** Withdraws the roles of one {@link #register} call. */
    @FunctionalInterface
    public interface Registration extends AutoCloseable {
        /** Handshakes no longer ask for these roles; does nothing the second time. */
        @Override
        void close();
    }

    /** By identity: two registrations of one supplier are withdrawn apart. */
    private static final class Source {
        private final Supplier<? extends Collection<String>> roles;

        private Source(Supplier<? extends Collection<String>> roles) {
            this.roles = roles;
        }
    }

    /**
     * What a handshake was granted.
     *
     * @param principal the name of the caller the container authenticated,
     *                  {@code null} when it authenticated nobody
     * @param roles     the registered roles the container said this caller has
     */
    public record Granted(String principal, Set<String> roles) {

        /** A handshake that was granted nothing. */
        public static final Granted NONE = new Granted(null, Set.of());

        public Granted {
            roles = roles == null || principal == null ? Set.of() : Set.copyOf(roles);
        }

        /**
         * Whether {@code caller} was granted {@code role}. Never for no caller,
         * nor for one that is not the caller of this handshake.
         */
        public boolean has(Principal caller, String role) {
            return caller != null && role != null && principal != null
                    && principal.equals(caller.getName()) && roles.contains(role);
        }
    }

    /**
     * Have each WebSocket handshake ask the container for {@code roles}. The
     * owner of the registration closes it when it stops; what is left is dropped
     * when the framework is destroyed.
     *
     * @param roles the roles, read at each handshake of an authenticated caller,
     *              on the thread of the handshake; blank ones are ignored
     * @return withdraws them
     */
    public Registration register(Supplier<? extends Collection<String>> roles) {
        Objects.requireNonNull(roles, "roles");
        var source = new Source(roles);
        synchronized (sources) {
            if (sources.size() >= MAX_SOURCES) {
                logger.warn("{} registrations of WebSocket handshake roles already: this one is not taken, "
                        + "and its roles are refused on a WebSocket", MAX_SOURCES);
                return () -> { };
            }
            sources.add(source);
        }
        return () -> sources.remove(source);
    }

    /**
     * Ask the container which of the registered roles the caller of a handshake
     * has. To be called while the handshake is negotiated. Never throws: a role
     * the container cannot be asked for is not granted.
     *
     * @param caller       who the container authenticated, or {@code null}
     * @param isUserInRole the handshake's own {@code isUserInRole}
     */
    public Granted grantedTo(Principal caller, Predicate<String> isUserInRole) {
        if (caller == null || sources.isEmpty()) {
            return Granted.NONE;
        }
        var granted = new LinkedHashSet<String>();
        for (var role : registered()) {
            try {
                if (isUserInRole.test(role)) {
                    granted.add(role);
                }
            } catch (RuntimeException e) {
                logger.debug("The container could not be asked for a role during a WebSocket handshake; "
                        + "it is refused on the connection", e);
            }
        }
        return new Granted(caller.getName(), granted);
    }

    private Set<String> registered() {
        var roles = new LinkedHashSet<String>();
        for (var source : sources) {
            try {
                var supplied = source.roles.get();
                if (supplied == null) {
                    continue;
                }
                for (var role : supplied) {
                    if (role == null || role.isBlank() || roles.contains(role)) {
                        continue;
                    }
                    if (roles.size() == MAX_ROLES) {
                        if (tooManyRolesLogged.compareAndSet(false, true)) {
                            logger.warn("More than {} roles are registered for WebSocket handshakes: those past "
                                    + "that are refused on a WebSocket", MAX_ROLES);
                        }
                        return roles;
                    }
                    roles.add(role);
                }
            } catch (RuntimeException e) {
                logger.warn("Could not read the roles registered for WebSocket handshakes; "
                        + "they are refused on a WebSocket", e);
            }
        }
        return roles;
    }

    /** The framework is destroyed. */
    void clear() {
        sources.clear();
    }
}
