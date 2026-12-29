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
package org.atmosphere.container;

import jakarta.servlet.ServletContext;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Extension;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.HandshakeRoles;
import org.atmosphere.cpr.WebSocketProcessorFactory;
import org.atmosphere.util.IOUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JSR 356 (Jakarta WebSocket) {@link org.atmosphere.cpr.AsyncSupport} implementation.
 * Registers WebSocket endpoints with the container and bridges the JSR 356 lifecycle
 * into the Atmosphere framework.
 */
public class JSR356AsyncSupport extends Servlet30CometSupport {

    private static final Logger logger = LoggerFactory.getLogger(JSR356AsyncSupport.class);
    private static final String PATH = "/{path";

    public JSR356AsyncSupport(AtmosphereConfig config) {
        this(config, config.getServletContext());
    }

    public JSR356AsyncSupport(AtmosphereConfig config, ServletContext ctx) {
        super(config);
        ServerContainer container = (ServerContainer) ctx.getAttribute(ServerContainer.class.getName());

        if (container == null) {
            if (ctx.getServerInfo().contains("WebLogic")) {
                logger.error("{} must use JDK 1.8+ with WebSocket", ctx.getServerInfo());
            }
            throw new IllegalStateException("Unable to configure jsr356 at that stage. ServerContainer is null");
        }

        int pathLength = 5;
        String s = config.getInitParameter(ApplicationConfig.JSR356_PATH_MAPPING_LENGTH);
        if (s != null) {
            pathLength = Integer.parseInt(s);
        }
        logger.trace("JSR356 Path mapping Size {}", pathLength);

        String servletPath = config.getInitParameter(ApplicationConfig.JSR356_MAPPING_PATH);
        if (servletPath == null) {
            servletPath = IOUtils.guestServletPath(config);
            if (servletPath.isEmpty() || servletPath.equals("/") || servletPath.equals("/*")) {
                servletPath = PATH +"}";
            }
        }
        logger.info("JSR 356 Mapping path {}", servletPath);
        ServerEndpointConfig.Configurator configurator = IS_RUNNING_ON_QUARKUS ? new QuarkusAtmosphereConfigurator(config.framework())
                : new AtmosphereConfigurator(config.framework());

        StringBuilder b = new StringBuilder(servletPath);
        for (int i = 0; i < pathLength; i++) {
            try {
                container.addEndpoint(ServerEndpointConfig.Builder.create(JSR356Endpoint.class, b.toString())
                        .extensions(new ArrayList<>(container.getInstalledExtensions())).configurator(configurator).build());
            } catch (DeploymentException e) {
                logger.warn("Duplicate Servlet Mapping Path {}. Use {} init-param to prevent this message", servletPath, ApplicationConfig.JSR356_MAPPING_PATH);
                logger.trace("", e);
                servletPath = IOUtils.guestServletPath(config);
                logger.warn("Duplicate guess {}", servletPath, e);
                b.setLength(0);
                b.append(servletPath);
            }
            b.append(PATH).append(i).append("}");
        }
    }

    public boolean supportWebSocket() {
        return true;
    }

    @Override
    public String getContainerName() {
        return super.getContainerName() + " and jsr356/WebSocket API";
    }

    /**
     * A handshake on its way from {@code modifyHandshake} to its endpoint, with
     * the roles its caller was granted. One object: whatever hands the request
     * over cannot give an endpoint the roles of another handshake.
     */
    private record Handshake(HandshakeRequest request, HandshakeRoles.Granted roles) {

        /**
         * Ask {@code request} for the roles the application registered. Only
         * {@code modifyHandshake} may: Tomcat's request throws once it returned.
         */
        static Handshake negotiated(AtmosphereFramework framework, HandshakeRequest request) {
            try {
                return new Handshake(request, framework.getAtmosphereConfig().handshakeRoles()
                        .grantedTo(request.getUserPrincipal(), request::isUserInRole));
            } catch (RuntimeException e) {
                logger.debug("The container could not say who opens a WebSocket; its roles are refused", e);
                return new Handshake(request, HandshakeRoles.Granted.NONE);
            }
        }

        void handTo(JSR356Endpoint endpoint) {
            endpoint.handshakeRequest(request, roles);
        }
    }

    public final static class AtmosphereConfigurator extends ServerEndpointConfig.Configurator {

