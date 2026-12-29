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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEnvironment;
import org.atmosphere.ai.AiStreamingSession;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.approval.ApprovalRegistry;
import org.atmosphere.ai.approval.ApprovalStrategy;
import org.atmosphere.ai.approval.ClusterApprovalRelay;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.RunReattachSupport;
import org.atmosphere.ai.tool.ToolDefinition;
import org.atmosphere.ai.tool.ToolExecutionHelper;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.BroadcastFilter;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterListenerAdapter;
import org.atmosphere.cpr.Deliver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The answer to a tool approval that is pending on another node: it is
 * published with the answerer the receiving node authenticated, and the node
 * holding the approval takes it from the run's owner only. Anyone else's
 * answer, malformed or not, leaves the approval pending for its owner.
 *
 * <p>Two harnesses are two applications of this JVM standing in for two nodes;
 * the test carries what one publishes to the other's channel, as a cluster
 * broadcaster does. The relay is installed by the requests the handlers serve.</p>
 */
class ApprovalRelayEndpointTest {

    /** Runs a tool that needs a human's approval, then streams what became of it. */
    public static class ApprovingEndpoint {
        @Prompt
        public void onPrompt(String message, StreamingSession session) {
            var tool = ToolDefinition.builder("reset", "Reset the data")
                    .parameter("city", "the city", "string")
                    .executor(args -> "RAN-" + args.get("city"))
                    .requiresApproval("Reset?", 20)
                    .build();
            var strategy = AiStreamingSession.unwrap(session)
                    .map(ai -> ApprovalStrategy.virtualThread(ai.approvalRegistry())).orElseThrow();
            session.send("ended " + ToolExecutionHelper.executeWithApproval("reset", tool,
                    Map.of("city", "Tokyo"), session, strategy));
            session.complete();
        }
    }

    private static final Pattern APPROVAL_ID = Pattern.compile("apr_[0-9a-f]{32}");

    /** A node, the connections of its clients and what its relay channel carries. */
    private final class Node {
        final DurableEndpointHarness harness;
        final AiEndpointHandler handler;
        final List<Object> published = new CopyOnWriteArrayList<>();
        final AtomicInteger delivered = new AtomicInteger();
        /** Whether what this node publishes also reaches its own listeners. */
        volatile boolean open;

        Node(String owner) throws Exception {
            harness = new DurableEndpointHarness(new InMemoryEffectJournal(), owner, Duration.ofMinutes(5));
            AiEnvironment.create(harness.config(),
                    key -> AiConfig.APPROVAL_CLUSTER_RELAY_PROPERTY.equals(key) ? "true" : null);
            channel().getBroadcasterConfig().addFilter(new BroadcastFilter() {
                @Override
                public BroadcastAction filter(String broadcasterId, Object original, Object message) {
                    if (open) {
                        return new BroadcastAction(message);
                    }
                    published.add(message);
                    return new BroadcastAction(BroadcastAction.ACTION.ABORT, message);
                }
            });
            handler = harness.deploy(ApprovingEndpoint.class, new DurableEndpointHarness.StubRuntime(), null);
            nodes.add(this);
        }

        Broadcaster channel() {
            return harness.config().getBroadcasterFactory().lookup(ClusterApprovalRelay.CHANNEL, true);
        }

        /** A client of {@code user} ({@code null} for nobody) connected here. */
        AtmosphereResource client(String user) throws Exception {
            return harness.opened(handler, user, UUID.randomUUID().toString());
        }

        /** Sends {@code answer} on a connection of {@code user} here; what this node publishes for it. */
        Object answered(String user, String answer) throws Exception {
            var before = published.size();
            assertTrue(handler.dispatchPrompt(harness.connection(user), answer));
            DurableEndpointHarness.awaitThat(() -> published.size() > before, "the node publishes the answer");
            return published.get(before);
        }

