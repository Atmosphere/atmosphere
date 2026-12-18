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

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A cancelled model call is one error on the meters, with no prompt counted
 * and no response timed, as a cancelled {@code @AiEndpoint} turn is: on an
 * {@link AiStreamingSession} built directly, with no tracing session under it
 * to meter the turn, whatever the runtime sends on the cancel; and on the
 * {@link AiPipeline} when the cancel lands while the runtime's
 * {@code complete} is between the metrics layer and the session that turns it
 * into the cancelled terminal.
 */
class CancelledCallMeteredOnceTest {

    private static final String UUID = "uuid-cancelled-call-metered";

    private MeterRegistry registry;
    private MicrometerAiMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerAiMetrics(registry, "test");
    }

    @AfterEach
    void tearDown() {
        AiStreamingSession.removeAllForResource(UUID);
        registry.close();
    }

    @Test
    void aDirectSessionCallTheRuntimeCompletesOnCancelCountsOneError() throws Exception {
        var client = cancelDirectSessionCall(OnCancel.COMPLETE);

        assertCancelledCallMetered(client);
    }

    @Test
    void aDirectSessionCallTheRuntimeEndsSilentlyOnCancelCountsOneError() throws Exception {
        var client = cancelDirectSessionCall(OnCancel.NOTHING);

        assertCancelledCallMetered(client);
    }

    @Test
    void aDirectSessionCallTheRuntimeFailsOnCancelCountsOneCancel() throws Exception {
        var client = cancelDirectSessionCall(OnCancel.ERROR);

        assertCancelledCallMetered(client);
    }

    @Test
    void aCancelLandingBetweenTheMetricsLayerAndTheCancelSessionCountsOneError() throws Exception {
        var client = new CollectingSession("pipeline-race");
        var cancelSession = new PipelineCancelSession(client);
        var reached = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        // Holds the runtime's complete after the metrics layer saw it and
        // before the cancel session does.
        var gate = new DelegatingStreamingSession(cancelSession) {
            @Override
            public void complete() {
                reached.countDown();
                awaitOrFail(proceed);
                super.complete();
            }
        };
        var meter = new MetricsCapturingSession(gate, metrics, "model", "runtime");
        cancelSession.meteredBy(meter);

        var runtimeThread = Thread.startVirtualThread(() -> {
            meter.send("partial");
            meter.complete();
        });
        assertTrue(reached.await(10, TimeUnit.SECONDS), "the complete must reach the gate");
        cancelSession.cancel(RunCancelledException.Reason.CALLER);
        proceed.countDown();
        assertTrue(runtimeThread.join(java.time.Duration.ofSeconds(10)), "the complete must return");

        assertCancelledCallMetered(client);
    }

    @Test
    void aCancelAfterTheCompleteReachedTheClientCountsTheAnsweredPrompt() throws Exception {
        var reached = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        // Holds the complete once it went through the cancel session, which
        // then lets it reach the client as it is.
        var client = new CollectingSession("pipeline-answered");
        var heldClient = new DelegatingStreamingSession(client) {
            @Override
            public void complete() {
                super.complete();
                reached.countDown();
                awaitOrFail(proceed);
            }
        };
        var cancelSession = new PipelineCancelSession(heldClient);
        var meter = new MetricsCapturingSession(cancelSession, metrics, "model", "runtime");
        cancelSession.meteredBy(meter);

        var runtimeThread = Thread.startVirtualThread(() -> {
            meter.send("answer");
            meter.complete();
        });
        assertTrue(reached.await(10, TimeUnit.SECONDS), "the complete must reach the client");
        cancelSession.cancel(RunCancelledException.Reason.CALLER);
        proceed.countDown();
        assertTrue(runtimeThread.join(java.time.Duration.ofSeconds(10)), "the complete must return");

        assertNull(client.failure(), "the client got the complete");
        assertEquals(1.0, counterSum("atmosphere.ai.prompts.total"), "the answered prompt is counted");
        assertEquals(1L, timerCount("atmosphere.ai.response.duration"));
        assertEquals(0.0, counterSum("atmosphere.ai.errors.total"), errorTags());
    }

    /** Stream a call on a directly built session and cancel it as an operator does. */
    private CollectingSession cancelDirectSessionCall(OnCancel onCancel) throws Exception {
        var resource = mock(AtmosphereResource.class);
        when(resource.uuid()).thenReturn(UUID);
        when(resource.getRequest()).thenReturn(mock(AtmosphereRequest.class));
        var client = new CollectingSession("direct-cancel");
        var runtime = new HeldRuntime(onCancel);
        var session = new AiStreamingSession(client, runtime, "", null, List.of(), resource,
                null, null, List.of(), List.of(), metrics, null);
        AiStreamingSession.registerActive(session);
        var streamed = new CompletableFuture<Void>();
        Thread.startVirtualThread(() -> {
            try {
                session.stream("explain");
                streamed.complete(null);
            } catch (Throwable t) {
                streamed.completeExceptionally(t);
            }
        });
        runtime.inFlight.get(10, TimeUnit.SECONDS);
        // stream() publishes the handle right after executeWithHandle returns.
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (session.currentHandle() == null && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        AiStreamingSession.cancelInflightForResource(UUID);
        streamed.get(10, TimeUnit.SECONDS);
        return client;
    }

    /** The meters of a cancelled {@code @AiEndpoint} turn: one end, the cancel, counted as an error. */
    private void assertCancelledCallMetered(CollectingSession client) {
        assertTrue(client.failure() instanceof RunCancelledException,
                "the client sees the cancelled terminal: " + client.failure());
        assertEquals(1.0, counterSum("atmosphere.ai.errors.total"),
                "the cancel is the call's one error: " + errorTags());
        var cancelType = ProviderErrorClassifier.errorType(client.failure());
        assertEquals(1.0, registry.find("atmosphere.ai.errors.total").tag("error_type", cancelType)
                .counters().stream().mapToDouble(Counter::count).sum(),
                "the error is the cancel's (" + cancelType + "), not one the runtime reported: " + errorTags());
        assertEquals(0.0, counterSum("atmosphere.ai.prompts.total"), "a cancelled call is not an answered prompt");
        assertEquals(0L, timerCount("atmosphere.ai.response.duration"), "a cancelled call is not timed as answered");
    }

    private static void awaitOrFail(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the test never released the gate");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private double counterSum(String name) {
        return registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }

    private long timerCount(String name) {
        return registry.find(name).timers().stream().mapToLong(Timer::count).sum();
    }

    private String errorTags() {
        return registry.find("atmosphere.ai.errors.total").counters().stream()
                .map(c -> c.getId().getTags() + "=" + c.count())
                .toList().toString();
    }

    private enum OnCancel { COMPLETE, NOTHING, ERROR }

    /** Streams one text, holds the call open, and on cancel does what {@link OnCancel} says. */
    private static final class HeldRuntime implements AgentRuntime {
        final CompletableFuture<Void> inFlight = new CompletableFuture<>();
        private final OnCancel onCancel;

        HeldRuntime(OnCancel onCancel) {
            this.onCancel = onCancel;
        }

        @Override public String name() { return "held"; }
        @Override public boolean isAvailable() { return true; }
        @Override public int priority() { return 0; }
        @Override public void configure(AiConfig.LlmSettings settings) { }
        @Override public Set<AiCapability> capabilities() {
            return Set.of(AiCapability.TEXT_STREAMING);
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            throw new UnsupportedOperationException("dispatched through executeWithHandle");
        }

        @Override
        public ExecutionHandle executeWithHandle(AgentExecutionContext context, StreamingSession session) {
            var handle = new ExecutionHandle.Settable(() -> {
                switch (onCancel) {
                    case COMPLETE -> session.complete();
                    case ERROR -> session.error(new IllegalStateException("stream closed"));
                    case NOTHING -> {
                        // Sends no terminal: the session ends the call itself.
                    }
                }
            });
            session.send("partial");
            inFlight.complete(null);
            return handle;
        }
    }
}
