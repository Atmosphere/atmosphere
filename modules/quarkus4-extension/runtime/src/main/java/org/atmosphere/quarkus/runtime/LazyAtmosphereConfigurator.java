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
package org.atmosphere.quarkus.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.quarkus.websockets.client.runtime.WebSocketPrincipal;
import io.smallrye.common.vertx.ContextLocals;

import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpointConfig;

import org.atmosphere.container.JSR356Endpoint;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.HandshakeRoles;
import org.atmosphere.cpr.WebSocketProcessorFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Configurator that lazily obtains the AtmosphereFramework reference.
 * The framework is set by {@link QuarkusAtmosphereServlet#init} after the servlet
 * is initialized, which happens after deployment completes.
 * <p>
 * Quarkus's Vert.x WebSocket handler calls {@code modifyHandshake} first, and
 * {@code getEndpointInstance} once its answer to the upgrade is written. That can
 * be much later, when the client has not read what was sent before it, and the
 * event loop negotiates other connections meanwhile. The handshake is therefore
 * kept with the Vert.x context of its own request, on which both calls are made,
 * and not with the thread: it reaches its own endpoint or none.
 * <p>
 * Uses a {@link CountDownLatch} to block WebSocket upgrade requests until the
 * servlet has been initialized. This handles the case where a WebSocket connection
 * arrives before the servlet's {@code init()} has completed.
 * <p>
 * The framework reference is held in a resettable {@link FrameworkHolder} so that
 * Quarkus dev mode live reloads get a fresh latch and framework reference each cycle.
 * Without this, the {@code CountDownLatch} from the previous run would already be
 * counted down, and {@code frameworkRef} would hold a stale (destroyed) framework,
 * causing WebSocket connections after reload to use a dead framework.
 *
 * @see #reset()
 */
public class LazyAtmosphereConfigurator extends ServerEndpointConfig.Configurator {

    private static final Logger logger = LoggerFactory.getLogger(LazyAtmosphereConfigurator.class);
    private static final int FRAMEWORK_WAIT_SECONDS = 30;

    /**
     * Holds an {@link AtmosphereFramework} reference together with a
     * {@link CountDownLatch} that signals when the framework becomes available.
     * A new holder is created on each {@link #reset()} call, ensuring that
     * Quarkus dev mode live reloads start with a fresh, un-signalled latch.
     */
    static final class FrameworkHolder {
        final AtomicReference<AtmosphereFramework> ref = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        // Actions waiting for this lifecycle's framework (whenFramework).
        final java.util.List<java.util.function.Consumer<AtmosphereFramework>> pending = new java.util.ArrayList<>();
    }

    /**
     * The current holder. Swapped atomically by {@link #reset()}.
     */
    static final AtomicReference<FrameworkHolder> holder =
            new AtomicReference<>(new FrameworkHolder());

    /** The handshake a request's context keeps until its endpoint is created. */
    private static final String HANDSHAKE = LazyAtmosphereConfigurator.class.getName() + ".handshake";

    /**
     * Returns the framework if it has been initialized, or {@code null}.
     */
    public static AtmosphereFramework getFramework() {
        return holder.get().ref.get();
    }

    /**
     * Called by {@link QuarkusAtmosphereServlet#init} after the framework is initialized.
     */
    static void setFramework(AtmosphereFramework framework) {
        installBeans(framework);
        FrameworkHolder h = holder.get();
        java.util.List<java.util.function.Consumer<AtmosphereFramework>> actions;
        synchronized (h) {
            h.ref.set(framework);
            actions = java.util.List.copyOf(h.pending);
            h.pending.clear();
        }
        // Before the latch opens, so what they install is in place before a
        // WebSocket upgrade waiting on it proceeds.
        for (var action : actions) {
            run(action, framework);
        }
        h.latch.countDown();
        logger.debug("AtmosphereFramework reference set in configurator");
    }

    /**
     * Run {@code action} with this lifecycle's framework: now when it is
     * initialized, else when {@link QuarkusAtmosphereServlet#init} sets it,
     * before the framework serves a WebSocket upgrade. Never blocks, so a
     * startup observer can install per-application state on the framework
     * whatever the order of the servlet's initialization and its own.
     *
     * @param action what to do with the framework; a failure is logged
     */
    static void whenFramework(java.util.function.Consumer<AtmosphereFramework> action) {
        FrameworkHolder h = holder.get();
        AtmosphereFramework ready;
        synchronized (h) {
            ready = h.ref.get();
            if (ready == null) {
                h.pending.add(action);
                return;
            }
        }
        run(action, ready);
    }

    /** The {@link FrameworkInstaller} beans, first: nothing has the framework yet. */
    private static void installBeans(AtmosphereFramework framework) {
        var container = io.quarkus.arc.Arc.container();
        if (container == null) {
            return;
        }
        for (var installer : container.listAll(FrameworkInstaller.class)) {
            run(fw -> installer.get().install(fw), framework);
        }
    }

    private static void run(java.util.function.Consumer<AtmosphereFramework> action, AtmosphereFramework framework) {
        try {
            action.accept(framework);
        } catch (RuntimeException e) {
            logger.warn("An action waiting for the AtmosphereFramework failed", e);
        }
    }

    /**
     * The initialized framework, waiting for its initialization like a
     * WebSocket endpoint does.
     *
     * @throws IllegalStateException when the framework is not initialized
     *         within the wait, or the wait is interrupted
     */
    static AtmosphereFramework awaitFramework() {
        FrameworkHolder h = holder.get();
        AtmosphereFramework framework = h.ref.get();
        if (framework != null) {
            return framework;
        }
        try {
            if (!h.latch.await(FRAMEWORK_WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for AtmosphereFramework initialization ("
                        + FRAMEWORK_WAIT_SECONDS + "s)");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for AtmosphereFramework", e);
        }
        framework = h.ref.get();
        if (framework == null) {
            throw new IllegalStateException("AtmosphereFramework not available after latch release");
        }
        return framework;
    }

    /**
     * Resets the configurator for a new lifecycle, clearing the stale framework
     * reference and creating a fresh latch. This must be called during shutdown
     * (before Quarkus dev mode live reload re-initializes the servlet) so that
     * the next startup cycle blocks WebSocket upgrades until the new framework
     * is ready.
     */
    static void reset() {
        holder.set(new FrameworkHolder());
        logger.debug("LazyAtmosphereConfigurator reset for new lifecycle");
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getEndpointInstance(Class<T> endpointClass) throws InstantiationException {
        if (JSR356Endpoint.class.isAssignableFrom(endpointClass)) {
            FrameworkHolder h = holder.get();
            AtmosphereFramework framework = h.ref.get();
            if (framework == null) {
                logger.debug("Framework not yet available, waiting up to {}s...", FRAMEWORK_WAIT_SECONDS);
                try {
                    if (!h.latch.await(FRAMEWORK_WAIT_SECONDS, TimeUnit.SECONDS)) {
                        throw new InstantiationException(
                                "Timed out waiting for AtmosphereFramework initialization (" +
                                FRAMEWORK_WAIT_SECONDS + "s)");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InstantiationException("Interrupted waiting for AtmosphereFramework");
                }
                framework = h.ref.get();
                if (framework == null) {
                    throw new InstantiationException("AtmosphereFramework not available after latch release");
                }
            }
            HandshakeRequest request = ContextLocals.<HandshakeRequest>get(HANDSHAKE)
                    .orElseThrow(() -> new InstantiationException("No handshake was negotiated for this WebSocket"));
            ContextLocals.remove(HANDSHAKE);
            JSR356Endpoint e = new JSR356Endpoint(framework,
                    WebSocketProcessorFactory.getDefault().getWebSocketProcessor(framework));
            e.handshakeRequest(request, rolesOf(framework, request));
            return (T) e;
        }
        return super.getEndpointInstance(endpointClass);
    }

    /**
     * The registered roles the caller of a handshake has. Quarkus's own
     * {@code HandshakeRequest.isUserInRole} says no to every role, so the
     * identity its principal carries is asked. Unlike other containers' the
     * request can still be read here, and the framework is known only now.
     */
    private static HandshakeRoles.Granted rolesOf(AtmosphereFramework framework, HandshakeRequest request) {
        if (request.getUserPrincipal() instanceof WebSocketPrincipal caller
                && !caller.getSecurityIdentity().isAnonymous()) {
            return framework.getAtmosphereConfig().handshakeRoles()
                    .grantedTo(caller, caller.getSecurityIdentity()::hasRole);
        }
        return HandshakeRoles.Granted.NONE;
    }

    @Override
    public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request,
                                HandshakeResponse response) {
        ContextLocals.put(HANDSHAKE, request);
    }
}