        /** The cluster carries {@code message} here; returns once this node's relay was given it. */
        void receives(Object message) throws InterruptedException {
            if (!open) {
                open = true;
                // Registered after the relay's own listener, which has therefore run when this one does.
                channel().addBroadcasterListener(new BroadcasterListenerAdapter() {
                    @Override
                    public void onMessage(Broadcaster b, Deliver deliver) {
                        delivered.incrementAndGet();
                    }
                });
            }
            var before = delivered.get();
            channel().broadcast(message);
            DurableEndpointHarness.awaitThat(() -> delivered.get() > before, "the message reaches the node");
        }

        String approvalShownTo(AtmosphereResource r) throws InterruptedException {
            var found = new String[1];
            DurableEndpointHarness.awaitThat(() -> {
                for (var frame : harness.written(r)) {
                    var matcher = APPROVAL_ID.matcher(frame);
                    if (frame.contains("approval-required") && matcher.find()) {
                        found[0] = matcher.group();
                        return true;
                    }
                }
                return false;
            }, "the connection must have been shown the approval");
            return found[0];
        }

        void assertStillWaiting(AtmosphereResource r) {
            assertTrue(harness.frames(r).isEmpty(), "the tool must still wait: " + harness.frames(r));
        }

        String outcome(AtmosphereResource r) throws InterruptedException {
            harness.awaitTerminal(r);
            return harness.frames(r).toString();
        }
    }

    private final List<Node> nodes = new ArrayList<>();
    private Node nodeA;
    private Node nodeB;

    @BeforeEach
    void setUp() throws Exception {
        nodeA = new Node("node-a");
        nodeB = new Node("node-b");
    }

    @AfterEach
    void tearDown() {
        nodes.forEach(node -> node.harness.close());
    }

    private static String approve(String id) {
        return ApprovalRegistry.APPROVAL_PREFIX + id + "/approve";
    }

    private static String deny(String id) {
        return ApprovalRegistry.APPROVAL_PREFIX + id + "/deny";
    }

    @Test
    void theOwnersAnswerOnAnotherNodeIsTakenByTheNodeHoldingTheApproval() throws Exception {
        var alice = nodeA.client("alice");
        assertTrue(nodeA.handler.dispatchPrompt(alice, "reset"));
        var id = nodeA.approvalShownTo(alice);

        var relayed = nodeB.answered("alice", approve(id) + " {\"city\":\"Oslo\"}");
        assertFalse(ApprovalRegistry.isApprovalMessage((String) relayed),
                "a node of an earlier version must not take it for an answer: " + relayed);
        nodeA.receives(relayed);

        var outcome = nodeA.outcome(alice);
        assertTrue(outcome.contains("ended RAN-Oslo"), outcome);
        assertTrue(nodeA.published.isEmpty(), "a relayed answer is never published again: " + nodeA.published);
    }

    @Test
    void anotherPrincipalsAnswerLeavesTheApprovalToItsOwner() throws Exception {
        var alice = nodeA.client("alice");
        assertTrue(nodeA.handler.dispatchPrompt(alice, "reset"));
        var id = nodeA.approvalShownTo(alice);

        nodeA.receives(nodeB.answered("mallory", approve(id)));
        nodeA.receives(nodeB.answered(null, approve(id)));
        nodeA.receives(nodeB.answered(RunReattachSupport.UNRESOLVED, approve(id)));
        nodeA.assertStillWaiting(alice);

        // The owner decides, and decides otherwise: nobody else's answer was applied.
        nodeA.receives(nodeB.answered("alice", deny(id)));
        var outcome = nodeA.outcome(alice);
        assertFalse(outcome.contains("RAN-"), outcome);
    }

    @Test
    void anotherPrincipalsDenyOrMalformedAnswerDoesNotDeny() throws Exception {
        var alice = nodeA.client("alice");
        assertTrue(nodeA.handler.dispatchPrompt(alice, "reset"));
        var id = nodeA.approvalShownTo(alice);

        nodeA.receives(nodeB.answered("mallory", approve(id) + " {not json"));
        nodeA.receives(nodeB.answered("mallory", ApprovalRegistry.APPROVAL_PREFIX + id + "/bogus"));
        nodeA.receives(nodeB.answered("mallory", deny(id)));
        nodeA.assertStillWaiting(alice);

        nodeA.receives(nodeB.answered("alice", approve(id)));
        var outcome = nodeA.outcome(alice);
        assertTrue(outcome.contains("ended RAN-Tokyo"), outcome);
    }

