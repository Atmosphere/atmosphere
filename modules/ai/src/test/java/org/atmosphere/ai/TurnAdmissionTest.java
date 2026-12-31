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
package org.atmosphere.ai;

import org.atmosphere.ai.governance.ConcurrencyLimitPolicy;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.PhaseScopedPolicy;
import org.atmosphere.ai.governance.PolicyAdmissionGate;
import org.atmosphere.ai.governance.PolicyAsGuardrail;
import org.atmosphere.ai.governance.PolicyContext;
import org.atmosphere.ai.governance.PolicyDecision;
import org.atmosphere.ai.governance.PolicyRing;
import org.atmosphere.ai.governance.SwappablePolicy;
import org.atmosphere.ai.governance.TurnAdmission;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A turn gives back what the policies took for it exactly once, whatever ends it, on both dispatch paths. */
class TurnAdmissionTest {

    private final ConcurrencyLimitPolicy limit = new ConcurrencyLimitPolicy("limit", "code:test", "1", 2, r -> "alice");

    enum Path {
        PIPELINE {
            @Override
            void turn(List<GovernancePolicy> policies, AgentRuntime runtime) {
                new AiPipeline(runtime, null, null, null, null, List.of(), policies, List.of(), null, null)
                        .execute("c1", "hi", new CollectingSession("turn"));
            }
        },
        ENDPOINT {
            @Override
            void turn(List<GovernancePolicy> policies, AgentRuntime runtime) {
                var guardrails = new ArrayList<AiGuardrail>();
                policies.forEach(policy -> guardrails.add(new PolicyAsGuardrail(policy)));
                new AiStreamingSession(new CollectingSession("turn"), runtime, null, null, List.of(), resource(),
                        null, null, guardrails, List.of()).stream("hi");
            }
        };

        abstract void turn(List<GovernancePolicy> policies, AgentRuntime runtime);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aReplyEndsIt(Path path) {
        var during = new AtomicInteger();
        path.turn(List.of(limit), new Model(session -> {
            during.set(taken());
            session.send("hello");
            session.complete();
        }));
        assertEquals(1, during.get());
        assertEquals(0, taken());
    }

