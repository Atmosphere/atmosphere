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
import org.atmosphere.ai.human.ClusterHumanInputRelay;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.BroadcastFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * The answer to a question that is pending on another node: with the cluster
 * relay on it is published, with the answerer this node authenticated, and the
 * node holding the question takes it, never publishing it again; with the
 * relay off the client is told it was not recorded, never left with silence.
 */
class HumanInputRelayEndpointTest {

    private static final Pattern REQUEST_ID = Pattern.compile("hin_[0-9a-f]{24}");

    private final List<DurableEndpointHarness> nodes = new ArrayList<>();

    @AfterEach
    void tearDown() {
        nodes.forEach(DurableEndpointHarness::close);
    }

    private DurableEndpointHarness node(String owner, boolean relay) {
        var node = new DurableEndpointHarness(new InMemoryEffectJournal(), owner, Duration.ofMinutes(5));
        nodes.add(node);
        AiEnvironment.create(node.config(),
                key -> relay && AiConfig.APPROVAL_CLUSTER_RELAY_PROPERTY.equals(key) ? "true" : null);
        return node;
    }

    private static AiEndpointHandler deploy(DurableEndpointHarness node) throws Exception {
        return node.deploy(HumanInputEndpointTest.AskingEndpoint.class,
                new Class<?>[] {String.class, StreamingSession.class, HumanDesk.class},
                new DurableEndpointHarness.StubRuntime(), null,
                Map.of(HumanDesk.class, HumanDesk.of(node.config())));
    }

    /** What is published on the relay channel of {@code node}, kept from its subscribers. */
    private static List<Object> capture(DurableEndpointHarness node, boolean deliver) {
        var published = new CopyOnWriteArrayList<Object>();
        var channel = node.config().getBroadcasterFactory().lookup(ClusterHumanInputRelay.CHANNEL, true);
        channel.getBroadcasterConfig().addFilter(new BroadcastFilter() {
            @Override
            public BroadcastAction filter(String broadcasterId, Object original, Object message) {
                published.add(message);
                return new BroadcastAction(deliver ? BroadcastAction.ACTION.CONTINUE : BroadcastAction.ACTION.ABORT,
                        message);
            }
        });
        return published;
    }

    private static String questionShownTo(DurableEndpointHarness node, AtmosphereResource r)
            throws InterruptedException {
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
    void withTheRelayOffAnAnswerToNoQuestionHereIsToldItWasNotRecorded() throws Exception {
        var node = node("node-b", false);
        var handler = deploy(node);
        var answering = spy(node.connection("alice"));

        assertTrue(handler.dispatchPrompt(answering, "/__approval/hin_" + "0".repeat(24) + "/respond \"yes\""));

        verify(answering, timeout(10_000)).write(argThat((String f) -> f.contains("\"code\":\"UNKNOWN\"")
                && f.contains("hin_" + "0".repeat(24))));
    }

    @Test
    void anAnswerLandingOnAnotherNodeIsTakenByTheNodeHoldingTheQuestion() throws Exception {
        var nodeA = node("node-a", true);
        var nodeB = node("node-b", true);
        var handlerA = deploy(nodeA);
        var handlerB = deploy(nodeB);
        // The node that asked listens on the relay channel (its endpoint installs it on a request).
        assertTrue(ClusterHumanInputRelay.forApplication(nodeA.config()).isPresent());
        var deliveredOnA = capture(nodeA, true);
        var publishedOnB = capture(nodeB, false);

        var alice = nodeA.connection("alice");
        assertTrue(handlerA.dispatchPrompt(alice, "order 7"));
        var id = questionShownTo(nodeA, alice);

        // The answer lands on node B, which holds no such question.
        var answeringOnB = spy(nodeB.connection("alice"));
        assertTrue(handlerB.dispatchPrompt(answeringOnB, "/__approval/" + id + "/respond \"yes\""));
        DurableEndpointHarness.awaitThat(() -> publishedOnB.size() == 1, "node B publishes it to the cluster");
        verify(answeringOnB, never()).write(argThat((String f) -> f.contains("\"code\":\"UNKNOWN\"")));

        // The cluster carries it to node A, which takes it as alice's answer.
        nodeA.config().getBroadcasterFactory().lookup(ClusterHumanInputRelay.CHANNEL, true)
                .broadcast(publishedOnB.get(0));
        nodeA.awaitTerminal(alice);
        assertTrue(nodeA.frames(alice).contains("streaming-text:ended Given[answer=yes, answeredBy=alice]"),
                nodeA.frames(alice).toString());
        assertFalse(HumanInputs.of(nodeA.config()).isPending(id));

        Thread.sleep(200);
        assertEquals(1, deliveredOnA.size(), "node A never publishes a relayed answer again: " + deliveredOnA);
        assertEquals(1, publishedOnB.size(), "nor does node B: " + publishedOnB);
    }

    @Test
    void aRelayedAnswerTheAnswererMayNotGiveIsRefusedOnTheNodeHoldingTheQuestion() throws Exception {
        var nodeA = node("node-a", true);
        var nodeB = node("node-b", true);
        var handlerA = deploy(nodeA);
        var handlerB = deploy(nodeB);
        assertTrue(ClusterHumanInputRelay.forApplication(nodeA.config()).isPresent());
        var publishedOnB = capture(nodeB, false);

        var alice = nodeA.connection("alice");
        assertTrue(handlerA.dispatchPrompt(alice, "order 8"));
        var id = questionShownTo(nodeA, alice);

        assertTrue(handlerB.dispatchPrompt(nodeB.connection("mallory"), "/__approval/" + id + "/respond \"yes\""));
        DurableEndpointHarness.awaitThat(() -> publishedOnB.size() == 1, "node B publishes it");
        nodeA.config().getBroadcasterFactory().lookup(ClusterHumanInputRelay.CHANNEL, true)
                .broadcast(publishedOnB.get(0));

        Thread.sleep(300);
        assertTrue(HumanInputs.of(nodeA.config()).isPending(id), "mallory's relayed answer is refused on node A");
    }
}