    @Test
    void anAnonymousRunIsNotAnsweredByAnotherAnonymousCaller() throws Exception {
        var visitor = nodeA.client(null);
        assertTrue(nodeA.handler.dispatchPrompt(visitor, "reset"));
        var id = nodeA.approvalShownTo(visitor);

        nodeA.receives(nodeB.answered(null, approve(id)));
        nodeA.assertStillWaiting(visitor);

        // On its own connection it answers, as before.
        assertTrue(nodeA.handler.dispatchPrompt(visitor, deny(id)));
        assertFalse(nodeA.outcome(visitor).contains("RAN-"));
    }

    @Test
    void aRunWhoseOwnerCouldNotBeResolvedIsAnsweredOnItsOwnConnectionOnly() throws Exception {
        var unknown = nodeA.client(RunReattachSupport.UNRESOLVED);
        assertTrue(nodeA.handler.dispatchPrompt(unknown, "reset"));
        var id = nodeA.approvalShownTo(unknown);

        nodeA.receives(nodeB.answered(RunReattachSupport.UNRESOLVED, deny(id)));
        nodeA.assertStillWaiting(unknown);

        assertTrue(nodeA.handler.dispatchPrompt(unknown, approve(id)));
        assertTrue(nodeA.outcome(unknown).contains("RAN-Tokyo"));
    }

    @Test
    void aBareApprovalMessageOnTheChannelIsDroppedWithOneWarning() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(ClusterApprovalRelay.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var alice = nodeA.client("alice");
            assertTrue(nodeA.handler.dispatchPrompt(alice, "reset"));
            var id = nodeA.approvalShownTo(alice);

            nodeA.receives(deny(id));
            nodeA.receives(deny(id));
            nodeA.receives(approve(id) + " {not json");
            nodeA.assertStillWaiting(alice);

            // Not the one about this channel staying on the node, logged when the relay was installed.
            var warnings = appender.list.stream().filter(e -> e.getLevel() == Level.WARN
                    && !e.getFormattedMessage().contains("no cluster transport")).toList();
            assertEquals(1, warnings.size(), warnings.toString());
            assertFalse(warnings.get(0).getFormattedMessage().contains(id), "it names no approval");

            nodeA.receives(nodeB.answered("alice", approve(id)));
            assertTrue(nodeA.outcome(alice).contains("ended RAN-Tokyo"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    /** Two applications of one JVM each have users of their own: an alice of one is not the other's. */
    @Test
    void theRelayOfAnotherApplicationInTheJvmDoesNotResolveTheApproval() throws Exception {
        var alice = nodeA.client("alice");
        assertTrue(nodeA.handler.dispatchPrompt(alice, "reset"));
        var id = nodeA.approvalShownTo(alice);
        // Installs the other application's relay.
        nodeB.client("alice");

        var approved = nodeB.answered("alice", approve(id));
        var denied = nodeB.answered("alice", deny(id));
        nodeB.receives(approved);
        nodeA.assertStillWaiting(alice);

        nodeA.receives(denied);
        assertFalse(nodeA.outcome(alice).contains("RAN-"), "the other application's relay did not approve it");
    }

    @Test
    void anAnswerWhoseRequestCanNoLongerBeReadIsHandedBackNotRelayed() throws Exception {
        var recycled = spy(nodeB.harness.connection("alice"));
        var request = mock(AtmosphereRequest.class);
        when(request.getAttribute(anyString()))
                .thenThrow(new IllegalStateException("The request object has been recycled"));
        doReturn(request).when(recycled).getRequest();

        assertFalse(nodeB.handler.dispatchPrompt(recycled, approve(ApprovalRegistry.generateId())),
                "the caller must wait for the client's next connection");
        // A later answer is the only one published.
        nodeB.answered("alice", approve(ApprovalRegistry.generateId()));
        assertEquals(1, nodeB.published.size(), nodeB.published.toString());
    }
}
