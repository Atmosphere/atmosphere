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
package org.atmosphere.websocket;

import org.atmosphere.annotation.AnnotationUtil;
import org.atmosphere.config.service.Singleton;
import org.atmosphere.config.service.WebSocketHandlerService;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AsynchronousProcessor;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereHandlerWrapper;
import org.atmosphere.cpr.AtmosphereInterceptor;
import org.atmosphere.cpr.AtmosphereMappingException;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEventImpl;
import org.atmosphere.cpr.AtmosphereResourceEventListener;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.cpr.InternalChannels;
import org.atmosphere.inject.CallbackScope;
import org.atmosphere.util.DefaultEndpointMapper;
import org.atmosphere.util.EndpointMapper;
import org.atmosphere.util.ExecutorsFactory;
import org.atmosphere.util.Utils;
import org.atmosphere.util.VoidExecutorService;
import org.atmosphere.websocket.WebSocketEventListener.WebSocketEvent;
import org.atmosphere.websocket.protocol.StreamingHttpProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.inject.Named;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.Serializable;
import java.io.StringReader;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.atmosphere.cpr.Action.TYPE.SKIP_ATMOSPHEREHANDLER;
import static org.atmosphere.cpr.ApplicationConfig.ALLOW_WEBSOCKET_STATUS_CODE_1005_AS_DISCONNECT;
import static org.atmosphere.cpr.ApplicationConfig.INVOKE_ATMOSPHERE_INTERCEPTOR_ON_WEBSOCKET_MESSAGE;
import static org.atmosphere.cpr.ApplicationConfig.IN_MEMORY_STREAMING_BUFFER_SIZE;
import static org.atmosphere.cpr.ApplicationConfig.RECYCLE_ATMOSPHERE_REQUEST_RESPONSE;
import static org.atmosphere.cpr.ApplicationConfig.SUSPENDED_ATMOSPHERE_RESOURCE_UUID;
import static org.atmosphere.cpr.ApplicationConfig.WEBSOCKET_PROTOCOL_EXECUTION;
import static org.atmosphere.cpr.AtmosphereFramework.REFLECTOR_ATMOSPHEREHANDLER;
import static org.atmosphere.cpr.Broadcaster.ROOT_MASTER;
import static org.atmosphere.cpr.FrameworkConfig.INJECTED_ATMOSPHERE_RESOURCE;
import static org.atmosphere.websocket.WebSocketEventListener.WebSocketEvent.TYPE.CLOSE;
import static org.atmosphere.websocket.WebSocketEventListener.WebSocketEvent.TYPE.CONNECT;
import static org.atmosphere.websocket.WebSocketEventListener.WebSocketEvent.TYPE.MESSAGE;

/**
 * Like the {@link org.atmosphere.cpr.AsynchronousProcessor} class, this class is responsible for dispatching WebSocket request to the
 * proper {@link org.atmosphere.websocket.WebSocket} implementation. This class can be extended in order to support any protocol
 * running on top  websocket.
 *
 * @author Jeanfrancois Arcand
 */
public class DefaultWebSocketProcessor implements WebSocketProcessor, Serializable, WebSocketPingPongListener {

    private static final long serialVersionUID = 7526472295622776149L;
    private static final Logger logger = LoggerFactory.getLogger(DefaultWebSocketProcessor.class);

    private /* final */ AtmosphereFramework framework;
    private /* final */ WebSocketProtocol webSocketProtocol;
    private /* final */ boolean destroyable;
    private /* final */ boolean executeAsync;
    private ExecutorService asyncExecutor;
    private ScheduledExecutorService scheduler;
    private final Map<String, WebSocketHandlerProxy> handlers = new ConcurrentHashMap<>();
    private final ReentrantLock frameworkLock = new ReentrantLock();
    private final ReentrantLock handlersLock = new ReentrantLock();
    private final EndpointMapper<WebSocketHandlerProxy> mapper = new DefaultEndpointMapper<>();
    private boolean allow1005StatusCode;
    private boolean wildcardMapping;
    // 2MB - like maxPostSize
    private int byteBufferMaxSize = 2097152;
    private int charBufferMaxSize = 2097152;
    private /* final */ long closingTime;
    private AsynchronousProcessor asynchronousProcessor;
    private /* final */ boolean invokeInterceptors;
    private /* final */ boolean requireSameOrigin = true;

    /**
     * Create a new, unconfigured processor. Callers must invoke {@link #configure(AtmosphereConfig)}
     * before this processor can handle WebSocket events.
     */
    public DefaultWebSocketProcessor() {
    }

    public WebSocketProcessor configure(AtmosphereConfig config) {
        this.framework = config.framework();
        this.webSocketProtocol = framework.getWebSocketProtocol();

        destroyable = Boolean.parseBoolean(framework.getAtmosphereConfig().getInitParameter(RECYCLE_ATMOSPHERE_REQUEST_RESPONSE));
        executeAsync = Boolean.parseBoolean(framework.getAtmosphereConfig().getInitParameter(WEBSOCKET_PROTOCOL_EXECUTION));
        allow1005StatusCode = Boolean.parseBoolean(framework.getAtmosphereConfig().getInitParameter(ALLOW_WEBSOCKET_STATUS_CODE_1005_AS_DISCONNECT));

        String s = framework.getAtmosphereConfig().getInitParameter(IN_MEMORY_STREAMING_BUFFER_SIZE);
        if (s != null) {
            byteBufferMaxSize = Integer.parseInt(s);
            charBufferMaxSize = byteBufferMaxSize;
        }

        if (executeAsync) {
            asyncExecutor = ExecutorsFactory.getAsyncOperationExecutor(config, "WebSocket");
        } else {
            asyncExecutor = VoidExecutorService.VOID;
        }

        scheduler = ExecutorsFactory.getScheduler(config);
        optimizeMapping();

        closingTime = Long.parseLong(config.getInitParameter(ApplicationConfig.CLOSED_ATMOSPHERE_THINK_TIME, "0"));
        invokeInterceptors = Boolean.parseBoolean(config.getInitParameter(INVOKE_ATMOSPHERE_INTERCEPTOR_ON_WEBSOCKET_MESSAGE, "true"));
        requireSameOrigin = Boolean.parseBoolean(config.getInitParameter(
                ApplicationConfig.WEBSOCKET_REQUIRE_SAME_ORIGIN, "true"));
        config.startupHook(framework -> {
            if (framework.getAsyncSupport() instanceof AsynchronousProcessor ap) {
                asynchronousProcessor = ap;
            } else {
                asynchronousProcessor = new AsynchronousProcessor(framework.getAtmosphereConfig()) {
                    @Override
                    public Action service(AtmosphereRequest req, AtmosphereResponse res) throws IOException, ServletException {
                        return framework.getAsyncSupport().service(req, res);
                    }
                };
            }
        });
        return this;
    }

