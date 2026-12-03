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
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterFactory;
import org.atmosphere.cpr.BroadcasterListenerAdapter;
import org.atmosphere.cpr.Deliver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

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
 * <p>The receiving node re-broadcasts the approval message on a dedicated
 * cluster channel; every node tries it against its own registries, and the one
 * that owns the id completes the future. This is correct by construction rather
 * than by routing, because {@link ApprovalRegistry#resolve} already returns a
 * tri-state in which {@link ApprovalRegistry.ResolveResult#UNKNOWN_ID} is a
 * side-effect-free no-op — a node that does not own the approval simply does
 * nothing, and a duplicate delivery finds the entry already removed.</p>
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
 *       relay degrades to the single-node behaviour rather than failing.</li>
 *   <li><b>No re-publish on the inbound path.</b> A relayed message is only
 *       ever resolved locally, never re-broadcast, so two nodes cannot bounce
 *       an unknown id between them.</li>
 *   <li><b>Trusted channel.</b> An approval message can carry reviewer-edited
 *       tool arguments, and a relayed answer is resolved by approval id on
 *       whichever node holds it, so it rides the operator's existing cluster bus
 *       and adds no new externally-reachable surface: enable it only where that
 *       bus is trusted. Malformed payloads keep {@link ApprovalRegistry}'s
 *       fail-closed deny (Invariant #6).</li>
 * </ul>
 */
public final class ClusterApprovalRelay {

    private static final Logger logger = LoggerFactory.getLogger(ClusterApprovalRelay.class);

    /**
     * Dedicated broadcaster id. Prefixed like the approval wire protocol so it
     * cannot collide with an application's own channel names.
     */
    public static final String CHANNEL = "/__atmosphere/approvals";

    /** Where an application keeps its relay, or {@link Boolean#FALSE} when it has none. */
    static final String PROPERTY = ClusterApprovalRelay.class.getName();

    private final BroadcasterFactory factory;
    private final Listener listener;
    private final AtomicBoolean closed = new AtomicBoolean();

    private ClusterApprovalRelay(BroadcasterFactory factory, Predicate<String> localResolver) {
        this.factory = factory;
        this.listener = new Listener(localResolver);
    }

    /**
     * The relay of the application {@code config} belongs to, installed on the
     * first call when the application turns it on
     * ({@link AiConfig#APPROVAL_CLUSTER_RELAY_PROPERTY}). The application's
     * shutdown removes it (Correctness Invariant #1).
     *
     * @param config        the application's configuration
     * @param localResolver attempts a node-local resolve; returns {@code true}
     *                      iff this node owned the approval
     * @return the application's relay; empty when the application does not turn
     *         it on, has no broadcaster for the relay channel, or was destroyed
     */
    public static Optional<ClusterApprovalRelay> forApplication(AtmosphereConfig config,
                                                                Predicate<String> localResolver) {
        if (config == null || localResolver == null || config.framework() == null
                || config.framework().isDestroyed()) {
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
        var created = new ClusterApprovalRelay(factory, localResolver);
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
        logger.info("Cluster approval relay installed on {}: approvals may be answered on any node", CHANNEL);
        return Optional.of(created);
    }

    /**
     * Publish an approval message the local node could not resolve, so a node
     * that owns it can.
     *
     * <p>Call only after a local resolve has already failed — publishing an
     * approval this node owns would be a pointless round trip.</p>
     *
     * @param message the approval wire message
     * @return {@code true} when the message was handed to the cluster channel
     */
    public boolean publish(String message) {
        if (closed.get() || !ApprovalRegistry.isApprovalMessage(message)) {
            return false;
        }
        var broadcaster = factory.lookup(CHANNEL, false);
        if (broadcaster == null) {
            return false;
        }
        broadcaster.broadcast(message);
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

    /**
     * Fires for every message pushed through the relay channel, including ones
     * a cluster broadcaster received from a peer.
     */
    private static final class Listener extends BroadcasterListenerAdapter {

        private final Predicate<String> resolver;

        Listener(Predicate<String> resolver) {
            this.resolver = resolver;
        }

        @Override
        public void onMessage(Broadcaster b, Deliver deliver) {
            if (deliver == null) {
                return;
            }
            if (!(deliver.getMessage() instanceof String message)
                    || !ApprovalRegistry.isApprovalMessage(message)) {
                return;
            }
            // Resolve locally only. Never re-publish: an id no node owns would
            // otherwise bounce around the cluster forever.
            if (resolver.test(message)) {
                logger.debug("Relayed approval resolved on this node");
            }
        }
    }
}