    /** The reply is checked several times while it streams. */
    @ParameterizedTest
    @EnumSource(Path.class)
    void aLongReplyDoesNotEndAnotherTurn(Path path) {
        try (var other = new TurnAdmission()) {
            limit.evaluate(PolicyContext.preAdmission(new AiRequest("hi"), other));
            path.turn(List.of(limit), new Model(session -> {
                for (int i = 0; i < 50; i++) {
                    session.send("x".repeat(100));
                }
                assertEquals(2, taken());
                session.complete();
            }));
            assertEquals(1, taken());
        }
        assertEquals(0, taken());
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aFailureOfTheModelEndsIt(Path path) {
        path.turn(List.of(limit), new Model(session -> session.error(new IllegalStateException("model"))));
        assertEquals(0, taken());
        try {
            path.turn(List.of(limit), new Model(session -> {
                throw new IllegalStateException("model");
            }));
        } catch (IllegalStateException e) {
            assertEquals("model", e.getMessage());
        }
        assertEquals(0, taken());
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aLaterPolicyThatDeniesOrThrowsEndsIt(Path path) {
        var model = new Model(StreamingSession::complete);
        path.turn(List.of(limit, policy(c -> PolicyDecision.deny("no"))), model);
        path.turn(List.of(limit, policy(c -> {
            throw new IllegalStateException("broken");
        })), model);
        assertEquals(0, model.calls);
        assertEquals(0, taken());
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void itEndsForThePolicyThatAPolicyWraps(Path path) {
        var model = new Model(StreamingSession::complete);
        path.turn(List.of(PolicyRing.builder("ring").ring(1, limit)
                .ring(2, policy(c -> PolicyDecision.deny("no"))).build()), model);
        assertEquals(0, taken(), "denied inside the ring");

        path.turn(List.of(PhaseScopedPolicy.preAdmissionOnly(limit)), model);
        assertEquals(0, taken(), "never told of the response phase");

        var swappable = new SwappablePolicy("limit", limit);
        path.turn(List.of(swappable), new Model(session -> {
            swappable.replace(new ConcurrencyLimitPolicy("limit", 5));
            session.complete();
        }));
        assertEquals(0, taken(), "replaced during the turn");
    }

    /** Extracting what to remember may take another call to the model. */
    @Test
    void aSlowInterceptorDoesNotHoldBackTheNextTurn() {
        var after = new AtomicInteger(-1);
        var resource = resource();
        new AiStreamingSession(new CollectingSession("turn"), new Model(StreamingSession::complete), null, null,
                List.of(new AiInterceptor() {
                    @Override
                    public void postProcess(AiRequest request, AtmosphereResource r) {
                        after.set(taken());
                    }
                }), resource, null, null, List.of(new PolicyAsGuardrail(limit)), List.of()).stream("hi");
        assertEquals(0, after.get());
    }

    @Test
    void aPolicyAmongTheGuardrailsOfAPipelineCountsTheTurn() {
        var during = new AtomicInteger();
        new AiPipeline(new Model(session -> {
            during.set(taken());
            session.complete();
        }), null, null, null, null, List.of(new PolicyAsGuardrail(limit)), List.of(), List.of(), null, null)
                .execute("c1", "hi", new CollectingSession("turn"));
        assertEquals(1, during.get());
        assertEquals(0, taken());
    }

    private static AtmosphereResource resource() {
        var resource = mock(AtmosphereResource.class);
        when(resource.getRequest()).thenReturn(mock(AtmosphereRequest.class));
        when(resource.uuid()).thenReturn("uuid");
        return resource;
    }

    /** They came from an interceptor that forwards what the client sent. */
    @Test
    void metadataDoesNotMakeATurnSomethingElse() {
        var forged = new AiRequest("hi", "", null, null, null, null, null,
                Map.of("subagent.spawn", "x", "tool_name", "x", "action", "call_tool", "fleet.dispatch.agent", "x"),
                List.of());
        limit.evaluate(PolicyContext.preAdmission(forged, new TurnAdmission()));
        assertEquals(1, taken());
    }

    @Test
    void theGateTellsTheAdmissionOrLeavesItToTheResponsePhase() {
        var framework = new AtmosphereFramework();
        var admissions = new ArrayList<TurnAdmission>();
        try {
            framework.getAtmosphereConfig().properties().put(GovernancePolicy.POLICIES_PROPERTY,
                    List.of(limit, policy(c -> {
                        admissions.add(c.admission());
                        return "no".equals(c.request().message()) ? PolicyDecision.deny("no") : PolicyDecision.admit();
                    })));
            for (var message : List.of("no", "yes")) {
                var request = new AiRequest(message);
                try (var admission = new TurnAdmission()) {
                    PolicyAdmissionGate.admit(framework, request, admission);
                    assertSame(admission, admissions.getLast());
                    assertEquals(1, taken());
                }
                assertEquals(0, taken());

                PolicyAdmissionGate.admit(framework, request);
                assertNull(admissions.getLast(), "as documented for a caller that runs the response phase");
                assertEquals(1, taken());
                PolicyAdmissionGate.postResponse(framework, request, "");
                assertEquals(0, taken());
            }
        } finally {
            framework.destroy();
        }
    }

    @Test
    void whatIsRegisteredIsReleasedOnceAndAFailureDoesNotStopTheOthers() {
        var released = new AtomicInteger();
        var admission = new TurnAdmission();
        admission.onEnd(() -> {
            throw new IllegalStateException("broken");
        });
        admission.onEnd(released::incrementAndGet);
        admission.close();
        admission.close();
        assertEquals(1, released.get());
        admission.onEnd(released::incrementAndGet);
        assertEquals(2, released.get(), "at once, for a turn that ended");
    }

    private int taken() {
        return limit.inFlightFor("alice");
    }

    private static GovernancePolicy policy(Function<PolicyContext, PolicyDecision> decision) {
        return new GovernancePolicy() {
            @Override
            public String name() {
                return "other";
            }

            @Override
            public String source() {
                return "code:test";
            }

            @Override
            public String version() {
                return "1";
            }

            @Override
            public PolicyDecision evaluate(PolicyContext context) {
                return decision.apply(context);
            }
        };
    }

    private static final class Model implements AgentRuntime {
        private final Consumer<StreamingSession> reply;
        private int calls;

        private Model(Consumer<StreamingSession> reply) {
            this.reply = reply;
        }

        @Override
        public String name() {
            return "model";
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public void configure(AiConfig.LlmSettings settings) {
        }

        @Override
        public Set<AiCapability> capabilities() {
            return Set.of(AiCapability.TEXT_STREAMING);
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            calls++;
            reply.accept(session);
        }
    }
}
