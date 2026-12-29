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

import org.atmosphere.ai.AiConversationMemory;
import org.atmosphere.ai.AiMetrics;
import org.atmosphere.ai.InMemoryConversationMemory;
import org.atmosphere.ai.PersistentConversationMemory;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.ai.tool.DefaultToolRegistry;
import org.atmosphere.config.managed.AnnotatedLifecycle;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceEventImpl;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A run that parked on a question before anything was stored is driven on
 * without its connection: the turn it ends with is stored as the owner's its
 * connection was, on the node that parked it and after a restart.
 */
class ParkedRunConversationOwnerTest {

    private static final String ALICE = AiEndpointHandler.ownerDigest("alice");

    private final ParkTestSupport.ConversationStore store = new ParkTestSupport.ConversationStore();
    private final DurableEndpointHarness.StubRuntime runtime = new DurableEndpointHarness.StubRuntime();
    private final String uuid = UUID.randomUUID().toString();
    private ParkTestSupport.LoggingJournal journal;
    private DurableEndpointHarness first;
    private DurableEndpointHarness second;
    private AiEndpointHandler handler;
    /** What each node deployed keeps conversations in. */
    private java.util.function.Supplier<AiConversationMemory> memory = () -> new PersistentConversationMemory(store);
    private String questionId;
    private String runId;

    @BeforeEach
    void setUp() {
        ParkTestSupport.ParkingEndpoint.reset();
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.ASK_THEN_STREAM;
        journal = new ParkTestSupport.LoggingJournal();
        first = node("node-a");
        second = node("node-b");
    }

    @AfterEach
    void tearDown() {
        ParkTestSupport.ParkingEndpoint.reset();
        second.close();
        first.close();
    }

    @Test
    void theLiveConnectionGoesOnWithTheTurnItsParkedRunEndedWith() throws Exception {
        var alice = parkFirstRunOf("alice");

        answer(first, alice);

        assertEquals(ALICE, storedOwner());
        promptAgain(alice);
        DurableEndpointHarness.awaitThat(() -> history(ALICE).size() == 4, "the next turn is added to it");
        assertEquals(List.of(0, 2), runtime.histories.stream().map(List::size).toList(),
                "the model is given the first turn with the second");
    }

    @Test
    void theOwnerOfARunParkedBeforeARestartGoesOnWithItsTurn() throws Exception {
        parkFirstRunOf("alice");
        restart();
        var back = second.opened(handler, "alice", uuid);

        answer(second, back);

        assertEquals(ALICE, storedOwner());
        promptAgain(back);
        DurableEndpointHarness.awaitThat(() -> history(ALICE).size() == 4, "the next turn is added to it");
    }

    @Test
    void aRunParkedBeforeARestartWhoseConnectionIsNotBackLeavesNothingStored() throws Exception {
        parkFirstRunOf("alice");
        restart();

        answer(second, second.opened(handler, "alice", UUID.randomUUID().toString()));

        DurableEndpointHarness.awaitThat(store.values::isEmpty, "cleared: " + store.values);
        assertEquals(1, runtime.calls.get());
    }

    /** What the run kept being asked for is not mixed into, nor locks out, another identity's conversation. */
    @Test
    void theTurnIsNotAddedToTheConversationOfTheIdentityThatTookTheIdSince() throws Exception {
        parkFirstRunOf("alice");
        restart();
        var bob = second.opened(handler, "bob", uuid);

        answer(second, second.opened(handler, "alice", UUID.randomUUID().toString()));

        assertTrue(store.values.isEmpty(), "nothing is stored under Bob's id: " + store.values);
        assertTrue(handler.dispatchPrompt(bob, "order"));
        assertNotNull(ParkTestSupport.questionShownTo(second, bob));
    }

    @Test
    void aRunOfAnUnauthenticatedConnectionStoresNothingUnderAnIdAUserSignedInWithSince() throws Exception {
        parkFirstRunOf(null);
        restart();
        second.opened(handler, "alice", uuid);

        answer(second, second.opened(handler, "alice", UUID.randomUUID().toString()));

        assertTrue(store.values.isEmpty(), "Alice's id has no conversation of nobody's: " + store.values);
    }

