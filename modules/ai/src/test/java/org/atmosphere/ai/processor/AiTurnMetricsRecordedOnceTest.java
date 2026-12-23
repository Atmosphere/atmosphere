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
package org.atmosphere.ai.processor;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiCapability;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiInterceptor;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.AiStreamingSession;
import org.atmosphere.ai.CollectingSession;
import org.atmosphere.ai.ExecutionHandle;
import org.atmosphere.ai.MicrometerAiMetrics;
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.TokenUsage;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.tool.DefaultToolRegistry;
import org.atmosphere.config.managed.AnnotatedLifecycle;
import org.atmosphere.container.BlockingIOCometSupport;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.DefaultBroadcaster;
import org.atmosphere.cpr.DefaultBroadcasterFactory;
import org.atmosphere.util.ExecutorsFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * One prompt is one turn on the meters: {@code atmosphere.ai.prompts.total},
 * the prompt and response duration timers and {@code atmosphere.ai.errors.total}
 * move by one per turn, on the {@code @AiEndpoint} path (the endpoint's
 * tracing session and the dispatch's metrics layer both wrap the turn there)
 * as on the {@link AiPipeline} path, for a turn that ends well and for one
 * that fails. Two prompts to a Quarkus sample read {@code prompts_total=4}
 * before the turn was metered once. The turns run through the real
 * {@link AiEndpointHandler} and a real {@link SimpleMeterRegistry}.
 */
// Constructs a real AtmosphereResourceImpl via the deprecated 6-arg
// constructor — the same harness AiEndpointHandlerFactsCachePrefixTest uses.
// No non-deprecated public constructor builds a standalone resource for an
// isolated unit test.
@SuppressWarnings("deprecation")
class AiTurnMetricsRecordedOnceTest {

    private static volatile CountDownLatch turnDone;

    private AtmosphereConfig config;
    private DefaultBroadcasterFactory factory;
    private Broadcaster room;
    private MeterRegistry registry;
    private MicrometerAiMetrics metrics;

    @BeforeEach
    void setUp() {
        config = new AtmosphereFramework().getAtmosphereConfig();
        factory = new DefaultBroadcasterFactory();
        factory.configure(DefaultBroadcaster.class, "NEVER", config);
        config.framework().setBroadcasterFactory(factory);
        room = factory.get(DefaultBroadcaster.class, "/ai/meters");
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerAiMetrics(registry, "test");
        turnDone = new CountDownLatch(1);
    }

    @AfterEach
    void tearDown() {
        room.destroy();
        factory.destroy();
        ExecutorsFactory.reset(config);
        registry.close();
    }

    @Test
    void aStreamedEndpointTurnIsCountedOnce() throws Exception {
        runEndpointTurn(StreamingEndpoint.class, new AnsweringRuntime());

        assertEquals(1.0, counterSum("atmosphere.ai.prompts.total"), "one prompt, one count");
        assertEquals(1L, timerCount("atmosphere.ai.prompt.duration"), "one prompt, one time to first text");
        assertEquals(1L, timerCount("atmosphere.ai.response.duration"), "one prompt, one response time");
        assertEquals(2.0, counterSum("atmosphere.ai.streaming_texts.total"), "the two texts the runtime sent");
        assertEquals(0.0, counterSum("atmosphere.ai.errors.total"), "a turn that ended well counts no error");
        assertEquals(10.0, tokens("input"), "the call's input tokens, once");
        assertEquals(5.0, tokens("output"), "the call's output tokens, once");
        assertEquals(1L, timerCount("atmosphere.ai.tool.duration"), "one tool call, one timing");
    }

    @Test
    void anEndpointTurnAnsweredWithoutTheRuntimeIsStillCountedOnce() throws Exception {
        runEndpointTurn(DirectEndpoint.class, new AnsweringRuntime());

        assertEquals(1.0, counterSum("atmosphere.ai.prompts.total"));
        assertEquals(1L, timerCount("atmosphere.ai.prompt.duration"));
        assertEquals(1L, timerCount("atmosphere.ai.response.duration"));
    }

    @Test
    void aFailedEndpointTurnCountsOneErrorAndNoPrompt() throws Exception {
        // As AbstractAgentRuntime fails a call: the session ends with the
        // failure, then the exception is thrown to the caller.
        runEndpointTurn(StreamingEndpoint.class, new FailingRuntime(true));

        assertEquals(1.0, counterSum("atmosphere.ai.errors.total"),
                "one failed turn, one error across all error types: " + errorTags());
        assertEquals(0.0, counterSum("atmosphere.ai.prompts.total"), "a failed turn is not timed as answered");
        assertEquals(0L, timerCount("atmosphere.ai.response.duration"));
    }

    @Test
    void anEndpointTurnTheRuntimeEndsWithAnErrorCountsOneError() throws Exception {
        // A runtime that reports the failure through the session and returns.
        runEndpointTurn(StreamingEndpoint.class, new FailingRuntime(false));

        assertEquals(1.0, counterSum("atmosphere.ai.errors.total"),
                "one failed turn, one error across all error types: " + errorTags());
        assertEquals(0.0, counterSum("atmosphere.ai.prompts.total"));
    }

    @Test
    void aCancelledEndpointTurnIsCountedOnce() throws Exception {
        // The runtime completes its session when cancelled, as the runtime
        // bridges do; the turn still ends once, in its cancelled terminal.
        var runtime = new CompletingOnCancelRuntime();
        var promptMethod = StreamingEndpoint.class.getDeclaredMethod("onPrompt", String.class, StreamingSession.class);
        var handler = new AiEndpointHandler(new StreamingEndpoint(), promptMethod, 30_000L,
                "system", "/ai/meters", runtime, List.<AiInterceptor>of(),
                null, AnnotatedLifecycle.scan(StreamingEndpoint.class),
                new DefaultToolRegistry(), List.of(), List.of(), metrics);
        try {
            var resource = subscriber();
            handler.dispatchPrompt(resource, "hello");
            assertTrue(runtime.inFlight.await(10, TimeUnit.SECONDS), "the model call must start");
            AiStreamingSession.cancelInflightForResource(resource.uuid());
            assertTrue(turnDone.await(10, TimeUnit.SECONDS), "the cancelled turn must end");
        } finally {
            handler.destroy();
        }

        var turns = counterSum("atmosphere.ai.prompts.total") + counterSum("atmosphere.ai.errors.total");
        assertEquals(1.0, turns, "one cancelled turn, one end on the meters: prompts="
                + counterSum("atmosphere.ai.prompts.total") + " errors=" + errorTags());
        assertEquals(0L, timerCount("atmosphere.ai.response.duration"),
                "a cancelled turn is not timed as answered");
    }

    @Test
    void aPipelineTurnIsCountedOnce() {
        var pipeline = new AiPipeline(new AnsweringRuntime(), "system", null,
                null, null, List.of(), List.of(), metrics);

        pipeline.execute("client-1", "hello", new CollectingSession("pipeline-ok"));

        assertEquals(1.0, counterSum("atmosphere.ai.prompts.total"));
        assertEquals(1L, timerCount("atmosphere.ai.prompt.duration"));
        assertEquals(1L, timerCount("atmosphere.ai.response.duration"));
        assertEquals(0.0, counterSum("atmosphere.ai.errors.total"));
        assertEquals(10.0, tokens("input"));
        assertEquals(1L, timerCount("atmosphere.ai.tool.duration"));
    }

    @Test
    void aFailedPipelineTurnCountsOneError() {
        var pipeline = new AiPipeline(new FailingRuntime(true), "system", null,
                null, null, List.of(), List.of(), metrics);

        assertThrows(IllegalStateException.class,
                () -> pipeline.execute("client-1", "hello", new CollectingSession("pipeline-fail")));

        assertEquals(1.0, counterSum("atmosphere.ai.errors.total"),
                "one failed turn, one error across all error types: " + errorTags());
        assertEquals(0.0, counterSum("atmosphere.ai.prompts.total"));
    }

    @Test
    void aCancelledPipelineTurnTheRuntimeCompletesIsCountedAsTheEndpointCountsIt() throws Exception {
        // The runtime completes its session when cancelled, as the runtime
        // bridges do: that complete must not be metered as an answered prompt.
        var runtime = new CompletingOnCancelRuntime();
        var client = runCancelledPipelineTurn(runtime, runtime.inFlight);

        assertCancelledTurnMetered(client);
    }

    @Test
    void aCancelledPipelineTurnTheRuntimeEndsSilentlyIsCountedAsTheEndpointCountsIt() throws Exception {
        // The runtime sends no terminal on cancel: the pipeline ends the run
        // with the cancelled terminal itself, and the turn is still metered.
        var runtime = new SilentOnCancelRuntime();
        var client = runCancelledPipelineTurn(runtime, runtime.inFlight);

        assertCancelledTurnMetered(client);
    }

    /** Run a pipeline turn and cancel it as its caller does, by interrupting the dispatching thread. */
    private CollectingSession runCancelledPipelineTurn(AgentRuntime runtime, CountDownLatch inFlight)
            throws Exception {
        var pipeline = new AiPipeline(runtime, "system", null,
                null, null, List.of(), List.of(), metrics);
        var client = new CollectingSession("pipeline-cancel");
        var caller = Thread.startVirtualThread(() -> pipeline.execute("client-1", "hello", client));
        assertTrue(inFlight.await(10, TimeUnit.SECONDS), "the model call must start");
        caller.interrupt();
        assertTrue(caller.join(java.time.Duration.ofSeconds(10)), "the cancelled turn must end");
        return client;
    }

    /** The meters of {@link #aCancelledEndpointTurnIsCountedOnce}: the cancel is the turn's one end, an error. */
    private void assertCancelledTurnMetered(CollectingSession client) {
        assertTrue(client.failure() instanceof RunCancelledException,
                "the client sees the cancelled terminal: " + client.failure());
        var turns = counterSum("atmosphere.ai.prompts.total") + counterSum("atmosphere.ai.errors.total");
        assertEquals(1.0, turns, "one cancelled turn, one end on the meters: prompts="
                + counterSum("atmosphere.ai.prompts.total") + " errors=" + errorTags());
        assertEquals(1.0, counterSum("atmosphere.ai.errors.total"),
                "the cancel is counted as the turn's error, as on @AiEndpoint: " + errorTags());
        assertEquals(0L, timerCount("atmosphere.ai.response.duration"),
                "a cancelled turn is not timed as answered");
    }

    private void runEndpointTurn(Class<?> endpointType, AgentRuntime runtime) throws Exception {
        Method promptMethod = endpointType.getDeclaredMethod("onPrompt", String.class, StreamingSession.class);
        var endpoint = endpointType.getDeclaredConstructor().newInstance();
        var handler = new AiEndpointHandler(endpoint, promptMethod, 30_000L,
                "system", "/ai/meters", runtime, List.<AiInterceptor>of(),
                null, AnnotatedLifecycle.scan(endpointType),
                new DefaultToolRegistry(), List.of(), List.of(), metrics);
        try {
            handler.dispatchPrompt(subscriber(), "hello");
            assertTrue(turnDone.await(10, TimeUnit.SECONDS), "the @Prompt turn must run to its end");
        } finally {
            handler.destroy();
        }
    }

    private double counterSum(String name) {
        return registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }

    private long timerCount(String name) {
        return registry.find(name).timers().stream().mapToLong(Timer::count).sum();
    }

    private double tokens(String type) {
        return registry.find("atmosphere.ai.tokens").tag("type", type).counters().stream()
                .mapToDouble(Counter::count).sum();
    }

    private String errorTags() {
        return registry.find("atmosphere.ai.errors.total").counters().stream()
                .map(c -> c.getId().getTags() + "=" + c.count())
                .toList().toString();
    }

    private AtmosphereResource subscriber() {
        var r = new AtmosphereResourceImpl(config, room,
                AtmosphereRequestImpl.newInstance(),
                AtmosphereResponseImpl.newInstance(),
                mock(BlockingIOCometSupport.class),
                new org.atmosphere.handler.AbstractReflectorAtmosphereHandler.Default());
        room.addAtmosphereResource(r);
        return r;
    }

    private abstract static class TestRuntime implements AgentRuntime {
        @Override
        public String name() {
            return "meters";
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
    }

    /** Streams two texts and completes. */
    static final class AnsweringRuntime extends TestRuntime {
        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            session.emit(new AiEvent.ToolStart("lookup", Map.of()));
            session.emit(new AiEvent.ToolResult("lookup", "found"));
            session.send("hello ");
            session.send("there");
            session.usage(new TokenUsage(10, 5, 0, 15, "meters-model"));
            session.complete();
        }
    }

    /** Ends the session with a failure; then throws it, as a failed model call does, or returns. */
    static final class FailingRuntime extends TestRuntime {
        private final boolean throwAfterError;

        FailingRuntime(boolean throwAfterError) {
            this.throwAfterError = throwAfterError;
        }

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            var failure = new IllegalStateException("HTTP 500 internal server error");
            session.error(failure);
            if (throwAfterError) {
                throw failure;
            }
        }
    }

    /** Streams one text, holds the call open and completes the session when cancelled. */
    static final class CompletingOnCancelRuntime extends TestRuntime {
        final CountDownLatch inFlight = new CountDownLatch(1);

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            throw new UnsupportedOperationException("dispatched through executeWithHandle");
        }

        @Override
        public ExecutionHandle executeWithHandle(AgentExecutionContext context, StreamingSession session) {
            var handle = new ExecutionHandle.Settable(session::complete);
            session.send("partial");
            inFlight.countDown();
            return handle;
        }
    }

    /** Streams one text, holds the call open and sends no terminal when cancelled. */
    static final class SilentOnCancelRuntime extends TestRuntime {
        final CountDownLatch inFlight = new CountDownLatch(1);

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            throw new UnsupportedOperationException("dispatched through executeWithHandle");
        }

        @Override
        public ExecutionHandle executeWithHandle(AgentExecutionContext context, StreamingSession session) {
            var handle = new ExecutionHandle.Settable(null);
            session.send("partial");
            inFlight.countDown();
            return handle;
        }
    }

    @AiEndpoint(path = "/ai/meters")
    public static final class StreamingEndpoint {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            try {
                session.stream(message);
            } finally {
                turnDone.countDown();
            }
        }
    }

    @AiEndpoint(path = "/ai/meters")
    public static final class DirectEndpoint {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            try {
                session.send("answered here");
                session.complete();
            } finally {
                turnDone.countDown();
            }
        }
    }
}
