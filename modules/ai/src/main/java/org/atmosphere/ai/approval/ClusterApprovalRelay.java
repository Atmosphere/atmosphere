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
package org.atmosphere.ai.approval;

import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEnvironment;
import org.atmosphere.ai.AiStreamingSession;
import org.atmosphere.ai.human.HumanInputs;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterFactory;
import org.atmosphere.cpr.BroadcasterListenerAdapter;
import org.atmosphere.cpr.Deliver;
import org.atmosphere.cpr.InternalChannels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Relays a human's approve/deny decision to whichever node is actually parking
 * the run — "approve on any node".
 *
 * <h2>The problem</h2>
 *
 * <p>A pending approval is a {@code CompletableFuture} on some node's heap
 * ({@link ApprovalRegistry}), and the only way to finish it is to call
 * {@link ApprovalRegistry#resolve} on <em>that</em> node's registry. Behind a
 * load balancer the reviewer's answer routinely lands somewhere else: the
 * receiving node finds no such id, and without this relay it logs a warning and
 * drops the message, so the run sits parked until it times out. That forces
 * sticky sessions on any deployment using HITL.</p>
 *
 * <h2>The mechanism</h2>
 *
 * <p>The receiving node publishes the approval message, with the answerer it
 * authenticated (principal, connection, roles), on a dedicated cluster channel;
 * every node looks for the approval in the live sessions of its own application,
 * and the one holding it completes the future once it checked that the answerer
 * owns the run ({@link AiStreamingSession#tryResolveRelayedApproval}). A node
 * that does not hold the approval does nothing, and a duplicate delivery finds
 * the entry already removed.</p>
 *
 * <h2>Who may answer</h2>
 *
 * <p>The rule {@code ClusterHumanInputRelay} follows for the answers to
 * {@code HumanDesk} questions ({@link HumanInputs.Answerer#ownsRun}): the run's
 * principal, from any node. A run nobody authenticated ({@code anonymous}) is
 * never matched by that name, only by the connection its turn is registered on,
 * and a run whose principal is unknown or could not be resolved is answered on
 * its own connection only, never through the relay. The check comes before
 * anything is resolved: an answer from anyone else, well-formed or not, neither
 * approves nor denies, and the approval stays pending for its owner. An approval
 * names no reviewer roles, so the roles that travel with the answer grant
 * nothing.</p>
 *
 * <p>The transport is Atmosphere's existing cluster plumbing
 * ({@code ClusterBroadcastFilter} / {@code RedisBroadcaster} /
 * {@code KafkaBroadcaster}), so this adds no new infrastructure. Inbound
 * cluster messages reach {@code BroadcasterListener.onMessage} even on a node
 * with no subscriber attached to the channel — the notification fires before
 * {@code DefaultBroadcaster}'s empty-resource early return — which is what lets
 * a headless application node act on an approval answered elsewhere.</p>
 *
 * <h2>Scope and safety</h2>
 *
 * <ul>
 *   <li><b>Opt-in, per application.</b> An application turns it on with
 *       {@link AiConfig#APPROVAL_CLUSTER_RELAY_PROPERTY} {@code =true}; the AI
 *       endpoints install it for their own application on the first request
 *       ({@link #forApplication}), and the framework's shutdown removes it. Two
 *       applications in one JVM each have their own relay, or none. With no
 *       cluster broadcaster configured the broadcast stays node-local, so the
 *       relay degrades to the single-node behaviour rather than failing;
 *       installing it on such a channel logs a WARN.</li>
 *   <li><b>One application.</b> A relay resolves approvals of its own
 *       application only, never those of another application in the JVM.
 *       Applications that share a cluster bus also share this channel, and
 *       their principals are compared by name: give applications with separate
 *       user bases separate buses.</li>
 *   <li><b>No re-publish on the inbound path.</b> A relayed message is only
 *       ever resolved locally, never re-broadcast, so two nodes cannot bounce
 *       an unknown id between them.</li>
 *   <li><b>Trusted channel.</b> An approval message can carry reviewer-edited
 *       tool arguments, and the holding node trusts the answerer the receiving
 *       node names: enable the relay only where the cluster bus is trusted.
 *       The framework lets no client name the channel ({@link InternalChannels}).
 *       A malformed payload from the run's owner keeps
 *       {@link ApprovalRegistry}'s fail-closed deny (Invariant #6).</li>
 *   <li><b>The receiving node is not told</b> how the holding node took the
 *       answer: its client sees the run go on, or not.</li>
 * </ul>
 *
 * <h2>Rolling upgrades</h2>
 *
 * <p>Earlier versions published the bare approval message, which names no
 * answerer. Such a message is dropped here, with one WARN per relay, and an
 * earlier version ignores what this one publishes. While nodes of both kinds
 * run, an answer relayed between them is therefore not recorded, in either
 * direction: the approval stays pending until it is answered on a node that can
 * take it, or expires (its tool call is then not run). Use sticky sessions
 * until every node is upgraded.</p>
 */
public final class ClusterApprovalRelay {

    private static final Logger logger = LoggerFactory.getLogger(ClusterApprovalRelay.class);

    /**
     * Dedicated broadcaster id, under the prefix the framework reserves
     * ({@link InternalChannels}): it is no application's channel, and no client
     * may name it.
     */
    public static final String CHANNEL = InternalChannels.PREFIX + "approvals";

    /** Where an application keeps its relay, or {@link Boolean#FALSE} when it has none. */
    static final String PROPERTY = ClusterApprovalRelay.class.getName();

    /** The {@code type} of a relayed answer on the channel. */
    static final String TYPE = "approval-relay";

    /**
     * The largest relayed message published or read, in characters: an answer as
     * large as a prompt may be by default (1 MiB), escaped, its id and its
     * answerer.
     */
    static final int MAX_RELAYED_CHARS = 2 * 1024 * 1024 + 4096;

    private static final tools.jackson.databind.ObjectMapper JSON =
            tools.jackson.databind.json.JsonMapper.builder().build();

    private final BroadcasterFactory factory;
    private final Listener listener;
    private final AtomicBoolean closed = new AtomicBoolean();

    private ClusterApprovalRelay(BroadcasterFactory factory, AtmosphereConfig config) {
        this.factory = factory;
        this.listener = new Listener(config);
    }

    /**
     * The relay of the application {@code config} belongs to, installed on the
     * first call when the application turns it on
     * ({@link AiConfig#APPROVAL_CLUSTER_RELAY_PROPERTY}). The application's
     * shutdown removes it (Correctness Invariant #1).
     *
     * @param config the application's configuration
     * @return the application's relay; empty when the application does not turn
     *         it on, has no broadcaster for the relay channel, or was destroyed
     */
    public static Optional<ClusterApprovalRelay> forApplication(AtmosphereConfig config) {
        if (config == null || config.framework() == null || config.framework().isDestroyed()) {
            return Optional.empty();
        }
        var existing = config.properties().get(PROPERTY);
        if (existing instanceof ClusterApprovalRelay relay) {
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
            logger.warn("Cluster approval relay not installed: no broadcaster for {}", CHANNEL);
            config.properties().putIfAbsent(PROPERTY, Boolean.FALSE);
            return Optional.empty();
        }
        var created = new ClusterApprovalRelay(factory, config);
        var previous = config.properties().putIfAbsent(PROPERTY, created);
        if (previous instanceof ClusterApprovalRelay other) {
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
        if (InternalChannels.isNodeLocal(broadcaster)) {
            logger.warn("Cluster approval relay installed on {}, but its broadcaster ({}) has no cluster "
                    + "transport (no cluster broadcaster, no ClusterBroadcastFilter): answers relay only to this "
                    + "node, and an answer to an approval pending on another node is not recorded there",
                    CHANNEL, broadcaster.getClass().getName());
        } else {
            logger.info("Cluster approval relay installed on {}: approvals may be answered on any node", CHANNEL);
        }
        return Optional.of(created);
    }

    /**
     * Publish an approval message the local node could not resolve, from
     * {@code answerer}, so the node that holds the approval can.
     *
     * <p>Call only after a local resolve has already failed — publishing an
     * approval this node owns would be a pointless round trip.</p>
     *
     * @param message  the approval wire message, as it arrived
     * @param answerer who sent it, as this node authenticated them
     * @return {@code true} when the message was handed to the cluster channel;
     *         {@code false} for one that is no answer to a tool approval, or
     *         too large to relay
     */
    public boolean publish(String message, HumanInputs.Answerer answerer) {
        Objects.requireNonNull(answerer, "answerer");
        if (closed.get() || !isToolApprovalAnswer(message)) {
            return false;
        }
        var encoded = encode(message, answerer);
        if (encoded.length() > MAX_RELAYED_CHARS) {
            logger.warn("Approval answer of {} characters not relayed to the cluster: over {}",
                    encoded.length(), MAX_RELAYED_CHARS);
            return false;
        }
        var broadcaster = factory.lookup(CHANNEL, false);
        if (broadcaster == null) {
            return false;
        }
        broadcaster.broadcast(encoded);
        logger.debug("Relayed unresolved approval to the cluster on {}", CHANNEL);
        return true;
    }

    /** Whether this relay was removed. */
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Remove the listener this relay registered. Idempotent; run by the
     * application's shutdown.
     */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        var broadcaster = factory.lookup(CHANNEL, false);
        if (broadcaster != null) {
            broadcaster.removeBroadcasterListener(listener);
        }
    }

    /** A relayed answer: the approval message and who sent it. */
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
     * message that is not an answer to a tool approval.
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
            var principal = node.get("principal");
            var connection = node.get("connectionId");
            if (!isToolApprovalAnswer(message) || !isTextOrNull(principal) || !isTextOrNull(connection)) {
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

    /** An answer to a tool approval, not to a {@code HumanDesk} question, which has a relay of its own. */
    private static boolean isToolApprovalAnswer(String message) {
        return ApprovalRegistry.approvalIdOf(message).isPresent() && !HumanInputs.isHumanInputMessage(message);
    }

    private static boolean isTextOrNull(tools.jackson.databind.JsonNode node) {
        return node == null || node.isNull() || node.isString();
    }

    private static String textOf(tools.jackson.databind.JsonNode node) {
        return node != null && node.isString() ? node.asString() : null;
    }

    /**
     * Fires for every message pushed through the relay channel, including ones
     * a cluster broadcaster received from a peer.
     */
    private static final class Listener extends BroadcasterListenerAdapter {

        private final AtmosphereConfig config;
        private final AtomicBoolean bareMessageWarned = new AtomicBoolean();

        Listener(AtmosphereConfig config) {
            this.config = config;
        }

        @Override
        public void onMessage(Broadcaster b, Deliver deliver) {
            if (deliver == null) {
                return;
            }
            if (deliver.getMessage() instanceof String text && ApprovalRegistry.isApprovalMessage(text)) {
                // Names no answerer, so nobody can tell whether it may be taken.
                if (bareMessageWarned.compareAndSet(false, true)) {
                    logger.warn("Dropped an approval answer on {} that names no answerer: a node of an earlier "
                            + "version published it. Answers are not relayed between it and this node until it is "
                            + "upgraded; further ones are dropped without a warning", CHANNEL);
                } else {
                    logger.debug("Dropped an approval answer on {} that names no answerer", CHANNEL);
                }
                return;
            }
            var relayed = decode(deliver.getMessage()).orElse(null);
            if (relayed == null) {
                return;
            }
            // Resolve locally only. Never re-publish: an id no node owns would
            // otherwise bounce around the cluster forever.
            if (AiStreamingSession.tryResolveRelayedApproval(config, relayed.message(), relayed.answerer())) {
                logger.info("Relayed answer to approval {} taken here",
                        ApprovalRegistry.approvalIdOf(relayed.message()).orElse("?"));
            }
        }
    }
}
