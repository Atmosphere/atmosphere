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

import org.atmosphere.ai.llm.BuiltInAgentRuntime;
import org.atmosphere.ai.llm.LlmClient;
import org.atmosphere.ai.llm.OpenAiCompatibleClient;
import org.atmosphere.ai.resume.DurableRunConfig;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.DurableRunResumer;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.RunSeeds;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayInputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Two BuiltIn model turns of one durable run each get their own answer: the
 * LLM rounds are keyed under the run's model turn, so the second turn's first
 * round no longer replays the first turn's recorded round. The first turn's
 * rounds keep the keys they had before turns were counted, and a resume from
 * the run's request seed replays the rounds of the turn that recorded it.
 */
// unchecked/rawtypes are unavoidable when stubbing the generic HttpClient.sendAsync(...),
// as DurableRunCrashResumeCycleTest does.
@SuppressWarnings({"unchecked", "rawtypes"})
class LlmRoundPerTurnKeyTest {

    private static final String RUN = "run-two-turns";

    @ParameterizedTest
    @EnumSource(ModelTurnMemoTest.Mode.class)
    void twoTurnsOfOneRunEachGetTheirOwnAnswer(ModelTurnMemoTest.Mode mode) throws Exception {
        var journal = new InMemoryEffectJournal();
        journal.claimLease(RUN, "node-a", Duration.ofMinutes(5));
        var context = new DurableRunContext(RUN, journal, false, "node-a", "alice");
        var http = answers("It is 3pm.", "It is Tuesday.");
        var runtime = new DriverRuntime(OpenAiCompatibleClient.builder()
                .baseUrl("http://localhost:11434/v1").httpClient(http).build());

        var first = turn(mode, context, "what time is it?", runtime);
        var second = turn(mode, context, "what day is it?", runtime);

        assertEquals("It is 3pm.", first.text());
        assertEquals("It is Tuesday.", second.text(), "the second turn's round is its own, not the first's");
        verify(http, times(2)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        assertTrue(journal.lookupCommitted(RUN, EffectKeys.llmRound(RUN, 0)).isPresent(),
                "the first turn's round is under the key it always had");
        assertTrue(journal.lookupCommitted(RUN, EffectKeys.llmRound(RUN, 1, 0)).isPresent(),
                "the second turn's round is under a key of its own");
    }

    /**
     * A run whose first model turn never reached the model (the response cache
     * answered it) records its request seed in its second turn, with that
     * turn's rounds. A crash resume re-driving the runtime from the seed replays
     * those rounds: the provider is not called again.
     */
    @ParameterizedTest
    @EnumSource(ModelTurnMemoTest.Mode.class)
    void aSeedResumeReplaysTheRoundsOfTheTurnThatRecordedTheSeed(ModelTurnMemoTest.Mode mode) {
        var journal = new InMemoryEffectJournal();
        journal.claimLease(RUN, "node-a", Duration.ofMinutes(5));
        var context = new DurableRunContext(RUN, journal, false, "node-a", "alice");
        // Turn 0 takes its ordinal and is answered without a model call.
        assertEquals(0, context.nextModelTurn());
        var http = answers("It is 3pm.", "a second, billed answer");
        var runtime = new DriverRuntime(OpenAiCompatibleClient.builder()
                .baseUrl("http://localhost:11434/v1").httpClient(http).build());
        assertEquals("It is 3pm.", turn(mode, context, "what time is it?", runtime).text());
        assertTrue(journal.lookupCommitted(RUN, EffectKeys.llmRound(RUN, 1, 0)).isPresent());
        // The node dies before the run ends.
        journal.releaseLease(RUN, "node-a");

        var fresh = new ModelTurnMemoTest.Sink(context);
        var status = new DurableRunResumer(new DurableRunSpine(journal,
                new DurableRunConfig(true, Duration.ofMinutes(5), true), "node-b", null, (tick, period) -> () -> { }))
                .resume(RUN, "alice", List.of(), null, runtime, fresh);

        assertEquals(DurableRunResumer.Status.RESUMED, status);
        assertEquals("It is 3pm.", fresh.text(), "the seed's turn's round is replayed");
        verify(http, times(1)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    /** A seed recorded before turns were counted carries none, and is the run's first turn's. */
    @org.junit.jupiter.api.Test
    void aSeedWithoutATurnIsTheFirstTurns() {
        var seed = RunSeeds.deserialize("{\"model\":\"m\",\"messages\":[],\"toolsDigest\":\"d\","
                + "\"responseType\":null,\"conversationId\":null,\"userId\":\"alice\",\"endpointPath\":\"/chat\"}");
        assertEquals(0, seed.modelTurn());
        assertEquals("alice", seed.userId());
    }

    private static ModelTurnMemoTest.Sink turn(ModelTurnMemoTest.Mode mode, DurableRunContext context,
                                               String message, AgentRuntime runtime) {
        var sink = new ModelTurnMemoTest.Sink(context);
        if (mode == ModelTurnMemoTest.Mode.ENDPOINT) {
            var resource = mock(AtmosphereResource.class);
            when(resource.uuid()).thenReturn("connection-" + System.identityHashCode(sink));
            when(resource.getRequest()).thenReturn(mock(AtmosphereRequest.class));
            var session = new AiStreamingSession(sink, runtime, "sys", "gpt-4", List.of(), resource);
            session.putInjectable(DurableRunContext.class, context);
            session.stream(message);
        } else {
            new AiPipeline(runtime, "sys", "gpt-4", null, null, List.of(), List.of(), AiMetrics.NOOP)
                    .execute("client-1", message, sink);
        }
        return sink;
    }

    /** A provider answering each successive request with the next of {@code answers}, streamed. */
    private static HttpClient answers(String... answers) {
        var http = mock(HttpClient.class);
        var futures = new Object[answers.length];
        for (int i = 0; i < answers.length; i++) {
            var body = "data: {\"id\":\"c" + i + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\""
                    + answers[i] + "\"},\"finish_reason\":null}]}\n\n"
                    + "data: {\"id\":\"c" + i + "\",\"choices\":[{\"index\":0,\"delta\":{},"
                    + "\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";
            HttpResponse<java.io.InputStream> response = mock(HttpResponse.class);
            doReturn(200).when(response).statusCode();
            doReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))).when(response).body();
            doReturn(java.net.http.HttpHeaders.of(Map.of(), (a, b) -> true)).when(response).headers();
            futures[i] = CompletableFuture.completedFuture(response);
        }
        doReturn(futures[0], java.util.Arrays.copyOfRange(futures, 1, futures.length))
                .when(http).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        return http;
    }

    /** The BuiltIn runtime over a given client. */
    private static final class DriverRuntime extends BuiltInAgentRuntime {
        DriverRuntime(LlmClient client) {
            setNativeClient(client);
        }
    }
}