    @Override
    public boolean handshake(HttpServletRequest request) {
        if (request != null) {
            logger.trace("Processing request {}", request);
            if (requireSameOrigin && !sameOrigin(request.getHeader("Origin"),
                    request.getHeader("Host"), request.isSecure())) {
                logger.warn("Refusing WebSocket handshake for {}: Origin '{}' does not match "
                        + "Host '{}' (cross-site WebSocket hijacking protection). Legitimate "
                        + "cross-origin deployments set {}=false explicitly.",
                        request.getRequestURI(), request.getHeader("Origin"),
                        request.getHeader("Host"),
                        ApplicationConfig.WEBSOCKET_REQUIRE_SAME_ORIGIN);
                return false;
            }
        }
        return true;
    }

    /**
     * RFC 6455 §10.2 origin check. A missing Origin header passes — only
     * browsers send it, and CSWSH is a browser-borne attack; non-browser
     * clients (native apps, server-to-server) must not be locked out by the
     * default-on policy. Anything present but unverifiable — the literal
     * {@code "null"} origin, a malformed value, a missing Host — fails
     * closed. Default ports are normalized so {@code https://example.com}
     * matches {@code example.com:443}.
     */
    static boolean sameOrigin(String origin, String host, boolean secure) {
        if (origin == null || origin.isBlank()) {
            return true;
        }
        if (host == null || host.isBlank()) {
            return false;
        }
        try {
            var originUri = java.net.URI.create(origin.trim());
            var originHost = originUri.getHost();
            if (originHost == null) {
                return false;
            }
            var scheme = originUri.getScheme();
            var originPort = originUri.getPort() != -1 ? originUri.getPort()
                    : "https".equalsIgnoreCase(scheme) || "wss".equalsIgnoreCase(scheme)
                            ? 443 : 80;
            String hostName;
            int hostPort;
            var h = host.trim();
            if (h.startsWith("[")) {
                // IPv6 literal, e.g. [::1]:8080 — URI.getHost() keeps brackets.
                var close = h.indexOf(']');
                if (close < 0) {
                    return false;
                }
                hostName = h.substring(0, close + 1);
                hostPort = close + 1 < h.length() && h.charAt(close + 1) == ':'
                        ? Integer.parseInt(h.substring(close + 2))
                        : secure ? 443 : 80;
            } else {
                var colon = h.lastIndexOf(':');
                if (colon > -1) {
                    hostName = h.substring(0, colon);
                    hostPort = Integer.parseInt(h.substring(colon + 1));
                } else {
                    hostName = h;
                    hostPort = secure ? 443 : 80;
                }
            }
            return originHost.equalsIgnoreCase(hostName) && originPort == hostPort;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public WebSocketProcessor registerWebSocketHandler(String path, WebSocketHandlerProxy webSockethandler) {
        handlers.put(path, webSockethandler.path(path));
        return this;
    }

    @Override
    public final void open(final WebSocket webSocket, final AtmosphereRequest request, final AtmosphereResponse response) throws IOException {

        if (framework.isDestroyed()) return;

        // Auto-register a default handler when none is configured
        if (framework.getAtmosphereConfig().handlers().isEmpty()) {
            frameworkLock.lock();
            try {
                if (handlers.isEmpty()) {
                    logger.warn("No AtmosphereHandler or WebSocketHandler installed. Adding a default one.");
                }
                framework.addAtmosphereHandler(ROOT_MASTER, REFLECTOR_ATMOSPHEREHANDLER);
            } finally {
                frameworkLock.unlock();
            }
        }

        request.headers(configureHeader(request)).setAttribute(WebSocket.WEBSOCKET_SUSPEND, true);

        AtmosphereResource r = framework.atmosphereFactory().create(framework.getAtmosphereConfig(),
                response,
                framework.getAsyncSupport());

        boolean cleanUpAfterDisconnect = false;
        try {
            request.setAttribute(INJECTED_ATMOSPHERE_RESOURCE, r);
            request.setAttribute(SUSPENDED_ATMOSPHERE_RESOURCE_UUID, r.uuid());

            if (Utils.firefoxWebSocketEnabled(request)) {
                request.setAttribute("firefox", "true");
            }

            ((AtmosphereResourceImpl) r).webSocket(webSocket);
            webSocket.resource(r);
            webSocketProtocol.onOpen(webSocket);
            WebSocketHandler proxy = null;
            if (!handlers.isEmpty()) {
                // The mapping below looks up the path's broadcaster before the dispatch can refuse the path.
                WebSocketHandlerProxy handler = InternalChannels.isRequestedBy(request)
                        ? null : mapper.map(request, handlers);
                if (handler == null) {
                    logger.debug("No WebSocketHandler maps request for {} with mapping {}", request.getRequestURI(), handlers);
                    throw new AtmosphereMappingException("No AtmosphereHandler maps request for " + request.getRequestURI());
                }
                proxy = postProcessMapping(webSocket, request, handler);
            }

            // The dispatch replaces it with the one that maps the path.
            var placeholder = r.getAtmosphereHandler();
            boolean served = dispatched(webSocket, request, response);
            boolean turnedAway = !served || response.getStatus() >= 400;
            if (served && proxy != null && response.getStatus() == 404 && r.getAtmosphereHandler() == placeholder) {
                // A WebSocketHandler registered here alone, at a path no AtmosphereHandler maps, is
                // served without one. No interceptor applies there, so nothing refused the connection,
                // and nothing checked that the uuid its client named is not another connection's.
                turnedAway = false;
                var named = framework.atmosphereFactory().findResource(r.uuid()).orElse(null);
                if (named != null && named != r) {
                    ((AtmosphereResourceImpl) r).renewUuid();
                }
            }

            if (turnedAway && webSocket.resource() instanceof AtmosphereResourceImpl refused && !refused.isSuspended()) {
                // Turned away (no handler maps the path, for one), though its socket may stay
                // open: it gives up the uuid its client named, which may be another connection's.
                refused.renewUuid();
                if (proxy != null) {
                    // It may not have reached the interceptors that authenticate it.
                    refused.close();
                }
            }

            // A connection the dispatch refused is closed: its handler never sees it, nor one
            // that is left open but may not be suspended.
            if (proxy != null && webSocket.resource() instanceof AtmosphereResourceImpl opened
                    && !opened.isCancelled() && !opened.disableSuspend()) {
                webSocket.webSocketHandler(proxy).resource().suspend(-1);
                proxy.onOpen(webSocket);
            }

            request.removeAttribute(INJECTED_ATMOSPHERE_RESOURCE);

            // Resource can be null if the client disconnect.
            if (webSocket.resource() != null) {
                final Action action = ((AtmosphereResourceImpl) webSocket.resource()).action();
                if (action.timeout() != -1 && !framework.getAsyncSupport().getContainerName().contains("Netty")) {
                    final var f = new AtomicReference<Future<?>>();
                    f.set(scheduler.scheduleAtFixedRate(() -> {
                        if (System.currentTimeMillis() - webSocket.lastWriteTimeStampInMilliseconds() > action.timeout()) {
                            asynchronousProcessor.endRequest(((AtmosphereResourceImpl) webSocket.resource()), false);
                            f.get().cancel(true);
                        }
                    }, action.timeout(), action.timeout(), TimeUnit.MILLISECONDS));
                }
            } else {
                logger.warn("AtmosphereResource was null");
                cleanUpAfterDisconnect = true;
            }
            notifyListener(webSocket, new WebSocketEventListener.WebSocketEvent<>("", CONNECT, webSocket));
        } catch (AtmosphereMappingException | IOException ex) {
            cleanUpAfterDisconnect = true;
            throw ex;
        } catch (Exception ex) {
            logger.trace("onOpen exception", ex);
            cleanUpAfterDisconnect = true;
        } finally {
            if (cleanUpAfterDisconnect) {
                logger.warn("Problem opening websocket for {}", r.uuid());
                unregister(r);
                if (!r.isSuspended()) {
                    // The listeners told of its end must not take it for another connection's.
                    ((AtmosphereResourceImpl) r).renewUuid();
                }

                ((AtmosphereResourceEventImpl) r.getAtmosphereResourceEvent()).setCancelled(true);
                ((AsynchronousProcessor) framework.getAsyncSupport()).completeLifecycle(r, true);
            }
            webSocket.shiftAttributes();
        }
    }

    protected WebSocketHandler postProcessMapping(WebSocket webSocket, AtmosphereRequest request, WebSocketHandlerProxy w) {
        WebSocketHandlerProxy p = null;
        String path = w.path();
        if (wildcardMapping()) {
            String pathInfo = null;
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

            handlersLock.lock();
            try {
                p = handlers.get(path);
                if (p == null) {
                    // AtmosphereHandlerService
                    WebSocketHandlerService a = w.proxied.getClass().getAnnotation(WebSocketHandlerService.class);
                    if (a != null) {
                        String targetPath = a.path();
                        if (targetPath.contains("{") && targetPath.contains("}")) {
                            try {
                                boolean singleton = w.proxied.getClass().getAnnotation(Singleton.class) != null;

                                if (!singleton) {
                                    w = new WebSocketHandlerProxy(a.broadcaster(),
                                            framework.newClassInstance(WebSocketHandler.class, w.proxied.getClass()));
                                }

                                registerWebSocketHandler(path, new WebSocketHandlerProxy(a.broadcaster(), w));
                                request.localAttributes().put(Named.class.getName(), path.substring(targetPath.indexOf("{")));

                                p = handlers.get(path);
                            } catch (Throwable e) {
                                logger.warn("Unable to create WebSocketHandler", e);
                            }
                        }
                    }
                }
            } finally {
                handlersLock.unlock();
            }
        }

        try {
            webSocket.resource().setBroadcaster(AnnotationUtil.broadcaster(framework, p != null ? p.broadcasterClazz : w.broadcasterClazz, path));
        } catch (Exception e) {
            logger.error("", e);
        }

        return p != null ? p : w;
    }

    private void dispatch(final WebSocket webSocket, List<AtmosphereRequest> list) {
        if (list == null) return;

        for (final AtmosphereRequest r : list) {
            if (r != null) {

                asyncExecutor.execute(() -> {
                    AtmosphereResponse w = new AtmosphereResponseImpl(webSocket, r, destroyable);
                    try {
                        dispatch(webSocket, r, w);
                    } finally {
                        r.destroy();
                        w.destroy();
                    }
                });
            }
        }
    }

    private WebSocketHandlerProxy webSocketHandlerForMessage(WebSocket webSocket) {
        AtmosphereResourceImpl impl = (AtmosphereResourceImpl) webSocket.resource();
        if (impl != null) {
            impl.getRequest(false).setAttribute(FrameworkConfig.WEBSOCKET_MESSAGE, "true");

            try {
                Utils.inject(impl);
            } catch (IllegalAccessException e) {
                logger.warn("", e);
            }

        }
        return (WebSocketHandlerProxy) webSocket.webSocketHandler();
    }


    private void invokeInterceptors(WebSocketHandlerProxy webSocketHandler,
                                    WebSocket webSocket, Object webSocketMessageAsBody) throws IOException {
        invokeInterceptors(webSocketHandler, webSocket, webSocketMessageAsBody, 0, 0);
    }

    private void invokeInterceptors(WebSocketHandlerProxy webSocketHandler,
                                    WebSocket webSocket, Object webSocketMessageAsBody, int offset, int length) throws IOException {

        AtmosphereResourceImpl resource = (AtmosphereResourceImpl) webSocket.resource();
        if (resource == null) {
            return;
        }

        AtmosphereRequest request = resource.getRequest(false);
        if (webSocketMessageAsBody instanceof String s) {
            request.body(s);
        } else if (webSocketMessageAsBody instanceof Reader r) {
            request.body(r);
        } else if (webSocketMessageAsBody instanceof InputStream is) {
            request.body(is);
        } else {
            request.body(new ByteArrayInputStream((byte[]) webSocketMessageAsBody, offset, length));
        }

        String path = webSocketHandler.proxied.getClass().isAnnotationPresent(WebSocketHandlerService.class) ?
                webSocketHandler.proxied.getClass().getAnnotation(WebSocketHandlerService.class).path() : "/";

        AtmosphereHandlerWrapper w = framework.getAtmosphereHandlers().get(framework.normalizePath(path));
        List<AtmosphereInterceptor> l;
        if (w == null) {
            l = framework.interceptors();
        } else {
            l = w.interceptors();
        }

        // Globally defined
        int tracing = 0;
        Action a = asynchronousProcessor.invokeInterceptors(l, resource, tracing);
        if (a.type() != Action.TYPE.CONTINUE && a.type() != Action.TYPE.SKIP_ATMOSPHEREHANDLER) {
            return;
        }

        try {

            //Unit test mock the request and will throw NPE.
            boolean skipAtmosphereHandler = request.getAttribute(SKIP_ATMOSPHEREHANDLER.name()) != null
                    ? (Boolean) request.getAttribute(SKIP_ATMOSPHEREHANDLER.name()) : Boolean.FALSE;
            if (!skipAtmosphereHandler) {
                try {
                    if (webSocketMessageAsBody instanceof String s) {
                        webSocketHandler.onTextMessage(webSocket, s);
                    } else if (webSocketMessageAsBody instanceof Reader r) {
                        ((WebSocketStreamingHandler) webSocketHandler.proxied()).onTextStream(webSocket, r);
                    } else if (webSocketMessageAsBody instanceof InputStream is) {
                        ((WebSocketStreamingHandler) webSocketHandler.proxied()).onBinaryStream(webSocket, is);
                    } else {
                        webSocketHandler.onByteMessage(webSocket, (byte[]) webSocketMessageAsBody, offset, length);
                    }
                } catch (IOException t) {
                    resource.onThrowable(t);
                    throw t;
                }
            }
            request.setAttribute(SKIP_ATMOSPHEREHANDLER.name(), Boolean.FALSE);
        } finally {
            asynchronousProcessor.postInterceptors(l, resource);
        }
    }

    @Override
    public void invokeWebSocketProtocol(final WebSocket webSocket, String webSocketMessage) {
        var callback = CallbackScope.current();
        try {
            invokeText(webSocket, webSocketMessage);
        } finally {
            CallbackScope.restore(callback);
        }
    }

    private void invokeText(final WebSocket webSocket, String webSocketMessage) {
        WebSocketHandlerProxy webSocketHandler = webSocketHandlerForMessage(webSocket);

        if (webSocketHandler == null) {
            if (!(webSocketProtocol instanceof WebSocketProtocolStream)) {
                List<AtmosphereRequest> list = webSocketProtocol.onMessage(webSocket, webSocketMessage);
                dispatch(webSocket, list);
            } else {
                logger.debug("The WebServer doesn't support streaming. Wrapping the message as stream.");
                invokeWebSocketProtocol(webSocket, new StringReader(webSocketMessage));
                return;
            }
        } else {
            if (!(webSocketHandler.proxied() instanceof WebSocketStreamingHandler)) {
                try {
                    if (invokeInterceptors) {
                        invokeInterceptors(webSocketHandler, webSocket, webSocketMessage);
                    } else {
                        webSocketHandler.onTextMessage(webSocket, webSocketMessage);
                    }
                } catch (Exception ex) {
                    handleException(ex, webSocket, webSocketHandler);
                }
            } else {
                logger.debug("The WebServer doesn't support streaming. Wrapping the message as stream.");
                invokeWebSocketProtocol(webSocket, new StringReader(webSocketMessage));
                return;
            }
        }
        notifyListener(webSocket, new WebSocketEventListener.WebSocketEvent<>(webSocketMessage, MESSAGE, webSocket));
    }

    @Override
    public void invokeWebSocketProtocol(WebSocket webSocket, byte[] data, int offset, int length) {
        var callback = CallbackScope.current();
        try {
            invokeBytes(webSocket, data, offset, length);
        } finally {
            CallbackScope.restore(callback);
        }
    }

    private void invokeBytes(WebSocket webSocket, byte[] data, int offset, int length) {
        WebSocketHandlerProxy webSocketHandler = webSocketHandlerForMessage(webSocket);

        if (webSocketHandler == null) {
            if (!(webSocketProtocol instanceof WebSocketProtocolStream)) {
                List<AtmosphereRequest> list = webSocketProtocol.onMessage(webSocket, data, offset, length);
                dispatch(webSocket, list);
            } else {
                logger.debug("The WebServer doesn't support streaming. Wrapping the message as stream.");
                invokeWebSocketProtocol(webSocket, new ByteArrayInputStream(data, offset, length));
                return;
            }
        } else {
            if (!(webSocketHandler.proxied() instanceof WebSocketStreamingHandler)) {
                try {
                    if (invokeInterceptors) {
                        invokeInterceptors(webSocketHandler, webSocket, data, offset, length);
                    } else {
                        webSocketHandler.onByteMessage(webSocket, data, offset, length);
                    }
                } catch (Exception ex) {
                    handleException(ex, webSocket, webSocketHandler);
                }
            } else {
                logger.debug("The WebServer doesn't support streaming. Wrapping the message as stream.");
                invokeWebSocketProtocol(webSocket, new ByteArrayInputStream(data, offset, length));
                return;
            }
        }
        notifyListener(webSocket, new WebSocketEventListener.WebSocketEvent<>(data, MESSAGE, webSocket));
    }

    @Override
    public void invokeWebSocketProtocol(WebSocket webSocket, InputStream stream) {
        var callback = CallbackScope.current();
        try {
            invokeStream(webSocket, stream);
        } finally {
            CallbackScope.restore(callback);
        }
    }

    private void invokeStream(WebSocket webSocket, InputStream stream) {
        WebSocketHandlerProxy webSocketHandler = webSocketHandlerForMessage(webSocket);

        try {
            if (webSocketHandler == null) {
                if (webSocketProtocol instanceof WebSocketProtocolStream wsps) {
                    List<AtmosphereRequest> list = wsps.onBinaryStream(webSocket, stream);
                    dispatch(webSocket, list);
                } else {
                    dispatchStream(webSocket, stream);
                    return;
                }
            } else {
                if (webSocketHandler.proxied() instanceof WebSocketStreamingHandler wsh) {
                    if (invokeInterceptors) {
                        invokeInterceptors(webSocketHandler, webSocket, stream);
                    } else {
                        wsh.onBinaryStream(webSocket, stream);
                    }
                } else {
                    dispatchStream(webSocket, stream);
                    return;
                }

            }
        } catch (Exception ex) {
            handleException(ex, webSocket, webSocketHandler);
        }

        notifyListener(webSocket, new WebSocketEventListener.WebSocketEvent<>(stream, MESSAGE, webSocket));
    }

    @Override
    public void invokeWebSocketProtocol(WebSocket webSocket, Reader reader) {
        var callback = CallbackScope.current();
        try {
            invokeReader(webSocket, reader);
        } finally {
            CallbackScope.restore(callback);
        }
    }

    private void invokeReader(WebSocket webSocket, Reader reader) {
        WebSocketHandlerProxy webSocketHandler = webSocketHandlerForMessage(webSocket);

        try {
            if (webSocketHandler == null) {
                if (webSocketProtocol instanceof WebSocketProtocolStream wsps) {
                    List<AtmosphereRequest> list = wsps.onTextStream(webSocket, reader);
                    dispatch(webSocket, list);
                } else {
                    dispatchReader(webSocket, reader);
                    return;
                }
            } else {
                if (webSocketHandler.proxied() instanceof WebSocketStreamingHandler wsh) {
                    if (invokeInterceptors) {
                        invokeInterceptors(webSocketHandler, webSocket, reader);
                    } else {
                        wsh.onTextStream(webSocket, reader);
                    }
                } else {
                    dispatchReader(webSocket, reader);
                    return;
                }
            }
        } catch (Exception ex) {
            handleException(ex, webSocket, webSocketHandler);
        }

        notifyListener(webSocket, new WebSocketEventListener.WebSocketEvent<>(reader, MESSAGE, webSocket));
    }

    private void handleException(Exception ex, WebSocket webSocket, WebSocketHandler webSocketHandler) {
        logger.error("", ex);
        AtmosphereResource r = webSocket.resource();
        if (r != null) {
            webSocketHandler.onError(webSocket, new WebSocketException(ex,
                    new AtmosphereResponseImpl.Builder()
                            .request(((AtmosphereResourceImpl) r).getRequest(false))
                            .status(500)
                            .statusMessage("Server Error").build()));
        }
    }

    /**
     * Dispatch to request/response to the {@link org.atmosphere.cpr.AsyncSupport} implementation as it was a normal HTTP request.
     *
     * @param request a {@link AtmosphereRequest}
     * @param r       a {@link AtmosphereResponse}
     */
    public final void dispatch(WebSocket webSocket, final AtmosphereRequest request, final AtmosphereResponse r) {
        dispatched(webSocket, request, r);
    }

    /** {@link #dispatch}, telling whether the request was served: {@code false} when that threw. */
    private boolean dispatched(WebSocket webSocket, AtmosphereRequest request, AtmosphereResponse r) {
        if (request == null) return true;

        try {
            framework.doCometSupport(request, r);
        } catch (Throwable e) {
            logger.warn("Failed invoking AtmosphereFramework.doCometSupport()", e);
            webSocketProtocol.onError(webSocket, new WebSocketException(e,
                    new AtmosphereResponseImpl.Builder()
                            .request(request)
                            .status(500)
                            .statusMessage("Server Error").build()));
            return false;
        }

        if (r.getStatus() >= 400) {
            webSocketProtocol.onError(webSocket, new WebSocketException("Status code higher or equal than 400", r));
        }
        return true;
    }

    @Override
    public void close(final WebSocket webSocket, int closeCode) {
        WebSocketHandler webSocketHandler = webSocket.webSocketHandler();
        // A message might be in the process of being processed and the websocket gets closed. In that corner
        // case the webSocket.resource will be set to false and that might cause NPE in some WebSocketProcol implementation
        // We could potentially synchronize on webSocket but since it is a rare case, it is better to not synchronize.
        // synchronized (webSocket) {

        final AtmosphereResourceImpl resource = (AtmosphereResourceImpl) webSocket.resource();

        if (resource == null) {
            logger.trace("Already closed {}", webSocket);
        } else {
            final boolean allowedToClose = allowedCloseCode(closeCode);

            final AtmosphereRequest r = resource.getRequest(false);
            final AtmosphereResponse s = resource.getResponse(false);
            boolean ff = r.getAttribute("firefox") != null;
            boolean completeLifecycle = true;
            try {
                webSocketProtocol.onClose(webSocket);

                if (webSocketHandler != null) {
                    webSocketHandler.onClose(webSocket);
                }

                logger.trace("About to close AtmosphereResource for {} with code {}", resource, closeCode);
                if (!resource.getAtmosphereResourceEvent().isClosedByClient() && !resource.getAtmosphereResourceEvent().isClosedByApplication() && !resource.isCancelled()) {
                    // See https://github.com/Atmosphere/atmosphere/issues/1590
                    // Better to call onDisconnect that onResume.
                    if (allowedToClose) {
                        // The delay lets a client that reconnects at once keep its resource. A close
                        // the server started (an idle eviction marks the event cancelled) has no
                        // client coming back.
                        boolean serverInitiated = resource.getAtmosphereResourceEvent().isCancelled();
                        if ((ff || closingTime > 0) && !serverInitiated) {
                            completeLifecycle = false;
                            logger.debug("Delaying closing operation for firefox and resource {}", resource.uuid());
                            ExecutorsFactory.getScheduler(framework.getAtmosphereConfig()).schedule(() -> {
                                // A client that reconnected may have ended this connection already.
                                // Only this one is closed: the resource registered under its uuid
                                // by now may be another connection's.
                                if (!resource.isCancelled()) {
                                    executeClose(webSocket, closeCode);
                                    finish(webSocket, resource, r, s, false);
                                }
                                return null;
                            }, ff ? (closingTime == 0 ? 1000 : closingTime) : closingTime, TimeUnit.MILLISECONDS);
                            resource.getAndSetPendingClose();
                        } else {
                            executeClose(webSocket, closeCode);
                        }
                    } else {
                        logger.debug("Timeout {}", resource.uuid());
                        asynchronousProcessor.endRequest(resource, false);
                    }
                } else {
                    logger.trace("Unable to properly complete {}", resource.uuid());
                    completeLifecycle = false;
                }
            } finally {
                if (completeLifecycle) {
                    finish(webSocket, resource, r, s, !allowedToClose);
                }
            }
        }
    }

    // Highly bogus based on which I/O layer we are using.
    private boolean allowedCloseCode(int closeCode) {
        // https://github.com/Atmosphere/atmosphere/issues/2431
        int allowedCode = allow1005StatusCode ? 1004 : 1005;
        return closeCode <= 1001 || closeCode > allowedCode;
    }

    /**
     * {@link org.atmosphere.cpr.AtmosphereResourceFactory#remove(String)}, by identity: another
     * connection may be registered under the uuid of the one that ends.
     */
    private void unregister(AtmosphereResource resource) {
        var removed = new AtomicBoolean();
        framework.atmosphereFactory().resources().computeIfPresent(resource.uuid(), (uuid, registered) -> {
            removed.set(registered == resource);
            return registered == resource ? null : registered;
        });
        if (removed.get()) {
            resource.removeFromAllBroadcasters();
        }
    }

    private void finish(WebSocket webSocket, AtmosphereResource resource, AtmosphereRequest r, AtmosphereResponse s, boolean closeWebSocket) {
        // Don't take any risk in case something goes wrong and remove the associated resource.
        unregister(resource);
        if (webSocket != null) {
            try {
                r.setAttribute(WebSocket.CLEAN_CLOSE, Boolean.TRUE);
                webSocket.resource(null);

                if (closeWebSocket) webSocket.close(s);
            } catch (IOException e) {
                logger.trace("", e);
            }
        }

        if (r != null) {
            r.destroy(true);
        }

        if (s != null) {
            s.destroy(true);
        }
    }

    /**
     * Perform the actual close of the given WebSocket by ending the associated
     * {@link AtmosphereResource} request and notifying {@link WebSocketEventListener}s.
     * This method is separated from {@link #close(WebSocket, int)} to allow deferred
     * invocation (e.g. Firefox delayed-close workaround).
     *
     * @param webSocket the WebSocket being closed
     * @param closeCode the WebSocket close status code
     */
    public void executeClose(WebSocket webSocket, int closeCode) {
        AtmosphereResource r = webSocket.resource();

        boolean isClosedByClient = r == null || r.getAtmosphereResourceEvent().isClosedByClient();
        try {
            if (r != null) {
                var event = ((AtmosphereResourceImpl) r).getAtmosphereResourceEvent();
                event.webSocketCloseCode(closeCode);
                // A WebSocket client sends no close message: the close code is what tells a
                // user who left from a dropped connection, which stays cancelled. A close the
                // server started reports 1000/1001 too: its initiator marks the event cancelled
                // first (an idle eviction), or the framework is shutting down.
                if (clientLeft(closeCode) && !event.isCancelled() && !framework.isDestroyed()) {
                    event.isClosedByClient(true);
                }
                asynchronousProcessor.endRequest((AtmosphereResourceImpl) r, true);
            }
        } finally {
            if (!isClosedByClient) {
                notifyListener(webSocket, new WebSocketEventListener.WebSocketEvent<>(closeCode, CLOSE, webSocket));
            }
        }
    }

    /**
     * @return true for a normal (1000) or going-away (1001) close: the client closed the connection
     */
    private static boolean clientLeft(int closeCode) {
        return closeCode == 1000 || closeCode == 1001;
    }

    @Override
    public void destroy() {
        boolean shared = framework.isShareExecutorServices();
        if (asyncExecutor != null && !shared) {
            asyncExecutor.shutdown();
        }

        if (scheduler != null && !shared) {
            scheduler.shutdown();
        }
    }

    @Override
    public void notifyListener(WebSocket webSocket, WebSocketEventListener.WebSocketEvent<?> event) {
        AtmosphereResource resource = webSocket.resource();
        if (resource == null) return;

        AtmosphereResourceImpl r = (AtmosphereResourceImpl) resource;
        for (AtmosphereResourceEventListener l : r.atmosphereResourceEventListener()) {
            if (l instanceof WebSocketEventListener wsel) {
                try {
                    switch (event.type()) {
                        case CONNECT -> wsel.onConnect(event);
                        case DISCONNECT -> {
                            wsel.onDisconnect(event);
                            onDisconnect(event, l);
                        }
                        case CONTROL -> wsel.onControl(event);
                        case MESSAGE -> wsel.onMessage(event);
                        case HANDSHAKE -> wsel.onHandshake(event);
                        case CLOSE -> {
                            boolean isClosedByClient = r.getAtmosphereResourceEvent().isClosedByClient();
                            l.onDisconnect(new AtmosphereResourceEventImpl(r, !isClosedByClient, false, isClosedByClient, null));
                            onDisconnect(event, l);
                            wsel.onClose(event);
                        }
                        default -> {}
                    }
                } catch (Throwable t) {
                    logger.debug("Listener error", t);
                    try {
                        l.onThrowable(new AtmosphereResourceEventImpl(r, false, false, t));
                    } catch (Throwable t2) {
                        logger.warn("Listener error", t2);
                    }
                }
            } else {
                if (event.type() == CLOSE) {
                    boolean isClosedByClient = r.getAtmosphereResourceEvent().isClosedByClient();
                    l.onDisconnect(new AtmosphereResourceEventImpl(r, !isClosedByClient, false, isClosedByClient, null));
                }
            }
        }
    }

    private void onDisconnect(WebSocketEvent<?> event, AtmosphereResourceEventListener l) {
        if (event.webSocket() != null && event.webSocket().resource() != null) {
            framework.notifyDestroyed(event.webSocket().resource().uuid());
        }
        ((WebSocketEventListener) l).onDisconnect(event);
    }

    /**
     * Build a header map from the given request's parameters and inject the
     * {@link HeaderConfig#X_ATMOSPHERE_TRANSPORT} header set to
     * {@link HeaderConfig#WEBSOCKET_TRANSPORT}. The resulting map is typically
     * applied to the request via {@link AtmosphereRequest#headers(Map)}.
     *
     * @param request the incoming atmosphere request whose parameters are copied as headers
     * @return a mutable map of header name/value pairs
     */
    public static Map<String, String> configureHeader(AtmosphereRequest request) {
        var headers = new HashMap<String, String>();

        Enumeration<String> e = request.getParameterNames();
        String s;
        while (e.hasMoreElements()) {
            s = e.nextElement();
            // A WebSocket's request is an upgrade, whatever its query string says.
            if (!"connection".equalsIgnoreCase(s) && !"upgrade".equalsIgnoreCase(s)) {
                headers.put(s, request.getParameter(s));
            }
        }

        headers.put(HeaderConfig.X_ATMOSPHERE_TRANSPORT, HeaderConfig.WEBSOCKET_TRANSPORT);
        return headers;
    }

    protected void dispatchStream(WebSocket webSocket, InputStream is) throws IOException {
        int read = 0;
        ByteBuffer bb = webSocket.bb;
        try {
            while (read > -1) {
                ((Buffer)bb).position(bb.position() + read);
                if (bb.remaining() == 0) {
                    bb = resizeByteBuffer(webSocket);
                }
                read = is.read(bb.array(), bb.position(), bb.remaining());
            }
            ((Buffer)bb).flip();

            invokeWebSocketProtocol(webSocket, bb.array(), 0, bb.limit());
        } finally {
            ((Buffer)bb).clear();
        }
    }

    protected void dispatchReader(WebSocket webSocket, Reader r) throws IOException {
        int read = 0;
        CharBuffer cb = webSocket.cb;
        try {
            while (read > -1) {
                ((Buffer)cb).position(cb.position() + read);
                if (cb.remaining() == 0) {
                    cb = resizeCharBuffer(webSocket);
                }
                read = r.read(cb.array(), cb.position(), cb.remaining());
            }
            ((Buffer)cb).flip();
            invokeWebSocketProtocol(webSocket, cb.toString());
        } finally {
            ((Buffer)cb).clear();
        }
    }

    private ByteBuffer resizeByteBuffer(WebSocket webSocket) throws IOException {
        int maxSize = byteBufferMaxSize;
        ByteBuffer bb = webSocket.bb;
        if (bb.limit() >= maxSize) {
            throw new IOException("Message Buffer too small. Use " + StreamingHttpProtocol.class.getName() + " when streaming over websocket.");
        }

        long newSize = bb.limit() * 2L;
        if (newSize > maxSize) {
            newSize = maxSize;
        }

        // Cast is safe. newSize < maxSize and maxSize is an int
        ByteBuffer newBuffer = ByteBuffer.allocate((int) newSize);
        bb.rewind();
        newBuffer.put(bb);
        webSocket.bb = newBuffer;
        return newBuffer;
    }

    private CharBuffer resizeCharBuffer(WebSocket webSocket) throws IOException {
        int maxSize = charBufferMaxSize;
        CharBuffer cb = webSocket.cb;
        if (cb.limit() >= maxSize) {
            throw new IOException("Message Buffer too small. Use " + StreamingHttpProtocol.class.getName() + " when streaming over websocket.");
        }

        long newSize = cb.limit() * 2L;
        if (newSize > maxSize) {
            newSize = maxSize;
        }

        // Cast is safe. newSize < maxSize and maxSize is an int
        CharBuffer newBuffer = CharBuffer.allocate((int) newSize);
        ((Buffer)cb).rewind();
        newBuffer.put(cb);
        webSocket.cb = newBuffer;
        return newBuffer;
    }

    protected void optimizeMapping() {
        for (String w : framework.getAtmosphereConfig().handlers().keySet()) {
            if (w.contains("{") && w.contains("}")) {
                wildcardMapping = true;
                break;
            }
        }
    }

    /**
     * Return whether wildcard URI-template mapping (paths containing {@code {param}}) is enabled.
     *
     * @return {@code true} if at least one registered handler path contains URI-template variables
     */
    public boolean wildcardMapping() {
        return wildcardMapping;
    }

    /**
     * Enable or disable wildcard URI-template mapping.
     *
     * @param wildcardMapping {@code true} to enable wildcard mapping
     * @return this processor for method chaining
     */
    public DefaultWebSocketProcessor wildcardMapping(boolean wildcardMapping) {
        this.wildcardMapping = wildcardMapping;
        return this;
    }

    /**
     * Return the registered {@link WebSocketHandlerProxy} instances keyed by their mapped path.
     *
     * @return an unmodifiable view is not guaranteed; callers should treat the returned map as read-only
     */
    public Map<String, WebSocketHandlerProxy> handlers() {
        return handlers;
    }

    /**
     * Return whether WebSocket protocol messages are dispatched asynchronously
     * via the async executor. Controlled by the
     * {@link ApplicationConfig#WEBSOCKET_PROTOCOL_EXECUTION} init parameter.
     *
     * @return {@code true} if async dispatch is enabled
     */
    public boolean executeAsync() {
        return executeAsync;
    }

    /**
     * Return whether the processor recycles {@link AtmosphereRequest} and
     * {@link AtmosphereResponse} instances after use. Controlled by the
     * {@link ApplicationConfig#RECYCLE_ATMOSPHERE_REQUEST_RESPONSE} init parameter.
     *
     * @return {@code true} if request/response recycling is enabled
     */
    public boolean destroyable() {
        return destroyable;
    }

    /**
     * Return the maximum size in bytes for the internal {@link java.nio.ByteBuffer}
     * used when buffering binary WebSocket streams. Defaults to 2 MB.
     *
     * @return the byte buffer max size
     */
    public int byteBufferMaxSize() {
        return byteBufferMaxSize;
    }

    /**
     * Set the maximum size in bytes for the internal {@link java.nio.ByteBuffer}
     * used when buffering binary WebSocket streams.
     *
     * @param byteBufferMaxSize the new max size in bytes
     * @return this processor for method chaining
     */
    public DefaultWebSocketProcessor byteBufferMaxSize(int byteBufferMaxSize) {
        this.byteBufferMaxSize = byteBufferMaxSize;
        return this;
    }

    /**
     * Return the maximum size in characters for the internal {@link java.nio.CharBuffer}
     * used when buffering text WebSocket streams. Defaults to 2 MB.
     *
     * @return the char buffer max size
     */
    public int charBufferMaxSize() {
        return charBufferMaxSize;
    }

    /**
     * Set the maximum size in characters for the internal {@link java.nio.CharBuffer}
     * used when buffering text WebSocket streams.
     *
     * @param charBufferMaxSize the new max size in characters
     * @return this processor for method chaining
     */
    public DefaultWebSocketProcessor charBufferMaxSize(int charBufferMaxSize) {
        this.charBufferMaxSize = charBufferMaxSize;
        return this;
    }

    /**
     * Return the delay in milliseconds before a WebSocket close is finalized.
     * A non-zero value enables delayed-close behavior, used as a workaround for
     * Firefox reconnection issues. Controlled by the
     * {@link ApplicationConfig#CLOSED_ATMOSPHERE_THINK_TIME} init parameter.
     *
     * @return the closing delay in milliseconds, or 0 for immediate close
     */
    public long closingTime() {
        return closingTime;
    }

    /**
     * Return the {@link EndpointMapper} used to resolve incoming WebSocket requests
     * to their registered {@link WebSocketHandlerProxy}.
     *
     * @return the endpoint mapper
     */
    public EndpointMapper<WebSocketHandlerProxy> mapper() {
        return mapper;
    }

    /**
     * Return whether {@link AtmosphereInterceptor}s are invoked for incoming WebSocket
     * messages. Controlled by the
     * {@link ApplicationConfig#INVOKE_ATMOSPHERE_INTERCEPTOR_ON_WEBSOCKET_MESSAGE} init parameter.
     * Defaults to {@code true}.
     *
     * @return {@code true} if interceptors are invoked on each WebSocket message
     */
    public boolean invokeInterceptors() {
        return invokeInterceptors;
    }

    @Override
    public void onPong(WebSocket webSocket, byte[] payload, int offset, int length) {
        var callback = CallbackScope.current();
        try {
            WebSocketHandlerProxy webSocketHandler = webSocketHandlerForMessage(webSocket);

            if (webSocketHandler != null &&
                    webSocketHandler.proxied() instanceof WebSocketPingPongListener pingPong) {
                pingPong.onPong(webSocket, payload, offset, length);
            }
        } finally {
            CallbackScope.restore(callback);
        }
    }

    @Override
    public void onPing(WebSocket webSocket, byte[] payload, int offset, int length) {
        var callback = CallbackScope.current();
        try {
            WebSocketHandlerProxy webSocketHandler = webSocketHandlerForMessage(webSocket);

            if (webSocketHandler != null &&
                    webSocketHandler.proxied() instanceof WebSocketPingPongListener pingPong) {
                pingPong.onPing(webSocket, payload, offset, length);
            }
        } finally {
            CallbackScope.restore(callback);
        }
    }
}
