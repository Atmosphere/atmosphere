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
package org.atmosphere.util;

import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereObjectFactory;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.handler.AnnotatedProxy;
import org.atmosphere.handler.ReflectorServletProcessor;
import org.atmosphere.inject.InjectableObjectFactory;
import org.atmosphere.websocket.WebSocket;
import org.atmosphere.websocket.WebSocketProcessor.WebSocketHandlerProxy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;

import static org.atmosphere.cpr.ApplicationConfig.SUSPENDED_ATMOSPHERE_RESOURCE_UUID;
import static org.atmosphere.cpr.FrameworkConfig.NEED_RUNTIME_INJECTION;
import static org.atmosphere.cpr.HeaderConfig.WEBSOCKET_UPGRADE;

/**
 * Utils class.
 *
 * @author Jeanfrancois Arcand
 */
public final class Utils {

    private static boolean RUNNING_TEST = false;
    static {
        try {
            // Check if JUnit 5 is on the classpath
            Class.forName("org.junit.jupiter.api.Test");
            RUNNING_TEST = true;
        } catch (ClassNotFoundException aE) {
        }
    }

    /**
     * The logger.
     */
    private static final Logger LOGGER = LoggerFactory.getLogger(Utils.class);

    public static boolean webSocketEnabled(HttpServletRequest request) {

        if (closeMessage(request) || !webSocketQueryStringPresentOrNull(request)) return false;

        boolean allowWebSocketWithoutHeaders = request.getHeader(HeaderConfig.X_ATMO_WEBSOCKET_PROXY) != null;
        if (allowWebSocketWithoutHeaders) return true;

        return rawWebSocket(request);
    }

