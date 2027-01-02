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

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionActivationListener;
import jakarta.servlet.http.HttpSessionEvent;
import java.io.Serializable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Capable of restoring HTTP session timeout to given value.
 *
 * @since 0.9
 * @author Miro Bezjak
 */
public final class SessionTimeoutRestorer implements Serializable, HttpSessionActivationListener {
    private static final Logger logger = LoggerFactory.getLogger(SessionTimeoutRestorer.class);

    private static final long serialVersionUID = -126253550299206646L;

    private final int timeout;

    private final ReentrantLock refreshTimeoutLock = new ReentrantLock();
    private final AtomicInteger requestCount = new AtomicInteger(0);
    private int passivations;
    private final int internalSessionTimeout;

    public SessionTimeoutRestorer(AtmosphereConfig config, int timeout) {
        this.timeout = timeout;
        String s = config.getInitParameter(ApplicationConfig.SESSION_MAX_INACTIVE_INTERVAL);
        if (s != null) {
            internalSessionTimeout = Integer.parseInt(s);
        } else {
            internalSessionTimeout = -1;
        }
    }

    public void setup(HttpSession session) {
        hold(session);
    }

    /** @return what {@link #restore(HttpSession, int)} is to be given */
    int hold(HttpSession session) {
        refreshTimeoutLock.lock();
        try {
            if (requestCount.get() == 0) {
                session.setMaxInactiveInterval(internalSessionTimeout);
            }
            requestCount.incrementAndGet();
            logger.trace("requestCount => {}", requestCount);
            return passivations;
        } finally {
            refreshTimeoutLock.unlock();
        }
    }

    public void restore(HttpSession session) {
        refreshTimeoutLock.lock();
        try {
            restore(session, passivations);
        } finally {
            refreshTimeoutLock.unlock();
        }
    }

    /** @param heldAt what {@link #hold} returned: a passivation since then has restored the timeout already */
    void restore(HttpSession session, int heldAt) {
        refreshTimeoutLock.lock();
        try {
            if (heldAt != passivations || requestCount.get() == 0) {
                return;
            }
            int count = requestCount.decrementAndGet();
            logger.trace("requestCount <= {}", requestCount);
            if (count == 0) {
                session.setMaxInactiveInterval(timeout);
            }
        } finally {
            refreshTimeoutLock.unlock();
        }
    }

    @Override
    public void sessionWillPassivate(HttpSessionEvent hse) {
        refreshTimeoutLock.lock();
        try {
            requestCount.set(0);
            passivations++;
            hse.getSession().setMaxInactiveInterval(timeout);
        } finally {
            refreshTimeoutLock.unlock();
        }
    }

    @Override
    public void sessionDidActivate(HttpSessionEvent hse) {
    }

    @Override
    public String toString() {
        String sb = "SessionTimeoutRestorer[timeout=" +
                timeout +
                ", requestCount=" +
                requestCount.get() +
                ']';
        return sb;
    }

}
