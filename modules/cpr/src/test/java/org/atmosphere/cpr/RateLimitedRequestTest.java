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

import org.atmosphere.handler.AbstractReflectorAtmosphereHandler;
import org.atmosphere.interceptor.AtmosphereResourceLifecycleInterceptor;
import org.atmosphere.interceptor.BroadcastOnPostAtmosphereInterceptor;
import org.atmosphere.interceptor.RateLimitingInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a rate limited request leaves behind, and what is kept of clients that are gone. */
class RateLimitedRequestTest {

    private TrackingIdTestServer server;

    private RateLimitingInterceptor start(int messages, int seconds) throws Exception {
        var limiter = new RateLimitingInterceptor() {
            @Override
            public void configure(AtmosphereConfig config) {
                config.framework().addInitParameter(ApplicationConfig.RATE_LIMIT_MAX_MESSAGES, String.valueOf(messages));
                config.framework().addInitParameter(ApplicationConfig.RATE_LIMIT_WINDOW_SECONDS, String.valueOf(seconds));
                super.configure(config);
            }
        };
        server = new TrackingIdTestServer(limiter, new BroadcastOnPostAtmosphereInterceptor());
        // Leaves the body to the interceptor.
        server.framework.addAtmosphereHandler("/posted", new AbstractReflectorAtmosphereHandler.Default(),
                List.of(new AtmosphereResourceLifecycleInterceptor()));
        return limiter;
    }

    @AfterEach
    void tearDown() {
        server.framework.destroy();
    }

    private void post(String client, String body) throws Exception {
        server.http("/posted", "POST", HeaderConfig.LONG_POLLING_TRANSPORT,
                Map.of(HeaderConfig.X_ATMOSPHERE_TRACKING_ID, client), body);
    }

    @Test
    void aDroppedMessageIsNotBroadcast() throws Exception {
        var limiter = start(1, 3600);
        var listener = server.open("/posted", Map.of());

        post("sender", "one");
        post("sender", "two");
        assertEquals(1, limiter.totalDropped(), "precondition");
        post("other", "three");

        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!listener.written.toString().contains("three") && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals("onethree", listener.written.toString().replaceAll("\\s", ""));
    }

    @Test
    void theClientsOfRequestsThatAreOverAreForgottenOnceIdle() throws Exception {
        var limiter = start(10, 1);
        for (int i = 0; i < 20; i++) {
            post("client-" + i, "hello");
        }
        assertTrue(limiter.trackedClients() >= 20, "each is limited while it is active");

        // The second one past the time the first, at the latest, set for the next eviction.
        Thread.sleep(1100);
        post("late", "hello");
        Thread.sleep(1100);
        post("later", "hello");

        assertEquals(1, limiter.trackedClients());
    }
}
