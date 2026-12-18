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
package org.atmosphere.ai.human;

import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEnvironment;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterFactory;
import org.atmosphere.cpr.BroadcasterListenerAdapter;
import org.atmosphere.cpr.ClusterBroadcastFilter;
import org.atmosphere.cpr.Deliver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Relays the answer to a {@link HumanDesk} question to whichever node holds
 * the question: "answer on any node", as {@code ClusterApprovalRelay} does for
 * tool approvals, and turned on by the same knob
 * ({@link AiConfig#APPROVAL_CLUSTER_RELAY_PROPERTY}).
 *
 * <h2>The problem</h2>
 *
 * <p>A question is pending in the {@link HumanInputs} of the node that asked
 * it; a question a durable run parked on is pending on the node that parked
 * the run, which alone records its answer and wakes the run (another node
 * sharing the run's journal leaves the run to it while it is alive). Behind a
 * load balancer the answer can land on another node, which has no question by
 * that id ({@link HumanInputs.AnswerOutcome#UNKNOWN}).</p>
 *
 * <h2>The mechanism</h2>
 *
 * <p>The receiving node publishes the answer, with the answerer it
 * authenticated (principal, connection, roles), on a dedicated cluster
 * channel; every node takes it as an answer from that answerer to its own
 * questions ({@link HumanInputs#answer}). {@link HumanInputs.AnswerOutcome#UNKNOWN}
 * is a side-effect-free no-op, so only the node holding the question acts,
 * and it checks who may answer as for any answer: an {@code anonymous} run's
 * question, answered only on the connection that asked it, is refused there.
 * A relayed answer is never published again, so an id no node holds cannot
 * bounce between nodes. The receiving node is not told how the holding node
 * took the answer.</p>
 *
 * <h2>Scope and safety</h2>
 *
 * <ul>
 *   <li><b>Opt-in, per application,</b> with the approval relay's knob; the
 *       AI endpoints and the park timers install it for their own application
 *       ({@link #forApplication}), and the framework's shutdown removes it.
 *       With no cluster broadcaster the channel stays node-local, and an
 *       answer to a question of another node goes unanswered; installing the
 *       relay on such a channel logs a WARN. The receiving node is never told
 *       whether the holding node took the answer: its client sees the run go
 *       on, or not. Only the AI endpoint's answers are relayed; an answer
 *       through an {@code AiPipeline} (A2A, AG-UI, agents, coordinator,
 *       in-process) is taken on its own node only.</li>
 *   <li><b>Trusted channel.</b> The holding node trusts the answerer the
 *       receiving node names: enable it only where the cluster bus is
 *       trusted, as for approvals. A message on the channel that is not a
 *       well-formed relayed answer is dropped.</li>
 * </ul>
 *
 * @since 4.0
 */
public final class ClusterHumanInputRelay {

    private static final Logger logger = LoggerFactory.getLogger(ClusterHumanInputRelay.class);

    /** Dedicated broadcaster id, beside the approval relay's. */
    public static final String CHANNEL = "/__atmosphere/human-inputs";

    /** Where an application keeps its relay, or {@link Boolean#FALSE} when it has none. */
    static final String PROPERTY = ClusterHumanInputRelay.class.getName();

    /** The {@code type} of a relayed answer on the channel. */
    static final String TYPE = "human-input-relay";

    /** The largest relayed message read, in characters: an answer, its id and its answerer. */
    static final int MAX_RELAYED_CHARS = 2 * HumanInputs.MAX_ANSWER_BYTES + 4096;

    private static final tools.jackson.databind.ObjectMapper JSON =
            tools.jackson.databind.json.JsonMapper.builder().build();

    private final BroadcasterFactory factory;
    private final Listener listener;
    private final AtomicBoolean closed = new AtomicBoolean();

    private ClusterHumanInputRelay(BroadcasterFactory factory, HumanInputs inputs) {
        this.factory = factory;
        this.listener = new Listener(inputs);
    }

    /**
     * The relay of the application {@code config} belongs to, installed on the
     * first call when the application turns the cluster relay on
     * ({@link AiConfig#APPROVAL_CLUSTER_RELAY_PROPERTY}). The application's
     * shutdown removes it (Correctness Invariant #1).
     *
     * @param config the application's configuration
     * @return the application's relay; empty when the application does not
     *         turn it on, has no broadcaster for the channel, or was destroyed
     */
    public static Optional<ClusterHumanInputRelay> forApplication(AtmosphereConfig config) {
        if (config == null || config.framework() == null || config.framework().isDestroyed()) {
            return Optional.empty();
        }
        var existing = config.properties().get(PROPERTY);
        if (existing instanceof ClusterHumanInputRelay relay) {
            return relay.closed.get() ? Optional.empty() : Optional.of(relay);
        }
        if (Boolean.FALSE.equals(existing)) {
            return Optional.empty();
        }
        var enabled = AiEnvironment.of(config).knob(AiConfig.APPROVAL_CLUSTER_RELAY_PROPERTY)
                .map(value -> Boolean.parseBoolean(value.trim()))
                .orElse(false);
        if (!enabled) {
            config.properties().putIfAbsent(PROPERTY, Boolean.FALSE);
            return Optional.empty();
        }
        var factory = config.getBroadcasterFactory();
        var broadcaster = factory == null ? null : factory.lookup(CHANNEL, true);
        if (broadcaster == null) {
            logger.warn("Cluster human input relay not installed: no broadcaster for {}", CHANNEL);
            config.properties().putIfAbsent(PROPERTY, Boolean.FALSE);
            return Optional.empty();
        }
        var created = new ClusterHumanInputRelay(factory, HumanInputs.of(config));
        var previous = config.properties().putIfAbsent(PROPERTY, created);
        if (previous instanceof ClusterHumanInputRelay other) {
            return other.closed.get() ? Optional.empty() : Optional.of(other);
        }
        if (previous != null) {
            return Optional.empty();
        }
        broadcaster.addBroadcasterListener(created.listener);
        config.shutdownHook(created::close);
        // Destroy marks the framework destroyed before it runs the shutdown hooks
        // and then clears them: seen destroyed now, the hook may be too late.
        if (config.framework().isDestroyed()) {
            created.close();
            return Optional.empty();
        }
        if (nodeLocal(broadcaster)) {
            logger.warn("Cluster human input relay installed on {}, but its broadcaster ({}) has no cluster "
                    + "transport (no cluster broadcaster, no ClusterBroadcastFilter): answers relay only to this "
                    + "node, and an answer to a question pending on another node is not recorded there",
                    CHANNEL, broadcaster.getClass().getName());
        } else {
            logger.info("Cluster human input relay installed on {}: questions may be answered on any node",
                    CHANNEL);
        }
        return Optional.of(created);
    }

    /**
     * Whether {@code broadcaster}, as it is now, carries nothing to other
     * nodes: one of the runtime's own broadcasters with no
     * {@link ClusterBroadcastFilter}. A cluster broadcaster (Redis, Kafka, ...)
     * lives outside the runtime's package; a filter added later is not seen.
     */
    static boolean nodeLocal(Broadcaster broadcaster) {
        if (!Broadcaster.class.getPackageName().equals(broadcaster.getClass().getPackageName())) {
            return false;
        }
        var config = broadcaster.getBroadcasterConfig();
        return config == null || config.filters().stream().noneMatch(ClusterBroadcastFilter.class::isInstance);
    }

    /**
     * {@link #forApplication} for a caller that may run before the host
     * finished setting the application up (the park timers, installed at
     * startup): nothing is installed, nor remembered, while the application
     * has no AI environment attached ({@link AiEnvironment#find}) or no
     * broadcaster factory, so a later call, or the first request of an AI
     * endpoint, still installs the relay. It never attaches an environment
     * of its own to the application.
     *
     * @param config the application's configuration
     * @return the application's relay; empty when it is not set up yet, or as
     *         {@link #forApplication}
     */
    public static Optional<ClusterHumanInputRelay> forApplicationOnceSetUp(AtmosphereConfig config) {
        if (config == null || config.framework() == null || config.framework().isDestroyed()
                || AiEnvironment.find(config).isEmpty() || config.getBroadcasterFactory() == null) {
            return Optional.empty();
        }
        return forApplication(config);
    }

    /**
     * Publish an answer no question here took ({@link HumanInputs.AnswerOutcome#UNKNOWN}),
     * from {@code answerer}, so the node holding its question takes it. Call
     * only after the local answer found no question.
     *
     * @param message  the human-input answer, as it arrived
     * @param answerer who sent it, as this node authenticated them
     * @return whether it was handed to the cluster channel
     */
    public boolean publish(String message, HumanInputs.Answerer answerer) {
        Objects.requireNonNull(answerer, "answerer");
        if (closed.get() || HumanInputs.requestIdOf(message).isEmpty()) {
            return false;
        }
        var broadcaster = factory.lookup(CHANNEL, false);
        if (broadcaster == null) {
            return false;
        }
        broadcaster.broadcast(encode(message, answerer));
        logger.debug("Relayed a human input answer no question here took to the cluster on {}", CHANNEL);
        return true;
    }

    /** Whether this relay was removed. */
    public boolean isClosed() {
        return closed.get();
    }

    /** Remove the listener this relay registered. Idempotent; run by the application's shutdown. */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        var broadcaster = factory.lookup(CHANNEL, false);
        if (broadcaster != null) {
            broadcaster.removeBroadcasterListener(listener);
        }
    }

    /** A relayed answer: the answer and who sent it. */
    record Relayed(String message, HumanInputs.Answerer answerer) {
    }

    static String encode(String message, HumanInputs.Answerer answerer) {
        var frame = new LinkedHashMap<String, Object>();
        frame.put("type", TYPE);
        frame.put("principal", answerer.principal());
        frame.put("connectionId", answerer.connectionId());
        frame.put("roles", answerer.roles());
        frame.put("message", message);
        return JSON.writeValueAsString(frame);
    }

    /**
     * Read a relayed answer, or empty for anything else on the channel: not a
     * JSON object of {@link #TYPE}, too large, a field of the wrong kind, or a
     * message that is not a human-input answer.
     */
    static Optional<Relayed> decode(Object raw) {
        if (!(raw instanceof String text) || text.length() > MAX_RELAYED_CHARS) {
            return Optional.empty();
        }
        try {
            var node = JSON.readTree(text);
            if (node == null || !node.isObject() || !TYPE.equals(textOf(node.get("type")))) {
                return Optional.empty();
            }
            var message = textOf(node.get("message"));
            if (message == null || !HumanInputs.isHumanInputMessage(message)) {
                return Optional.empty();
            }
            var principal = node.get("principal");
            var connection = node.get("connectionId");
            if (!isTextOrNull(principal) || !isTextOrNull(connection)) {
                return Optional.empty();
            }
            var roles = new LinkedHashSet<String>();
            var rolesNode = node.get("roles");
            if (rolesNode != null && !rolesNode.isNull()) {
                if (!rolesNode.isArray()) {
                    return Optional.empty();
                }
                for (var role : rolesNode) {
                    if (!role.isString()) {
                        return Optional.empty();
                    }
                    roles.add(role.asString());
                }
            }
            return Optional.of(new Relayed(message,
                    new HumanInputs.Answerer(textOf(principal), textOf(connection), roles)));
        } catch (RuntimeException e) {
            logger.debug("Unreadable message on {}; dropped", CHANNEL, e);
            return Optional.empty();
        }
    }

    private static boolean isTextOrNull(tools.jackson.databind.JsonNode node) {
        return node == null || node.isNull() || node.isString();
    }

    private static String textOf(tools.jackson.databind.JsonNode node) {
        return node != null && node.isString() ? node.asString() : null;
    }

    /**
     * Fires for every message pushed through the channel, including ones a
     * cluster broadcaster received from a peer.
     */
    private static final class Listener extends BroadcasterListenerAdapter {

        private final HumanInputs inputs;

        Listener(HumanInputs inputs) {
            this.inputs = inputs;
        }

        @Override
        public void onMessage(Broadcaster b, Deliver deliver) {
            if (deliver == null) {
                return;
            }
            var relayed = decode(deliver.getMessage()).orElse(null);
            if (relayed == null) {
                return;
            }
            // Taken here only. Never published again: an id no node holds
            // would otherwise bounce around the cluster forever.
            var outcome = inputs.answerRelayed(relayed.message(), relayed.answerer());
            if (outcome != HumanInputs.AnswerOutcome.UNKNOWN) {
                logger.info("Relayed human input answer for {} taken here: {}",
                        HumanInputs.requestIdOf(relayed.message()).orElse("?"), outcome);
            }
        }
    }
}