    @Test
    void theTurnOfARunOfAnUnauthenticatedConnectionIsNobodys() throws Exception {
        var connection = parkFirstRunOf(null);

        answer(first, connection);

        assertNull(storedOwner());
        assertEquals(2, history(null).size());
    }

    /** A run parked by a version that did not record whose its conversation is: its principal's. */
    @Test
    void aRunParkedByAnOlderVersionStoresItsTurnAsItsPrincipals() throws Exception {
        journal.dropMemoryOwner = true;
        parkFirstRunOf("alice");
        restart();
        var back = second.opened(handler, "alice", uuid);

        answer(second, back);

        assertEquals(ALICE, storedOwner());
    }

    /** What that version stored has no owner: as an identity that connects under the id, the run starts without it. */
    @Test
    void aRunParkedByAnOlderVersionStartsWithoutWhatIsStoredWithoutAnOwner() throws Exception {
        journal.dropMemoryOwner = true;
        parkFirstRunOf("alice");
        new PersistentConversationMemory(store).addMessage(uuid, ChatMessage.user("earlier"));
        restart();

        answer(second, second.opened(handler, "alice", UUID.randomUUID().toString()));

        assertEquals(List.of(0), runtime.histories.stream().map(List::size).toList());
        DurableEndpointHarness.awaitThat(store.values::isEmpty, "cleared: " + store.values);
    }

    @Test
    void aRunParkedByAnOlderVersionAddsNothingToAConversationAnAnonymousConnectionHolds() throws Exception {
        journal.dropMemoryOwner = true;
        parkFirstRunOf("alice");
        restart();
        second.opened(handler, null, uuid);
        new PersistentConversationMemory(store).addMessage(uuid, ChatMessage.user("nobody's"));

        answer(second, second.opened(handler, "alice", UUID.randomUUID().toString()));

        assertEquals(List.of(ChatMessage.user("nobody's")), history(null));
        assertEquals(List.of(0), runtime.histories.stream().map(List::size).toList());
    }

    /** The connection that came back under the id owns the conversation: it is cleared when that one leaves. */
    @Test
    void theOwnerBackUnderTheIdWhileTheRunIsParkedKeepsTheConversationUntilSheLeaves() throws Exception {
        var alice = parkFirstRunOf("alice");
        leave(alice);
        var back = first.opened(handler, "alice", uuid);

        answer(first, back);

        assertEquals(ALICE, storedOwner());
        assertEquals(2, history(ALICE).size());
        assertEquals("alice", handler.trackingIdOwner(uuid));

        leave(back);
        assertTrue(store.values.isEmpty(), "cleared: " + store.values);
        assertNull(handler.trackingIdOwner(uuid));
    }

    /** An anonymous connection holds no id, but is there: the run neither locks it out nor leaves anything. */
    @Test
    void theTurnIsNotAddedUnderAnIdAnAnonymousConnectionTookSince() throws Exception {
        parkFirstRunOf("alice");
        restart();
        var anonymous = second.opened(handler, null, uuid);

        answer(second, second.opened(handler, "alice", UUID.randomUUID().toString()));

        assertTrue(store.values.isEmpty(), "nothing is stored under the id: " + store.values);
        promptAgain(anonymous);
        DurableEndpointHarness.awaitThat(() -> history(null).size() == 2, "its own turn is stored as nobody's");
        leave(anonymous);
        assertTrue(store.values.isEmpty(), "cleared: " + store.values);
        second.opened(handler, null, uuid);
    }

