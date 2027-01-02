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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import org.atmosphere.util.FakeHttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The timeout of a session is removed while one of its requests is suspended, and only then. */
class SessionTimeoutHoldTest {

    private static final int TIMEOUT = 1800;

    private AtmosphereFramework framework;
    private HttpSession session;

    @BeforeEach
    void setUp() {
        framework = new AtmosphereFramework();
        framework.addInitParameter(ApplicationConfig.WEBSOCKET_SUPPRESS_JSR356, "true");
        framework.setAsyncSupport(new AsynchronousProcessor(framework.getAtmosphereConfig()) {
            @Override
            public Action service(AtmosphereRequest req, AtmosphereResponse res) {
                return Action.CONTINUE;
            }
        });
        framework.init();
        session = new FakeHttpSession("session", null, System.currentTimeMillis(), TIMEOUT);
    }

    @AfterEach
    void tearDown() {
        framework.destroy();
    }

    private AtmosphereResourceImpl suspended() {
        HttpServletRequest container = new HttpServletRequestWrapper(AtmosphereRequestImpl.newInstance()) {
            @Override
            public HttpSession getSession(boolean create) {
                return session;
            }
        };
        var request = new AtmosphereRequestImpl.Builder().request(container).build();
        var resource = new AtmosphereResourceImpl();
        resource.initialize(framework.getAtmosphereConfig(),
                framework.getBroadcasterFactory().lookup("/hold", true), request,
                AtmosphereResponseImpl.newInstance(request), framework.getAsyncSupport(), null);
        resource.suspend();
        return resource;
    }

    private void hold(AtmosphereResourceImpl resource) {
        resource.holdSession(session);
    }

    private void assertHeldBy(int requests) {
        assertEquals(requests > 0 ? -1 : TIMEOUT, session.getMaxInactiveInterval());
        assertEquals("SessionTimeoutRestorer[timeout=" + TIMEOUT + ", requestCount=" + requests + "]",
                session.getAttribute("atmosphere.session.timeout.restorer").toString());
    }

    @Test
    void anAnsweredRequestRestoresItOnce() throws Exception {
        var one = suspended();
        var two = suspended();
        hold(one);
        hold(two);
        assertHeldBy(2);

        one.resume();
        assertHeldBy(1);
        one.cancel();
        one.close();
        one.close();
        assertHeldBy(1);

        two.resume();
        assertHeldBy(0);
        two.cancel();
        assertHeldBy(0);
    }

    @Test
    void aRequestThatEndedBeforeItWasRemovedDoesNotKeepItRemoved() throws Exception {
        var resumed = suspended();
        resumed.resume();
        hold(resumed);
        assertHeldBy(0);

        var cancelled = suspended();
        cancelled.cancel();
        hold(cancelled);
        assertHeldBy(0);
    }

    @Test
    void aRequestSuspendedAgainRemovesItAgain() {
        var resource = suspended();
        hold(resource);
        resource.resume();
        assertHeldBy(0);

        resource.suspend();
        hold(resource);
        hold(resource);
        assertHeldBy(1);
        resource.resume();
        assertHeldBy(0);
    }

    @Test
    void aRequestThatNeverRemovedItRestoresNothing() throws Exception {
        var holding = suspended();
        hold(holding);
        suspended().cancel();
        suspended().resume();
        assertHeldBy(1);
        holding.close();
        assertHeldBy(0);
    }

    @Test
    void aConnectionMarkedOutOfScopeRestoresIt() {
        var resource = suspended();
        hold(resource);
        resource.setIsInScope(false);
        assertHeldBy(0);
    }

    @Test
    void aRequestFromBeforeAPassivationDoesNotRestoreItUnderALaterOne() {
        var before = suspended();
        hold(before);
        var restorer = (SessionTimeoutRestorer) session.getAttribute("atmosphere.session.timeout.restorer");
        restorer.sessionWillPassivate(new HttpSessionEvent(session));
        assertHeldBy(0);

        var after = suspended();
        hold(after);
        before.resume();
        assertHeldBy(1);
        after.resume();
        assertHeldBy(0);
    }

    @Test
    void theRestorerOfAStoredSessionStillRestores() throws Exception {
        hold(suspended());
        var restorer = (SessionTimeoutRestorer) session.getAttribute("atmosphere.session.timeout.restorer");
        restorer.sessionWillPassivate(new HttpSessionEvent(session));
        var bytes = new ByteArrayOutputStream();
        try (var out = new ObjectOutputStream(bytes)) {
            out.writeObject(restorer);
        }
        try (var in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            session.setAttribute("atmosphere.session.timeout.restorer", in.readObject());
        }
        var resource = suspended();
        hold(resource);
        assertHeldBy(1);
        resource.resume();
        assertHeldBy(0);
    }

    /** Each reads the timeout to restore when the session has no restorer yet: none may read the removed one. */
    @Test
    @Timeout(30)
    void theFirstRequestsOfASessionAgreeOnWhatToRestore() throws Exception {
        for (int round = 0; round < 50; round++) {
            var start = new CyclicBarrier(2);
            session = new FakeHttpSession("session", null, System.currentTimeMillis(), TIMEOUT) {
                @Override
                public int getMaxInactiveInterval() {
                    var interval = super.getMaxInactiveInterval();
                    Thread.yield();
                    return interval;
                }
            };
            var threads = new ArrayList<Thread>();
            var held = new CountDownLatch(2);
            for (int i = 0; i < 2; i++) {
                var resource = suspended();
                threads.add(Thread.ofPlatform().start(() -> {
                    try {
                        start.await();
                        hold(resource);
                        held.countDown();
                        held.await();
                        resource.resume();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }));
            }
            for (var thread : threads) {
                thread.join();
            }
            assertHeldBy(0);
        }
    }
}