        private final AtmosphereFramework framework;
        /**
         * GlassFish/Jetty call modifyHandshake BEFORE getEndpointInstance() where other jsr356 do the reverse.
         */
        final ThreadLocal<JSR356Endpoint> endPoint = new ThreadLocal<>();
        private final ThreadLocal<Handshake> hRequest = new ThreadLocal<>();

        private static final AtomicBoolean hasContainerDefaultConfigurator = new AtomicBoolean(Boolean.FALSE);

        static {
            checkContainerDefaultConfigurator();
        }
        
        public AtmosphereConfigurator(AtmosphereFramework framework) {
            this.framework = framework;
        }

        @SuppressWarnings("unchecked")
        public <T> T getEndpointInstance(java.lang.Class<T> endpointClass) throws java.lang.InstantiationException {
            if (JSR356Endpoint.class.isAssignableFrom(endpointClass)) {
                JSR356Endpoint e = new JSR356Endpoint(framework, WebSocketProcessorFactory.getDefault().getWebSocketProcessor(framework));
                if (hRequest.get() != null) {
                    hRequest.get().handTo(e);
                    hRequest.remove();
                } else {
                    endPoint.set(e);
                }
                return (T) e;
            } else {
                return super.getEndpointInstance(endpointClass);
            }
        }

        /**
         * Checkes if a javax.websocket.server.ServerEndpointConfig.Configurator can be fetched via ServiceLoader
         * and stores the result in the boolean variable {@link #hasContainerDefaultConfigurator}.
         * This is necessary e.g. in a scenario where Jetty >= 10 is used as embedded server in an OSGi application,
         * beacause in this scenario the ServiceLoader won't work and a RuntimeException is thrown when calling one of the methods
         * {@link #checkOrigin(String)}, {@link #getNegotiatedSubprotocol(List, List)} or {@link #getNegotiatedExtensions(List, List)}.
         * 
         */
        @SuppressWarnings("unused")
        private static void checkContainerDefaultConfigurator() {
            for(ServerEndpointConfig.Configurator ignored : ServiceLoader.load(jakarta.websocket.server.ServerEndpointConfig.Configurator.class)) {
                hasContainerDefaultConfigurator.set(Boolean.TRUE);
                return;
            }
            hasContainerDefaultConfigurator.set(Boolean.FALSE);
        }

        /**
         * Calls {@link #checkOrigin(String)} in super class if a Default Configurator could be loaded.
         * Otherwise <code>true</code> is returned as default. 
         */
        public boolean checkOrigin(String originHeaderValue) {
            if(hasContainerDefaultConfigurator.get()) {
                return super.checkOrigin(originHeaderValue);
            }
            // no default configurator, returning true as fallback
            return true;
        }

        /**
         * Calls {@link #getNegotiatedSubprotocol(List, List)} in super class if a Default Configurator could be loaded.
         * Otherwise <code>""</code> is returned as default. 
         */
        public String getNegotiatedSubprotocol(List<String> supported, List<String> requested) {
            if(hasContainerDefaultConfigurator.get()) {
                return super.getNegotiatedSubprotocol(supported, requested);
            }
            // no default configurator, returning "" as fallback
            return "";
        }

