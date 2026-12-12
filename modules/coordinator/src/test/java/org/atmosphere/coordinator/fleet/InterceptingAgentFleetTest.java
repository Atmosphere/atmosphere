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
package org.atmosphere.coordinator.fleet;

import org.atmosphere.coordinator.transport.AgentTransport;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class InterceptingAgentFleetTest {

    private AgentFleet buildFleet(AgentTransport transport) {
        when(transport.isAvailable()).thenReturn(true);
        when(transport.send(any(), any(), any())).thenReturn(
                new AgentResult("research", "web_search", "ok", Map.of(),
                        Duration.ofMillis(5), true));

        var proxies = new LinkedHashMap<String, AgentProxy>();
        proxies.put("research",
                new DefaultAgentProxy("research", "1.0.0", 1, true, transport));
        return new DefaultAgentFleet(proxies);
    }

    @Test
    void proceedDispatchesToDelegate() {
        var transport = mock(AgentTransport.class);
        var fleet = buildFleet(transport)
                .withInterceptor(call -> FleetInterceptor.Decision.proceed());

        var result = fleet.agent("research").call("web_search", Map.of("q", "hi"));
        assertTrue(result.success());
        verify(transport, times(1)).send(any(), any(), any());
    }

    @Test
    void denySkipsTransportHopAndReturnsSyntheticFailure() {
        var transport = mock(AgentTransport.class);
        var fleet = buildFleet(transport)
                .withInterceptor(call -> FleetInterceptor.Decision.deny("off-scope skill"));

        var result = fleet.agent("research").call("write_code", Map.of("lang", "python"));
        assertFalse(result.success(),
                "fleet-interceptor deny must produce a failed AgentResult");
        assertTrue(result.text().contains("off-scope skill"));
        verify(transport, never()).send(any(), any(), any());
    }

    @Test
    void rewriteForwardsModifiedCallToDelegate() {
        var transport = mock(AgentTransport.class);
        when(transport.isAvailable()).thenReturn(true);
        // Capture the args the transport actually sees so we prove the
        // rewrite made it through.
        var sentArgs = new java.util.concurrent.atomic.AtomicReference<Map<String, Object>>();
        when(transport.send(any(), any(), any())).thenAnswer(inv -> {
            sentArgs.set(inv.getArgument(2));
            return new AgentResult("research", "web_search", "ok",
                    Map.of(), Duration.ofMillis(5), true);
        });
        var proxies = new LinkedHashMap<String, AgentProxy>();
        proxies.put("research",
                new DefaultAgentProxy("research", "1.0.0", 1, true, transport));
        var fleet = new DefaultAgentFleet(proxies)
                .withInterceptor(call -> {
                    var scrubbed = new LinkedHashMap<>(call.args());
                    scrubbed.put("q", "[redacted]");
                    return FleetInterceptor.Decision.rewrite(
                            new AgentCall(call.agentName(), call.skill(), scrubbed));
                });

        var result = fleet.agent("research").call("web_search", Map.of("q", "ssn 123-45-6789"));
        assertTrue(result.success());
        assertEquals("[redacted]", sentArgs.get().get("q"),
                "transport must observe the rewritten args, not the original");
    }

    @Test
    void chainShortCircuitsOnFirstDeny() {
        var transport = mock(AgentTransport.class);
        var firstRan = new AtomicInteger();
        var secondRan = new AtomicInteger();
        var fleet = buildFleet(transport)
                .withInterceptor(call -> {
                    firstRan.incrementAndGet();
                    return FleetInterceptor.Decision.deny("first blocks");
                })
                .withInterceptor(call -> {
                    secondRan.incrementAndGet();
                    return FleetInterceptor.Decision.proceed();
                });

        fleet.agent("research").call("web_search", Map.of());
        assertEquals(1, firstRan.get());
        assertEquals(0, secondRan.get(),
                "second interceptor must not run after first denies");
    }

    @Test
    void chainAppliesRewritesInOrder() {
        var transport = mock(AgentTransport.class);
        when(transport.send(any(), any(), any())).thenReturn(
                new AgentResult("research", "web_search", "ok",
                        Map.of(), Duration.ofMillis(5), true));

        var seenBySecond = new AtomicInteger();
        var fleet = buildFleet(transport)
                .withInterceptor(call -> FleetInterceptor.Decision.rewrite(
                        new AgentCall(call.agentName(), call.skill(),
                                Map.of("stage", "first"))))
                .withInterceptor(call -> {
                    if ("first".equals(call.args().get("stage"))) {
                        seenBySecond.incrementAndGet();
                    }
                    return FleetInterceptor.Decision.rewrite(
                            new AgentCall(call.agentName(), call.skill(),
                                    Map.of("stage", "second")));
                });

        fleet.agent("research").call("web_search", Map.of("stage", "initial"));
        assertEquals(1, seenBySecond.get(),
                "second interceptor must observe the first interceptor's rewrite");
    }

    @Test
    void parallelDispatchHonoursInterceptorPerCall() {
        var transport = mock(AgentTransport.class);
        when(transport.send(any(), any(), any())).thenReturn(
                new AgentResult("research", "web_search", "ok",
                        Map.of(), Duration.ofMillis(5), true));

        var fleet = buildFleet(transport)
                .withInterceptor(call -> "blocked".equals(call.args().get("flag"))
                        ? FleetInterceptor.Decision.deny("blocked by flag")
                        : FleetInterceptor.Decision.proceed());

        var results = fleet.parallel(
                new AgentCall("research", "web_search", Map.of("flag", "blocked")),
                new AgentCall("research", "web_search", Map.of("flag", "ok"))
        );
        // Keyed like DefaultAgentFleet.parallel: the repeated agent gets
        // "research#2", so the denied call and the dispatched one both survive.
        assertEquals(List.of("research", "research#2"), List.copyOf(results.keySet()));
        assertFalse(results.get("research").success());
        assertTrue(results.get("research").text().contains("blocked by flag"));
        assertTrue(results.get("research#2").success());
        verify(transport, times(1)).send(any(), any(), any());
    }

    @Test
    void parallelKeepsCallOrderWhenAnEarlierCallIsDispatchedAndALaterOneDenied() {
        var writerTransport = mock(AgentTransport.class);
        when(writerTransport.isAvailable()).thenReturn(true);
        when(writerTransport.send(any(), any(), any())).thenReturn(
                new AgentResult("writer", "draft", "drafted", Map.of(),
                        Duration.ofMillis(5), true));
        var researchTransport = mock(AgentTransport.class);
        when(researchTransport.isAvailable()).thenReturn(true);
        var proxies = new LinkedHashMap<String, AgentProxy>();
        proxies.put("writer", new DefaultAgentProxy("writer", "1.0.0", 1, true, writerTransport));
        proxies.put("research",
                new DefaultAgentProxy("research", "1.0.0", 1, true, researchTransport));
        var fleet = new DefaultAgentFleet(proxies)
                .withInterceptor(call -> "research".equals(call.agentName())
                        ? FleetInterceptor.Decision.deny("research is off")
                        : FleetInterceptor.Decision.proceed());

        var results = fleet.parallel(
                new AgentCall("writer", "draft", Map.of()),
                new AgentCall("research", "web_search", Map.of()),
                new AgentCall("writer", "draft", Map.of()));

        assertEquals(List.of("writer", "research", "writer#2"), List.copyOf(results.keySet()),
                "results follow the order of the calls as given");
        assertTrue(results.get("writer").success());
        assertFalse(results.get("research").success());
        assertTrue(results.get("writer#2").success());
        verify(researchTransport, never()).send(any(), any(), any());
        verify(writerTransport, times(2)).send(any(), any(), any());
    }

    @Test
    void parallelResultsFollowCallOrderAcrossManyAgents() {
        var transport = mock(AgentTransport.class);
        when(transport.isAvailable()).thenReturn(true);
        when(transport.send(any(), any(), any())).thenReturn(
                new AgentResult("any", "work", "done", Map.of(), Duration.ofMillis(1), true));
        var proxies = new LinkedHashMap<String, AgentProxy>();
        var calls = new java.util.ArrayList<AgentCall>();
        var expected = new java.util.ArrayList<String>();
        // Calls in the reverse of declaration order, every third one denied.
        for (int i = 11; i >= 0; i--) {
            proxies.put("agent" + i, new DefaultAgentProxy("agent" + i, "1.0.0", 1, true, transport));
        }
        for (int i = 0; i < 12; i++) {
            calls.add(new AgentCall("agent" + i, "work", Map.of("i", i)));
            expected.add("agent" + i);
        }
        var fleet = new DefaultAgentFleet(proxies)
                .withInterceptor(call -> ((Integer) call.args().get("i")) % 3 == 0
                        ? FleetInterceptor.Decision.deny("every third")
                        : FleetInterceptor.Decision.proceed());

        var results = fleet.parallel(calls.toArray(AgentCall[]::new));

        assertEquals(expected, List.copyOf(results.keySet()));
        for (int i = 0; i < 12; i++) {
            assertEquals(i % 3 != 0, results.get("agent" + i).success(), "agent" + i);
        }
    }

    /**
     * A rewrite that sends a call of a repeated agent to another agent: the
     * wrapped fleet keys its results over the rewritten calls, and each result
     * comes back under the key of the call as given.
     */
    @Test
    void parallelMapsTheResultOfACallRewrittenToAnotherAgentBackToItsOwnKey() {
        var research = mock(AgentTransport.class);
        when(research.isAvailable()).thenReturn(true);
        when(research.send(any(), any(), any())).thenAnswer(invocation -> new AgentResult("research",
                invocation.getArgument(1), "research " + invocation.getArgument(2), Map.of(),
                Duration.ofMillis(1), true));
        var writer = mock(AgentTransport.class);
        when(writer.isAvailable()).thenReturn(true);
        when(writer.send(any(), any(), any())).thenAnswer(invocation -> new AgentResult("writer",
                invocation.getArgument(1), "writer " + invocation.getArgument(2), Map.of(),
                Duration.ofMillis(1), true));
        var proxies = new LinkedHashMap<String, AgentProxy>();
        proxies.put("research", new DefaultAgentProxy("research", "1.0.0", 1, true, research));
        proxies.put("writer", new DefaultAgentProxy("writer", "1.0.0", 1, true, writer));
        var fleet = new DefaultAgentFleet(proxies)
                .withInterceptor(call -> Integer.valueOf(2).equals(call.args().get("n"))
                        ? FleetInterceptor.Decision.rewrite(new AgentCall("writer", "draft", call.args()))
                        : FleetInterceptor.Decision.proceed());

        var results = fleet.parallel(
                new AgentCall("research", "search", Map.of("n", 1)),
                new AgentCall("research", "search", Map.of("n", 2)),
                new AgentCall("writer", "draft", Map.of("n", 3)));

        assertEquals(List.of("research", "research#2", "writer"), List.copyOf(results.keySet()));
        assertEquals("research {n=1}", results.get("research").text());
        assertTrue(results.get("research#2").success(), results.get("research#2").text());
        assertEquals("writer {n=2}", results.get("research#2").text(), "the rewritten call's result");
        assertEquals("writer {n=3}", results.get("writer").text());
        verify(research, times(1)).send(any(), any(), any());
        verify(writer, times(2)).send(any(), any(), any());
    }

    /** A wrapped fleet that keys its results otherwise: a call it has no result for fails, it is not dropped. */
    @Test
    void parallelReportsACallTheWrappedFleetReturnedNoResultFor() {
        var transport = mock(AgentTransport.class);
        var base = buildFleet(transport);
        var otherKeys = new AgentFleet() {
            @Override
            public AgentProxy agent(String name) {
                return base.agent(name);
            }

            @Override
            public List<AgentProxy> agents() {
                return base.agents();
            }

            @Override
            public List<AgentProxy> available() {
                return base.available();
            }

            @Override
            public AgentCall call(String agentName, String skill, Map<String, Object> args) {
                return base.call(agentName, skill, args);
            }

            @Override
            public Map<String, AgentResult> parallel(AgentCall... calls) {
                var results = new LinkedHashMap<String, AgentResult>();
                base.parallel(calls).forEach((key, result) -> results.put("result:" + key, result));
                return results;
            }

            @Override
            public AgentResult pipeline(AgentCall... calls) {
                return base.pipeline(calls);
            }

            @Override
            public AgentResult route(AgentResult input, java.util.function.Consumer<RoutingSpec> spec) {
                return base.route(input, spec);
            }
        };
        var fleet = new InterceptingAgentFleet(otherKeys, List.of(call -> FleetInterceptor.Decision.proceed()));

        var results = fleet.parallel(new AgentCall("research", "web_search", Map.of()));

        assertEquals(List.of("research"), List.copyOf(results.keySet()));
        assertFalse(results.get("research").success());
        assertTrue(results.get("research").text().contains("Wrapped fleet returned no result for 'research'"),
                results.get("research").text());
    }

    @Test
    void routeDispatchRunsTheInterceptorChain() {
        var transport = mock(AgentTransport.class);
        var seen = new AtomicInteger();
        var fleet = buildFleet(transport)
                .withInterceptor(call -> {
                    seen.incrementAndGet();
                    return FleetInterceptor.Decision.deny("routes are governed too");
                });
        var input = new AgentResult("triage", "classify", "weather", Map.of(),
                Duration.ZERO, true);

        var routed = fleet.route(input, route -> route
                .when(r -> r.text().contains("weather"),
                        new AgentCall("research", "web_search", Map.of("q", "forecast"))));

        assertEquals(1, seen.get(), "the routed dispatch must go through the interceptor");
        assertFalse(routed.success());
        assertTrue(routed.text().contains("routes are governed too"));
        verify(transport, never()).send(any(), any(), any());
    }

    @Test
    void nullInterceptorRejected() {
        var fleet = buildFleet(mock(AgentTransport.class));
        assertThrows(IllegalArgumentException.class, () -> fleet.withInterceptor(null));
    }

    @Test
    void multipleInterceptorsComposeWithoutExtraWrapping() {
        var fleet = buildFleet(mock(AgentTransport.class));
        var wrapped1 = fleet.withInterceptor(call -> FleetInterceptor.Decision.proceed());
        var wrapped2 = wrapped1.withInterceptor(call -> FleetInterceptor.Decision.proceed());
        assertTrue(wrapped2 instanceof InterceptingAgentFleet,
                "chained calls reuse the outer InterceptingAgentFleet");
        assertEquals(2, ((InterceptingAgentFleet) wrapped2).interceptors().size());
    }
}
