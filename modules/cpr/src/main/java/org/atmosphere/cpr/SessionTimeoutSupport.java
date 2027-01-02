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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Allows invalidating and restoring HTTP session timeout.
 *
 * @author Miro Bezjak
 * @since 0.9
 */
public final class SessionTimeoutSupport {

    private static final String KEY = "atmosphere.session.timeout.restorer";
    private static final Logger logger = LoggerFactory.getLogger(SessionTimeoutSupport.class);
    private static final ReentrantLock creationLock = new ReentrantLock();

    /**
     * One removal of a session's timeout. Keeps the session: the request it came from may be recycled, and have
     * none, by the time the timeout is restored.
     */
    record Hold(HttpSession session, SessionTimeoutRestorer restorer, int passivations) {

        /** To call once. */
        void release() {
            try {
                restorer.restore(session, passivations);
            } catch (Exception e) {
                // An invalidated session, mostly.
                logger.trace("", e);
            }
        }
    }

    /**
     * Disable HTTP session timeout until the returned {@link Hold} is released.
     *
     * @return {@code null} when there is no session, or it is no longer valid
     */
    static Hold hold(AtmosphereConfig config, HttpSession session) {
        if (session == null) {
            return null;
        }
        try {
            var restorer = getOrCreate(config, session);
            return new Hold(session, restorer, restorer.hold(session));
        } catch (Exception e) {
            logger.trace("", e);
            return null;
        }
    }

    /**
     * Disable HTTP session timeout.
     */
    public static void setupTimeout(AtmosphereConfig config, HttpSession session) {
        if (session == null)
            return;

        try {
            SessionTimeoutRestorer restorer = getOrCreate(config, session);

            restorer.setup(session);
        } catch (Exception e) {
            logger.trace("", e);
        }
    }

    /**
     * Try to restore HTTP session timeout that was set before disabling it.
     */
    public static void restoreTimeout(HttpSession session) {
        if (session == null)
            return;

        try {
            SessionTimeoutRestorer restorer = get(session);

            if (restorer != null)
                restorer.restore(session);
        } catch (Exception e) {
            logger.trace("", e);
        }
    }

    public static void restoreTimeout(HttpServletRequest request) {
        HttpSession session;
        try {
            session = request.getSession(false);
        } catch (IllegalStateException e) {
            // Another thread completed the request, and the container recycled it.
            logger.trace("", e);
            return;
        }
        restoreTimeout(session);
    }

    private static SessionTimeoutRestorer get(HttpSession s) {
        return (SessionTimeoutRestorer) s.getAttribute(KEY);
    }

    // The Servlet API does not provide an atomic getAndSet operation, nor guarantees that the session object is
    // always the same instance: one lock for all sessions, taken by the first request of each. Without it, the
    // second of two requests could take the removed timeout for the one to restore.
    private static SessionTimeoutRestorer getOrCreate(AtmosphereConfig config, HttpSession s) {
        SessionTimeoutRestorer restorer = get(s);
        if (restorer != null) {
            return restorer;
        }
        creationLock.lock();
        try {
            restorer = get(s);
            if (restorer == null) {
                restorer = new SessionTimeoutRestorer(config, s.getMaxInactiveInterval());
                s.setAttribute(KEY, restorer);
            }
            return restorer;
        } finally {
            creationLock.unlock();
        }
    }

}