    public static boolean rawWebSocket(HttpServletRequest request) {
        Enumeration<String> connection = request.getHeaders("Connection");
        if (connection == null || !connection.hasMoreElements()) {
            connection = request.getHeaders("connection");
        }

        if (connection != null && connection.hasMoreElements()) {
            String[] e = connection.nextElement().split(",");
            for (String upgrade : e) {
                if (upgrade.trim().equalsIgnoreCase(WEBSOCKET_UPGRADE)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean firefoxWebSocketEnabled(HttpServletRequest request) {
        return webSocketEnabled(request)
                && request.getHeader(HeaderConfig.X_ATMO_PROTOCOL) != null
                && request.getHeader(HeaderConfig.X_ATMO_PROTOCOL).equals("true")
                && request.getHeader("User-Agent") != null
                && request.getHeader("User-Agent").toLowerCase().contains("firefox");
    }

    public static boolean twoConnectionsTransport(AtmosphereResource.TRANSPORT t) {
        return switch (t) {
            case LONG_POLLING, STREAMING, SSE, POLLING, HTMLFILE -> true;
            default -> false;
        };
    }

    public static boolean webSocketQueryStringPresentOrNull(HttpServletRequest request) {
        String transport = request.getHeader(HeaderConfig.X_ATMOSPHERE_TRANSPORT);
        if (transport == null) {
            // ignore so other framework client can work
            return true;
        } else {
            return transport.equalsIgnoreCase(HeaderConfig.WEBSOCKET_TRANSPORT);
        }
    }

    /**
     * The name of the transport a resource's client is connected with, for
     * reports (admin, MCP, tracing, logs). It is
     * {@link AtmosphereResource#transport()}'s name, except for a WebTransport
     * session: it is bridged onto the WebSocket processor and runs with
     * {@link AtmosphereResource.TRANSPORT#WEBSOCKET} semantics, so
     * {@code transport()} says {@code WEBSOCKET} while the client is on
     * HTTP/3. Such a resource carries {@link FrameworkConfig#WEBTRANSPORT_SESSION}
     * and is reported as {@code WEBTRANSPORT}.
     *
     * @param r the resource
     * @return the upper-case transport name, {@code UNDEFINED} when unknown
     */
    public static String transportName(AtmosphereResource r) {
        if (webTransportSession(r)) {
            return HeaderConfig.WEBTRANSPORT_TRANSPORT.toUpperCase(java.util.Locale.ROOT);
        }
        var transport = r.transport();
        return transport == null ? AtmosphereResource.TRANSPORT.UNDEFINED.name() : transport.name();
    }

    private static boolean webTransportSession(AtmosphereResource r) {
        if (r instanceof AtmosphereResourceImpl impl) {
            // getRequest(false): a report may run after the request went out of
            // scope (a disconnect); the snapshot the WebSocket took at open
            // outlives the request's own attributes, which destroy() clears.
            var request = impl.getRequest(false);
            if (request != null && request.getAttribute(FrameworkConfig.WEBTRANSPORT_SESSION) != null) {
                return true;
            }
            var webSocket = impl.webSocket();
            return webSocket != null && webSocket.attributes() != null
                    && webSocket.attributes().get(FrameworkConfig.WEBTRANSPORT_SESSION) != null;
        }
        try {
            var request = r.getRequest();
            return request != null && request.getAttribute(FrameworkConfig.WEBTRANSPORT_SESSION) != null;
        } catch (IllegalStateException e) {
            LOGGER.trace("Request of {} no longer in scope", r.uuid(), e);
            return false;
        }
    }

    public static boolean resumableTransport(AtmosphereResource.TRANSPORT t) {
        return switch (t) {
            case LONG_POLLING -> true;
            default -> false;
        };
    }

    public static boolean pollableTransport(AtmosphereResource.TRANSPORT t) {
        return switch (t) {
            case POLLING, CLOSE, AJAX -> true;
            default -> false;
        };
    }

    public static boolean pushMessage(AtmosphereResource.TRANSPORT t) {
        return switch (t) {
            case POLLING, UNDEFINED, AJAX -> true;
            default -> false;
        };
    }

    public static boolean atmosphereProtocol(AtmosphereRequest r) {
        String p = r.getHeader(HeaderConfig.X_ATMO_PROTOCOL);
        return (Boolean.parseBoolean(p));
    }

    public static boolean webSocketMessage(AtmosphereResource r) {
        AtmosphereRequest request = ((AtmosphereResourceImpl) r).getRequest(false);
        return request.getAttribute(FrameworkConfig.WEBSOCKET_MESSAGE) != null;
    }

    /**
     * A parameter that is optional to the caller: {@link AtmosphereRequest#getParameter(String)}, or {@code null}
     * as well when the container throws because it cannot decode the query string, or the form, of the request.
     *
     * @since 4.0.86
     */
    public static String optionalParameter(AtmosphereRequest request, String name) {
        try {
            return request.getParameter(name);
        } catch (RuntimeException e) {
            LOGGER.debug("The parameters of a request could not be read; {} is taken for absent", name, e);
            return null;
        }
    }

    public static boolean properProtocol(HttpServletRequest request) {
        Enumeration<String> connection = request.getHeaders("Connection");
        if (connection == null || !connection.hasMoreElements()) {
            connection = request.getHeaders("connection");
        }

        boolean isOK = false;
        boolean isWebSocket = (request.getHeader("sec-websocket-version") != null || request.getHeader("Sec-WebSocket-Draft") != null);
        if (connection != null && connection.hasMoreElements()) {
            String[] e = connection.nextElement().split(",");
            for (String upgrade : e) {
                if (upgrade.trim().equalsIgnoreCase("upgrade")) {
                    isOK = true;
                    break;
                }
            }
        }
        return !isWebSocket || isOK;
    }

    /**
     * The connection {@code r} belongs to when it was dispatched over a
     * WebSocket: the resource of the socket it came through. Another connection
     * may be registered under the same uuid, so the uuid only decides when the
     * socket cannot be told.
     *
     * @param r the resource of a WebSocket's handshake, or of one of its frames
     * @return the socket's resource, or {@code r} when there is none
     */
    public static AtmosphereResource websocketResource(AtmosphereResource r) {
        var impl = (AtmosphereResourceImpl) r;
        var webSocket = webSocketOf(impl);
        if (webSocket != null) {
            var connection = webSocket.resource();
            return connection != null ? connection : r;
        }
        String parentUUID = (String) impl.getRequest(false).getAttribute(SUSPENDED_ATMOSPHERE_RESOURCE_UUID);
        if (parentUUID != null) {
            return r.getAtmosphereConfig().resourcesFactory().findResource(parentUUID).orElse(r);
        }
        return r;
    }

    /** The WebSocket that {@code r}, the resource of its handshake or of one of its frames, came through, if any. */
    public static WebSocket webSocketOf(AtmosphereResourceImpl r) {
        if (r.webSocket() != null) {
            return r.webSocket();
        }
        return r.getResponse(false) != null && r.getResponse(false).getAsyncIOWriter() instanceof WebSocket writer
                ? writer : null;
    }

    public static boolean closeMessage(HttpServletRequest request) {
        String s = request.getHeader(HeaderConfig.X_ATMOSPHERE_TRANSPORT);
        return s != null && s.equalsIgnoreCase(HeaderConfig.DISCONNECT_TRANSPORT_MESSAGE);
    }

    /**
     * <p>
     * Manages the invocation of the given method on the specified 'proxied' instance. Logs any invocation failure.
     * </p>
     *
     * @param proxiedInstance the instance
     * @param m               the method to invoke that belongs to the instance
     * @param o               the optional parameter
     * @return the result of the invocation
     */
    public static Object invoke(final Object proxiedInstance, Method m, Object o) {
        if (m != null) {
            try {
                return m.invoke(proxiedInstance, (o == null || m.getParameterTypes().length == 0) ? new Object[]{} : new Object[]{o});
            } catch (IllegalAccessException | InvocationTargetException e) {
                LOGGER.error("", e);
            }
        }
        LOGGER.trace("No Method Mapped for {}", o);
        return null;
    }

    public static void inject(AtmosphereResource r) throws IllegalAccessException {
        AtmosphereConfig config = r.getAtmosphereConfig();

        // No Injectable supports Injection
        if (config.properties().get(NEED_RUNTIME_INJECTION) == null) {
            return;
        }

        AtmosphereObjectFactory<?> injectableFactory = config.framework().objectFactory();
        if (!(injectableFactory instanceof InjectableObjectFactory)) {
            return;
        }

        Object injectIn = injectWith(r);
        if (injectIn != null) {
            inject(injectIn, injectIn.getClass(), r);
        }
    }

    public static void inject(Object object, Class<?> clazz, AtmosphereResource r) throws IllegalAccessException {
        ((InjectableObjectFactory) r.getAtmosphereConfig().framework().objectFactory()).requestScoped(object, clazz, r);
    }

    public static void inject(Object object, Class<?> clazz, AtmosphereConfig config) throws IllegalAccessException {
        ((InjectableObjectFactory) config.framework().objectFactory()).requestScoped(object, clazz);
    }

    private static Object injectWith(AtmosphereResource r) {
        AtmosphereHandler h = r.getAtmosphereHandler();
        if (AtmosphereFramework.REFLECTOR_ATMOSPHEREHANDLER.getClass().isInstance(h)) {
            WebSocket w = ((AtmosphereResourceImpl) r).webSocket();
            if (w != null && w.webSocketHandler() instanceof WebSocketHandlerProxy proxy) {
                return proxy.proxied();
            } else {
                return null;
            }
        } else {
            return injectWith(h);
        }
    }

    private static Object injectWith(AtmosphereHandler h) {
        if (h instanceof AnnotatedProxy annotatedProxy) {
            return annotatedProxy.target();
        } else if (h instanceof ReflectorServletProcessor reflectorServletProcessor) {
            return reflectorServletProcessor.getServlet();
        } else {
            return h;
        }
    }

    public static Set<Field> getInheritedPrivateFields(Class<?> type) {
        var result = new HashSet<Field>();

        Class<?> i = type;
        while (i != null && i != Object.class) {
            for (Field field : i.getDeclaredFields()) {
                if (!field.isSynthetic()) {
                    result.add(field);
                }
            }
            i = i.getSuperclass();
        }

        return result;
    }

    public static Set<Method> getInheritedPrivateMethod(Class<?> type) {
        var result = new HashSet<Method>();

        Class<?> i = type;
        while (i != null && i != Object.class) {
            for (Method m : i.getDeclaredMethods()) {
                if (!m.isSynthetic()) {
                    result.add(m);
                }
            }
            i = i.getSuperclass();
        }

        return result;
    }

    public static boolean requestScopedInjection(AtmosphereConfig config, AtmosphereHandler h) {
        AtmosphereObjectFactory<?> injectableFactory = config.framework().objectFactory();
        if (!(injectableFactory instanceof InjectableObjectFactory iof)) {
            return false;
        }

        try {
            Object obj = injectWith(h);
            return obj != null && iof.needRequestScoped(obj.getClass());
        } catch (Exception e) {
            LOGGER.error("", e);
            return false;
        }
    }

    /**
     * Inject custom object. This method is mostly for external framework.
     */
    public static boolean requestScopedInjection(AtmosphereConfig config, Object o) {
        AtmosphereObjectFactory<?> injectableFactory = config.framework().objectFactory();
        if (!(injectableFactory instanceof InjectableObjectFactory iof)) {
            return false;
        }

        try {
            return iof.needRequestScoped(o.getClass());
        } catch (Exception var4) {
            LOGGER.error("", var4);
            return false;
        }
    }

    public static String pathInfo(AtmosphereRequest request) {
        String pathInfo = null;
        String path;
        try {
            pathInfo = request.getPathInfo();
        } catch (IllegalStateException ex) {
            // http://java.net/jira/browse/GRIZZLY-1301
        }

        if (pathInfo != null) {
            path = request.getServletPath() + pathInfo;
        } else {
            path = request.getServletPath();
        }

        if (path == null || path.isEmpty()) {
            path = "/";
        }
        return path;
    }

    public static boolean isRunningTest() {
        return RUNNING_TEST;
    }

    /**
     * The name of the caller the container or an Atmosphere interceptor
     * authenticated {@code request} as, or {@code null} for nobody. Throws what
     * the container throws for a request it already recycled: a caller deciding
     * on an identity treats that as one it cannot read, not as nobody.
     *
     * @param request the request
     * @return the principal's name, or {@code null}
     */
    public static String principalName(AtmosphereRequest request) {
        if (request == null) {
            return null;
        }
        if (request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL) instanceof java.security.Principal p) {
            return p.getName();
        }
        var principal = request.getUserPrincipal();
        return principal != null ? principal.getName() : null;
    }
}
