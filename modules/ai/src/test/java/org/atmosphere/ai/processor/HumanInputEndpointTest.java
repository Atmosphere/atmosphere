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

import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEnvironment;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.approval.ClusterApprovalRelay;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.human.HumanQuestion;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.BroadcastFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * A human's answer reaches the question a {@code @Prompt} body asked through
 * the endpoint's own fast path: it is never run as a prompt, never handed to
 * the cluster approval relay, and refused unless the run's principal sends it.
 */
class HumanInputEndpointTest {

    /** Asks the human to confirm, then streams how the question ended. */
    public static class AskingEndpoint {
        static final AtomicInteger PROMPTS = new AtomicInteger();

        @Prompt
        public void onPrompt(String message, StreamingSession session, HumanDesk desk) {
            PROMPTS.incrementAndGet();
            var answer = desk.ask(HumanQuestion.of("confirm", "Ship " + message + "?", String.class)
                    .timeout(Duration.ofSeconds(20)));
            session.send("ended " + answer);
            session.complete();
        }
    }

    private static final Pattern REQUEST_ID = Pattern.compile("hin_[0-9a-f]{24}");

    private DurableEndpointHarness node;
    private InMemoryEffectJournal journal;
    private final List<Object> relayed = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        AskingEndpoint.PROMPTS.set(0);
        journal = new InMemoryEffectJournal();
        node = new DurableEndpointHarness(journal, "node-a", Duration.ofMinutes(5));
        // The cluster approval relay is on: an approval answer nobody here owns is published.
        AiEnvironment.create(node.config(),
                key -> AiConfig.APPROVAL_CLUSTER_RELAY_PROPERTY.equals(key) ? "true" : null);
        var channel = node.config().getBroadcasterFactory().lookup(ClusterApprovalRelay.CHANNEL, true);
        channel.getBroadcasterConfig().addFilter(new BroadcastFilter() {
            @Override
            public BroadcastAction filter(String broadcasterId, Object original, Object message) {
                relayed.add(message);
                return new BroadcastAction(BroadcastAction.ACTION.ABORT, message);
            }
        });
    }

    @AfterEach
    void tearDown() {
        node.close();
    }

    private AiEndpointHandler deploy() throws Exception {
        return node.deploy(AskingEndpoint.class, new Class<?>[] {String.class, StreamingSession.class, HumanDesk.class},
                new DurableEndpointHarness.StubRuntime(), null,
                Map.of(HumanDesk.class, HumanDesk.of(node.config())));
    }

    /** The request id of the question {@code r} was shown. */
    private String questionShownTo(AtmosphereResource r) throws InterruptedException {
        var found = new String[1];
        DurableEndpointHarness.awaitThat(() -> {
            for (var frame : node.written(r)) {
                if (frame.contains("\"human-input-required\"")) {
                    var matcher = REQUEST_ID.matcher(frame);
                    if (matcher.find()) {
                        found[0] = matcher.group();
                        return true;
                    }
                }
            }
            return false;
        }, "the connection must have been shown the question");
        return found[0];
    }

    @Test
    void theRunsPrincipalAnswersOnTheFastPathAndTheAnswerIsRecorded() throws Exception {
        var handler = deploy();
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 42"));
        var id = questionShownTo(alice);

        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"yes\""));

        node.awaitTerminal(alice);
        assertTrue(node.frames(alice).contains("streaming-text:ended Given[answer=yes, answeredBy=alice]"),
                node.frames(alice).toString());
        assertEquals(1, AskingEndpoint.PROMPTS.get(), "the answer never reached the @Prompt method");
        assertTrue(relayed.isEmpty(), "an answer to a question is never published to the cluster relay");
        assertEquals(0, HumanInputs.of(node.config()).pendingCount());
        DurableEndpointHarness.awaitThat(() -> journal.fold(handlerRun(alice)).stream()
                        .anyMatch(e -> e.kind() == EffectKind.HUMAN_INPUT && e.status() == EffectStatus.COMMITTED),
                "the durable run records the answer as a HUMAN_INPUT step");
    }

    @Test
    void anotherPrincipalsAnswerIsRefusedOnItsOwnConnectionAndTheQuestionWaits() throws Exception {
        var handler = deploy();
        var alice = node.connection("alice");
        var bob = spy(node.connection("bob"));
        assertTrue(handler.dispatchPrompt(alice, "order 7"));
        var id = questionShownTo(alice);

        assertTrue(handler.dispatchPrompt(bob, "/__approval/" + id + "/respond \"yes\""));

        var told = ArgumentCaptor.forClass(String.class);
        verify(bob, timeout(10_000)).write(told.capture());
        var frame = told.getValue();
        assertTrue(frame.contains("\"code\":\"REFUSED\"") && frame.contains(id)
                && frame.contains("\"recoverable\":true") && frame.contains("\"type\":\"error\""), frame);
        assertTrue(!frame.contains("yes"), "the refusal carries no answer: " + frame);
        assertTrue(HumanInputs.of(node.config()).isPending(id), "the question still waits");
        assertEquals(1, AskingEndpoint.PROMPTS.get());

        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/deny not now"));
        node.awaitTerminal(alice);
        assertTrue(node.frames(alice).contains("streaming-text:ended Declined[answeredBy=alice, reason=not now]"),
                node.frames(alice).toString());
    }

    @Test
    void aMalformedAnswerIsToldAndTheQuestionWaits() throws Exception {
        var handler = deploy();
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 9"));
        var id = questionShownTo(alice);

        var answering = spy(alice);
        assertTrue(handler.dispatchPrompt(answering, "/__approval/" + id + "/respond"));

        verify(answering, timeout(10_000)).write(argThat((String f) -> f.contains("\"code\":\"MALFORMED\"")));
        assertTrue(HumanInputs.of(node.config()).isPending(id));
        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond fine"));
        node.awaitTerminal(alice);
        assertTrue(node.frames(alice).contains("streaming-text:ended Given[answer=fine, answeredBy=alice]"));
    }

    /**
     * A long-polling client answers through the poll that just returned with
     * the question, whose request the container recycled: the answer is not
     * dropped but handed back, so the caller waits for the client's next
     * connection, as a prompt does.
     */
    @Test
    void anAnswerOnAConnectionWhoseRequestWasRecycledIsHandedBackNotDropped() throws Exception {
        var handler = deploy();
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 3"));
        var id = questionShownTo(alice);

        var recycled = spy(alice);
        var request = org.mockito.Mockito.mock(org.atmosphere.cpr.AtmosphereRequest.class);
        org.mockito.Mockito.when(request.getAttribute(org.mockito.ArgumentMatchers.anyString()))
                .thenThrow(new IllegalStateException("The request object has been recycled"));
        org.mockito.Mockito.doReturn(request).when(recycled).getRequest();

        assertFalse(handler.dispatchPrompt(recycled, "/__approval/" + id + "/respond \"yes\""),
                "the caller must wait for the client's next connection");
        assertTrue(HumanInputs.of(node.config()).isPending(id), "the question still waits for the answer");

        assertTrue(handler.dispatchPrompt(alice, "/__approval/" + id + "/respond \"yes\""));
        node.awaitTerminal(alice);
        assertTrue(node.frames(alice).contains("streaming-text:ended Given[answer=yes, answeredBy=alice]"),
                node.frames(alice).toString());
    }

    @Test
    void anUnknownQuestionIsDroppedNeitherPromptedNorRelayed() throws Exception {
        var handler = deploy();
        var alice = node.connection("alice");

        assertTrue(handler.dispatchPrompt(alice, "/__approval/hin_" + "0".repeat(24) + "/respond \"yes\""));
        assertTrue(handler.dispatchPrompt(alice, "/__approval/hin_garbage/deny"));

        Thread.sleep(200);
        assertEquals(0, AskingEndpoint.PROMPTS.get(), "a human-input answer is never a prompt");
        assertTrue(relayed.isEmpty(), "nor is it published to the cluster relay");

        // The control: an unknown tool approval is relayed, so the relay is on and observed.
        assertTrue(handler.dispatchPrompt(alice, "/__approval/apr_unknown/approve"));
        DurableEndpointHarness.awaitThat(() -> !relayed.isEmpty(), "an unknown tool approval is relayed");
        assertEquals(0, AskingEndpoint.PROMPTS.get());
    }

    @Test
    void destroyingTheEndpointWithdrawsAQuestionStillWaiting() throws Exception {
        var handler = deploy();
        var alice = node.connection("alice");
        assertTrue(handler.dispatchPrompt(alice, "order 1"));
        var id = questionShownTo(alice);

        handler.destroy();

        DurableEndpointHarness.awaitThat(() -> !HumanInputs.of(node.config()).isPending(id),
                "the question is withdrawn");
        node.awaitTerminal(alice);
        assertTrue(node.frames(alice).contains("streaming-text:ended Withdrawn[reason=OPERATOR]"),
                node.frames(alice).toString());
    }

    /** The run id of the only run {@code r} started. */
    private String handlerRun(AtmosphereResource r) {
        for (var frame : node.written(r)) {
            var at = frame.indexOf("X-Atmosphere-Run-Id");
            if (at >= 0) {
                var m = Pattern.compile("X-Atmosphere-Run-Id\",\"value\":\"([^\"]+)\"")
                        .matcher(frame);
                if (m.find()) {
                    return m.group(1);
                }
            }
        }
        throw new AssertionError("no run id written to " + r.uuid() + ": " + node.written(r));
    }
}
