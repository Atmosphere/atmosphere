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

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** What an interceptor that throws does to its request, and to the interceptors that ran before it. */
class ThrowingInterceptorTest {

    private static final String TRACKING_ID = "0b0a6a0e-6c0e-4b43-b7f9-7c4c5f5f4a55";

    private final List<String> calls = new ArrayList<>();
    private final List<Object> marks = new ArrayList<>();
    private final List<AtmosphereResourceImpl> seen = new ArrayList<>();
    private final List<Boolean> suspendedBy = new ArrayList<>();
    private final List<Integer> statuses = new ArrayList<>();
    private AtmosphereFramework framework;
    private AsynchronousProcessor processor;

    @BeforeEach
    void setUp() {
        framework = new AtmosphereFramework();
        framework.addInitParameter(ApplicationConfig.WEBSOCKET_SUPPRESS_JSR356, "true");
        processor = new AsynchronousProcessor(framework.getAtmosphereConfig()) {
            @Override
            public Action service(AtmosphereRequest req, AtmosphereResponse res) throws IOException, ServletException {
                return action(req, res);
            }
        };
        framework.setAsyncSupport(processor);
        framework.init();
    }

    @AfterEach
    void tearDown() {
        framework.destroy();
    }

    private class Recording extends AtmosphereInterceptorAdapter {
        private final String name;

        Recording(String name) {
            this.name = name;
        }

        @Override
        public Action inspect(AtmosphereResource r) {
            calls.add(name);
            seen.add((AtmosphereResourceImpl) r);
            return Action.CONTINUE;
        }

        @Override
        public void postInspect(AtmosphereResource r) {
            calls.add("post-" + name);
            marks.add(r.getRequest().getAttribute(FrameworkConfig.REJECTED_REQUEST));
            r.suspend();
            suspendedBy.add(r.isSuspended());
            statuses.add(r.getResponse().getStatus());
        }
    }

    private static final class Throwing extends AtmosphereInterceptorAdapter {
        private final Throwable failure;

        Throwing(Throwable failure) {
            this.failure = failure;
        }

        @Override
        public Action inspect(AtmosphereResource r) {
            Throwing.<RuntimeException>sneak(failure);
            return Action.CONTINUE;
        }

        @SuppressWarnings("unchecked") // Throws a checked exception as Kotlin and Scala code can.
        private static <T extends Throwable> void sneak(Throwable t) throws T {
            throw (T) t;
        }
    }

    private AtmosphereResponse dispatch(List<AtmosphereInterceptor> chain, Map<String, Object> attributes)
            throws Exception {
        framework.addAtmosphereHandler("/a", new AtmosphereHandler() {
            @Override
            public void onRequest(AtmosphereResource resource) {
                calls.add("handler");
            }

            @Override
            public void onStateChange(AtmosphereResourceEvent event) {
            }

            @Override
            public void destroy() {
            }
        }, new ArrayList<>(chain));
        // Only the chain under test.
        var installed = framework.getAtmosphereHandlers().get("/a").interceptors();
        installed.clear();
        installed.addAll(chain);
        var request = new AtmosphereRequestImpl.Builder().pathInfo("/a").method("GET")
                .attributes(new java.util.HashMap<>(attributes))
                .headers(new java.util.HashMap<>(Map.of(HeaderConfig.X_ATMOSPHERE_TRACKING_ID, TRACKING_ID,
                        HeaderConfig.X_ATMOSPHERE_TRANSPORT, HeaderConfig.LONG_POLLING_TRANSPORT)))
                .build();
        var response = AtmosphereResponseImpl.newInstance(request);
        assertEquals(Action.TYPE.CANCELLED, processor.service(request, response).type());
        return response;
    }

    static Stream<Throwable> failures() {
        return Stream.of(new IllegalStateException("secret"), new IOException("secret"),
                new AssertionError("secret"), new NoClassDefFoundError("secret"), new StackOverflowError("secret"));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void theRequestIsRefusedAndOnlyWhoRanIsToldOfItsEnd(Throwable failure) throws Exception {
        var throwing = new Throwing(failure);
        var response = dispatch(List.of(new Recording("one"), new Recording("two"), throwing, new Recording("three")),
                Map.of());

        assertEquals(List.of("one", "two", "post-two", "post-one"), calls);
        assertSame(throwing, marks.get(0));
        assertSame(throwing, marks.get(1));
        assertEquals(List.of(false, false), suspendedBy);
        assertEquals(List.of(500, 500), statuses, "what they write is part of the refusal");
        assertEquals(500, response.getStatus());
        var resource = seen.get(0);
        assertEquals(AtmosphereResourceImpl.LifecycleState.CANCELLED, resource.lifecycleState());
        assertNotEquals(TRACKING_ID, resource.uuid(), "it may be the id of another connection");
        assertEquals(0, resource.getBroadcaster(false).getAtmosphereResources().size());
    }

    @Test
    void anInterceptorThatThrowsInPostInspectDoesNotKeepTheOthersFromTheirs() throws Exception {
        dispatch(List.of(new Recording("one"), new Recording("two") {
            @Override
            public void postInspect(AtmosphereResource r) {
                throw new AssertionError("expected");
            }
        }, new Throwing(new IllegalStateException())), Map.of());

        assertEquals(List.of("one", "two", "post-one"), calls);
    }

    @Test
    void anInterceptorThatReturnsCancelledEndsTheChainWithoutPostInspect() throws Exception {
        var response = dispatch(List.of(new Recording("one"), new AtmosphereInterceptorAdapter() {
            @Override
            public Action inspect(AtmosphereResource r) {
                return Action.CANCELLED;
            }
        }, new Recording("three")), Map.of());

        assertEquals(List.of("one"), calls);
        assertEquals(200, response.getStatus());
        assertEquals(TRACKING_ID, seen.get(0).uuid());
    }

    @Test
    void aWebSocketMessageKeepsItsConnectionAndLeavesNoMark() throws Exception {
        var response = dispatch(List.of(new Recording("one"), new Throwing(new IllegalStateException())),
                Map.of(FrameworkConfig.WEBSOCKET_MESSAGE, "true"));

        assertEquals(List.of("one", "post-one"), calls);
        assertNotEquals(500, response.getStatus());
        var resource = seen.get(0);
        assertEquals(TRACKING_ID, resource.uuid());
        assertFalse(resource.isCancelled());
        assertNull(resource.getRequest(false).getAttribute(FrameworkConfig.REJECTED_REQUEST));
    }
}