        /**
         * Calls {@link #getNegotiatedExtensions(List, List)} in super class if a Default Configurator could be loaded.
         * Otherwise the list of matching extensions is returned as default. 
         */
        public List<Extension> getNegotiatedExtensions(List<Extension> installed, List<Extension> requested) {
            if(hasContainerDefaultConfigurator.get()) {
                return super.getNegotiatedExtensions(installed, requested);
            }
            
            // no default configurator, find matching extensions as default implementation
            List<Extension> negotiatedExtensions = new ArrayList<>();
            for (Extension ext : requested) {
                // Only choose the first extension if multiple with the same name.
                long matches = negotiatedExtensions.stream().filter(e -> e.getName().equals(ext.getName())).count();
                if (matches == 0)
                    negotiatedExtensions.add(ext);
            }

            return negotiatedExtensions;
        }

        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request, HandshakeResponse response) {
            // Broken GlassFish, which call modifyHandshake BEFORE getEndpointInstance!
            var handshake = Handshake.negotiated(framework, request);
            if (endPoint.get() == null) {
                hRequest.set(handshake);
            } else {
                handshake.handTo(endPoint.get());
                endPoint.remove();
            }
        }
    }

    private static final boolean IS_RUNNING_ON_QUARKUS;
    static {
        boolean runningOnQuarkus = false;
        try {
            Class.forName("io.quarkus.runtime.Quarkus");
            runningOnQuarkus = true;
        } catch (ClassNotFoundException ex) {
            // class not found, not running on Quarkus. Just ignore the exception.
        }
        IS_RUNNING_ON_QUARKUS = runningOnQuarkus;
    }

    /**
     * What Quarkus keeps with one request, through its Vert.x context: Quarkus
     * makes both calls of a handshake on the context of the upgrade request.
     * Reached by reflection, this module does not depend on Vert.x.
     */
    private record RequestLocals(Method put, Method get, Method remove) {

        private static final String HANDSHAKE = RequestLocals.class.getName() + ".handshake";

        /** @return {@code null} on a Quarkus that has none */
        static RequestLocals find() {
            try {
                var locals = Class.forName("io.smallrye.common.vertx.ContextLocals");
                return new RequestLocals(locals.getMethod("put", String.class, Object.class),
                        locals.getMethod("get", String.class, Object.class),
                        locals.getMethod("remove", String.class));
            } catch (ReflectiveOperationException | LinkageError e) {
                logger.debug("No request-scoped storage: WebSocket handshakes are handed over one at a time", e);
                return null;
            }
        }

        void keep(Handshake handshake) {
            call(put, HANDSHAKE, handshake);
        }

        /** @return the handshake of the current request, once; {@code null} when it has none */
        Handshake take() {
            var handshake = (Handshake) call(get, HANDSHAKE, null);
            call(remove, HANDSHAKE);
            return handshake;
        }

        private static Object call(Method method, Object... arguments) {
            try {
                return method.invoke(null, arguments);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("The WebSocket handshake could not be handed to its endpoint", e);
            }
        }
    }

    public final static class QuarkusAtmosphereConfigurator extends ServerEndpointConfig.Configurator {

        private final AtmosphereFramework framework;
        /**
         * Quarkus call modifyHandshake BEFORE getEndpointInstance() where other jsr356 do the reverse.
         * However, because of VertX the thread pool of Undertow handling regular http requests
         * differ to the thread pool handling websocket requests, so we can't use ThreadLocals to remember
         * the HandshakeRequest. Use BlockingDeque with the capacity of 1 since we don't want
         * the requests to get mixed up in case of high concurrency.
         *
         * The reasoning for BlockingDeque is that we expect that a call to getEndpointInstance() will
         * immediately follow call to modifyHandshake(). We will therefore store the request into this deque,
         * and we will pick it up in getEndpointInstance().
         *
         * The deque has a capacity of 1: if there are any concurrent attempts to initialize the endpoint,
         * any follow-up modifyHandshake() will be delayed until the getEndpointInstance() is called.
         *
         * For the ThreadLocal-based solution see the original JSR356AsyncSupport class from Atmosphere.
         *
         * getEndpointInstance() follows only once the answer to the upgrade is written: a client that does
         * not read delays it, and every other handshake with it. The deque is therefore used only when
         * there are no {@link RequestLocals} to keep each handshake with its own request.
         */
        private final BlockingDeque<Handshake> requests = new LinkedBlockingDeque<>(1);
        private final RequestLocals requestLocals = RequestLocals.find();

        public QuarkusAtmosphereConfigurator(AtmosphereFramework framework) {
            this.framework = framework;
        }

        @SuppressWarnings("unchecked")
        public <T> T getEndpointInstance(Class<T> endpointClass) throws InstantiationException {
            if (JSR356Endpoint.class.isAssignableFrom(endpointClass)) {
                JSR356Endpoint e = new JSR356Endpoint(framework, WebSocketProcessorFactory.getDefault().getWebSocketProcessor(framework));
                var handshake = requestLocals == null ? requests.removeFirst() : requestLocals.take();
                if (handshake == null) {
                    throw new InstantiationException("No handshake was negotiated for this WebSocket");
                }
                handshake.handTo(e);
                return (T) e;
            } else {
                return super.getEndpointInstance(endpointClass);
            }
        }

        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request, HandshakeResponse response) {
            var handshake = Handshake.negotiated(framework, request);
            if (requestLocals != null) {
                requestLocals.keep(handshake);
                return;
            }
            try {
                // if there's an ongoing endpoint initialization, delay this call
                // until the getEndpointInstance() has been called.
                if (!requests.offer(handshake, 1, TimeUnit.SECONDS)) {
                    throw new RuntimeException("Timed out waiting for getEndpointInstance() to be called");
                }
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
    }
}