    @Test
    void theTurnIsNotAddedUnderTheIdOfAnAnonymousLongPollingClientBetweenTwoPolls() throws Exception {
        parkFirstRunOf("alice");
        restart();
        second.polled(handler, null, uuid);
        var saved = new java.util.concurrent.atomic.AtomicBoolean();
        store.beforeSave.set(() -> saved.set(true));

        answer(second, second.opened(handler, "alice", UUID.randomUUID().toString()));

        assertFalse(saved.get(), "nothing was stored under the id, not even until the run ended");
        second.opened(handler, null, uuid);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bob", ""})
    void theTurnIsNotAddedUnderAnIdInUseAtAnotherEndpoint(String user) throws Exception {
        parkFirstRunOf("alice");
        restart();
        var endpoint = ParkTestSupport.ParkingEndpoint.class;
        var other = new AiEndpointHandler(new ParkTestSupport.ParkingEndpoint(),
                endpoint.getDeclaredMethod("onPrompt", ParkTestSupport.PARAMETERS), 30_000L, "", "/ai/other",
                runtime, List.of(), memory.get(), AnnotatedLifecycle.scan(endpoint), new DefaultToolRegistry(),
                List.of(), List.of(), AiMetrics.NOOP, List.of(), null, Map.of());
        other.init(second.config());
        try {
            second.opened(other, user.isEmpty() ? null : user, uuid);

            answer(second, second.opened(handler, "alice", UUID.randomUUID().toString()));

            assertTrue(store.values.isEmpty(), "nothing is stored under the id: " + store.values);
        } finally {
            other.destroy();
        }
    }

    /** Let in as the turn was being stored, the connection starts with nothing: the run's end clears the turn. */
    @ParameterizedTest
    @ValueSource(strings = {"bob", ""})
    void aTurnStoredAsAnotherConnectionIsLetInIsClearedAsTheRunEnds(String user) throws Exception {
        parkFirstRunOf("alice");
        restart();
        var other = new java.util.concurrent.atomic.AtomicReference<AtmosphereResource>();
        store.beforeSave.set(() -> {
            try {
                other.set(second.opened(handler, user.isEmpty() ? null : user, uuid));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        answer(second, second.opened(handler, "alice", UUID.randomUUID().toString()));

        assertNotNull(other.get(), "the connection was let in");
        assertFalse(store.values.containsKey("atmosphere.owner/" + uuid), "nothing of Alice's is left: " + store.values);
        assertEquals(user.isEmpty() ? null : user, handler.trackingIdOwner(uuid));
        promptAgain(other.get());
        var owner = AiEndpointHandler.ownerDigest(user.isEmpty() ? null : user);
        DurableEndpointHarness.awaitThat(() -> history(owner).size() == 2, "its own turn is stored");
    }

    /** A memory that stores no owners cannot tell whose a conversation is: the id's holder does. */
    @ParameterizedTest
    @ValueSource(strings = {"bob", ""})
    void theRunNeitherReadsNorAddsToTheConversationOfAnotherInAMemoryWithoutOwners(String user) throws Exception {
        var inMemory = new InMemoryConversationMemory();
        memory = () -> inMemory;
        parkFirstRunOf("alice");
        restart();
        second.polled(handler, user.isEmpty() ? null : user, uuid);
        inMemory.addMessage(uuid, ChatMessage.user("another's"));

        answer(second, second.opened(handler, "alice", UUID.randomUUID().toString()));

        assertEquals(List.of(0), runtime.histories.stream().map(List::size).toList());
        assertEquals(List.of(ChatMessage.user("another's")), inMemory.getHistory(uuid));
        assertEquals(user.isEmpty() ? null : user, handler.trackingIdOwner(uuid));
    }

    @Test
    void aRunParkedByAnOlderVersionDropsNothingOfAnAnonymousClientBetweenTwoPolls() throws Exception {
        journal.dropMemoryOwner = true;
        parkFirstRunOf("alice");
        restart();
        second.polled(handler, null, uuid);
        new PersistentConversationMemory(store).addMessage(uuid, ChatMessage.user("nobody's"));

        answer(second, second.opened(handler, "alice", UUID.randomUUID().toString()));

        assertEquals(List.of(ChatMessage.user("nobody's")), history(null));
    }

    /** Between two polls no connection of hers is live, and she goes on all the same: it is hers until she leaves. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theOwnerLongPollingAndBetweenTwoPollsAsTheRunEndsKeepsTheConversationAndTheId(boolean restarted)
            throws Exception {
        endWhileTheOwnerIsBetweenTwoPolls(restarted);

        var poll = nodeAfter(restarted).open(handler, "alice", uuid, "long-polling");
        assertTrue(poll.isSuspended(), "her next poll goes on");
        assertEquals(2, history(ALICE).size());
        leave(poll);

        assertTrue(store.values.isEmpty(), "cleared: " + store.values);
        assertNull(handler.trackingIdOwner(uuid));
    }

    /** She polls no more, and nothing says so: what she left expires with her id. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void whatAnOwnerWhoPollsNoMoreLeftExpires(boolean restarted) throws Exception {
        endWhileTheOwnerIsBetweenTwoPolls(restarted);

        handler.trackingIdIdle(Duration.ZERO);
        var bob = nodeAfter(restarted).opened(handler, "bob", uuid);

        assertTrue(store.values.isEmpty(), "cleared: " + store.values);
        assertEquals("bob", handler.trackingIdOwner(uuid));
        leave(bob);
        assertNull(handler.trackingIdOwner(uuid));
    }

    /** Admitted, her connection is not tracked as live yet. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theOwnerBeingLetInAsTheRunEndsGoesOnWithTheConversation(boolean restarted) throws Exception {
        var alice = parkFirstRunOf("alice");
        gone(restarted, alice);
        var node = nodeAfter(restarted);
        var connecting = node.connecting("alice", uuid, "websocket");
        assertEquals(AiEndpointHandler.Admission.HOLDING, handler.admitConnection(connecting));
        node.config().resourcesFactory().remove(uuid);

        answer(node, node.opened(handler, "alice", UUID.randomUUID().toString()));

        assertEquals(2, history(ALICE).size());
        assertEquals("alice", handler.trackingIdOwner(uuid));
    }

    /** Her lost connection's own run goes on: its end releases the conversation and the id, not the parked run's. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aParkedRunEndingWhileALostConnectionsRunGoesOnLeavesTheReleaseToThatRun(boolean restarted)
            throws Exception {
        var alice = parkFirstRunOf("alice");
        gone(restarted, alice);
        var node = nodeAfter(restarted);
        loseConnectionWithARunGoing(node);

        answer(node, node.opened(handler, "alice", UUID.randomUUID().toString()));

        assertEquals("alice", handler.trackingIdOwner(uuid), "the id stays hers for the run going on");
        assertEquals(2, history(ALICE).size(), "and so does the conversation");

        ParkTestSupport.ParkingEndpoint.wakeHold.countDown();
        DurableEndpointHarness.awaitThat(() -> handler.trackingIdOwner(uuid) == null, "the id is free");
        assertEquals(2, runtime.calls.get(), "that run streamed");
        assertTrue(store.values.isEmpty(), "cleared: " + store.values);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLostConnectionsRunEndingFirstLeavesTheReleaseToTheParkedRun(boolean restarted) throws Exception {
        var alice = parkFirstRunOf("alice");
        gone(restarted, alice);
        var node = nodeAfter(restarted);
        loseConnectionWithARunGoing(node);

        ParkTestSupport.ParkingEndpoint.wakeHold.countDown();
        DurableEndpointHarness.awaitThat(() -> history(ALICE).size() == 2, "its turn is stored");
        assertEquals("alice", handler.trackingIdOwner(uuid), "the id stays hers for the parked run");
        runtime.calls.set(0);
        answer(node, node.opened(handler, "alice", UUID.randomUUID().toString()));

        DurableEndpointHarness.awaitThat(() -> handler.trackingIdOwner(uuid) == null, "the id is free");
        assertTrue(store.values.isEmpty(), "cleared: " + store.values);
    }

    /** The parked run is the lost connection's only one: nothing else is left to release what it held. */
    @Test
    void theEndOfTheParkedRunOfALostConnectionReleasesTheConversationAndTheId() throws Exception {
        var alice = parkFirstRunOf("alice");
        handler.onStateChange(new AtmosphereResourceEventImpl((AtmosphereResourceImpl) alice, true, false));
        first.config().resourcesFactory().remove(uuid);

        answer(first, first.opened(handler, "alice", UUID.randomUUID().toString()));

        DurableEndpointHarness.awaitThat(() -> handler.trackingIdOwner(uuid) == null, "the id is free");
        assertTrue(store.values.isEmpty(), "cleared: " + store.values);
    }

    /** Alice is back under the id, prompts, and her connection drops: its run goes on for the reattach grace. */
    private void loseConnectionWithARunGoing(DurableEndpointHarness node) throws Exception {
        var back = node.opened(handler, "alice", uuid);
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.HOLD_THEN_STREAM;
        assertTrue(handler.dispatchPrompt(back, "and now?"));
        assertTrue(ParkTestSupport.ParkingEndpoint.firstPartSent.await(10, TimeUnit.SECONDS), "its run goes");
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.ASK_THEN_STREAM;
        handler.onStateChange(new AtmosphereResourceEventImpl(back, true, false));
        node.config().resourcesFactory().remove(uuid);
        assertTrue(handler.liveConnection(uuid).isEmpty(), "her connection is gone");
    }

    private void endWhileTheOwnerIsBetweenTwoPolls(boolean restarted) throws Exception {
        var alice = parkFirstRunOf("alice");
        gone(restarted, alice);
        var node = nodeAfter(restarted);
        node.polled(handler, "alice", uuid);

        answer(node, node.opened(handler, "alice", UUID.randomUUID().toString()));

        assertEquals("alice", handler.trackingIdOwner(uuid));
        assertEquals(2, history(ALICE).size(), "the run's turn is there for her next poll");
    }

    /** Alice's connection is gone: with its node, or left. */
    private void gone(boolean restarted, AtmosphereResource alice) throws Exception {
        if (restarted) {
            restart();
        } else {
            leave(alice);
        }
    }

    private DurableEndpointHarness nodeAfter(boolean restarted) {
        return restarted ? second : first;
    }

    private void leave(AtmosphereResource connection) throws Exception {
        var event = mock(AtmosphereResourceEvent.class);
        when(event.getResource()).thenReturn(connection);
        when(event.isClosedByClient()).thenReturn(true);
        handler.onStateChange(event);
        // As the end of a connection does.
        connection.getAtmosphereConfig().resourcesFactory().remove(uuid);
    }

    private DurableEndpointHarness node(String name) {
        return new DurableEndpointHarness(journal, name, Duration.ofMinutes(5), true, Map.of());
    }

    private AiEndpointHandler deploy(DurableEndpointHarness node) throws Exception {
        ParkTestSupport.installTimers(node);
        return node.deploy(ParkTestSupport.ParkingEndpoint.class, ParkTestSupport.PARAMETERS, runtime,
                memory.get(), Map.of(HumanDesk.class, HumanDesk.of(node.config())),
                30_000L);
    }

    private AtmosphereResource parkFirstRunOf(String user) throws Exception {
        handler = deploy(first);
        var connection = first.opened(handler, user, uuid);
        if (user == null) {
            // As @Ready may set it: the run has a principal, its connection holds no id.
            connection.getRequest().setAttribute("ai.userId", "alice");
        }
        assertTrue(handler.dispatchPrompt(connection, "order"));
        questionId = ParkTestSupport.questionShownTo(first, connection);
        runId = ParkTestSupport.runIdShownTo(first, connection);
        awaitParkedOn(first);
        assertTrue(store.values.isEmpty(), "nothing was stored before the question");
        return connection;
    }

    /** The first node is gone; the run is parked on the second one. */
    private void restart() throws Exception {
        first.close();
        handler = deploy(second);
        awaitParkedOn(second);
    }

    private void awaitParkedOn(DurableEndpointHarness node) throws InterruptedException {
        DurableEndpointHarness.awaitThat(() -> DurableRuns.of(node.config()).parkedRuns().state(runId)
                .orElse(null) == ParkedRuns.State.PARKED, "the run parks");
    }

    private void answer(DurableEndpointHarness node, AtmosphereResource from) throws Exception {
        assertTrue(handler.dispatchPrompt(from, "/__approval/" + questionId + "/respond \"ship\""));
        node.awaitRunEnd(runId);
        DurableEndpointHarness.awaitThat(() -> !DurableRuns.of(node.config()).parkedRuns().holds(runId),
                "the run is over");
        assertEquals(1, runtime.calls.get(), "the turn after the question ran");
    }

    private void promptAgain(AtmosphereResource from) {
        // This turn asks its question after the model answered.
        ParkTestSupport.ParkingEndpoint.mode = ParkTestSupport.ParkingEndpoint.Mode.STREAM_THEN_ASK;
        assertTrue(handler.dispatchPrompt(from, "and now?"));
    }

    private String storedOwner() {
        return new PersistentConversationMemory(store).stored(uuid).orElseThrow().owner();
    }

    private List<ChatMessage> history(String owner) {
        return new PersistentConversationMemory(store).getHistory(uuid, owner);
    }
}
