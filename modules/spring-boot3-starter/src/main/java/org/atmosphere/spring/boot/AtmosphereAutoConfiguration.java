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
package org.atmosphere.spring.boot;

import java.lang.annotation.Annotation;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletException;

import org.atmosphere.config.AtmosphereAnnotation;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereAnnotations;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereServlet;
import org.atmosphere.cpr.DefaultAnnotationProcessor;
import org.atmosphere.room.RoomManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.core.env.Environment;
import org.springframework.core.type.filter.AnnotationTypeFilter;

/**
 * Spring Boot auto-configuration for the Atmosphere framework. Scans for annotated handler
 * classes, registers the {@link org.atmosphere.cpr.AtmosphereServlet}, configures the
 * {@link org.atmosphere.cpr.AtmosphereObjectFactory}, and sets up JSR 356 WebSocket endpoints.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(AtmosphereServlet.class)
@ConditionalOnProperty(name = "atmosphere.enabled", matchIfMissing = true)
@EnableConfigurationProperties(AtmosphereProperties.class)
@ImportRuntimeHints(AtmosphereRuntimeHints.class)
public class AtmosphereAutoConfiguration implements EnvironmentAware {

    private static final Logger logger = LoggerFactory.getLogger(AtmosphereAutoConfiguration.class);

    static final String WEB_TRANSPORT_ENABLED_PROPERTY = "atmosphere.web-transport.enabled";

    // Source of truth: AtmosphereAnnotations.coreAnnotations()
    private static final List<Class<? extends Annotation>> ATMOSPHERE_ANNOTATIONS =
            AtmosphereAnnotations.coreAnnotations();

    /**
     * This starter has no WebTransport (HTTP/3) server, and
     * {@link AtmosphereProperties} declares no {@code web-transport} group, so
     * Spring would drop {@code atmosphere.web-transport.*} without a word. An
     * application that enables it, such as one shared with the Spring Boot 4
     * starter, is told that its clients connect without it.
     */
    @Override
    public void setEnvironment(Environment environment) {
        var enabled = environment.getProperty(WEB_TRANSPORT_ENABLED_PROPERTY);
        if (enabled != null && "true".equalsIgnoreCase(enabled.trim())) {
            logger.warn("{}=true is ignored: the Spring Boot 3 starter has no WebTransport (HTTP/3)"
                    + " server, so clients connect over WebSocket or long-polling."
                    + " WebTransport is served by atmosphere-spring-boot-starter on Spring Boot 4.",
                    WEB_TRANSPORT_ENABLED_PROPERTY);
        }
    }

    @Bean
    @ConditionalOnMissingBean
    public SpringAtmosphereObjectFactory springAtmosphereObjectFactory(ApplicationContext applicationContext) {
        return new SpringAtmosphereObjectFactory(applicationContext);
    }

    @Bean
    @ConditionalOnMissingBean
    public AtmosphereServlet atmosphereServlet(SpringAtmosphereObjectFactory objectFactory,
                                               AtmosphereProperties properties) {
        // Pre-scan for Atmosphere annotations using Spring's classpath scanner.
        // Spring Boot's embedded containers do not process @HandlesTypes from
        // ServletContainerInitializer, so Atmosphere's built-in annotation scanning
        // receives no classes. We bridge this gap by scanning here and injecting
        // the results into the servlet context right before framework.init() reads them.
        Map<Class<? extends Annotation>, Set<Class<?>>> annotationMap = scanAnnotations(properties);

        var servlet = new AnnotationAwareAtmosphereServlet(annotationMap);
        servlet.framework().objectFactory(objectFactory);
        return servlet;
    }

    @Bean
    @ConditionalOnMissingBean
    public AtmosphereFramework atmosphereFramework(AtmosphereServlet servlet) {
        return servlet.framework();
    }

    @Bean
    @ConditionalOnMissingBean
    public RoomManager roomManager(AtmosphereFramework framework) {
        return RoomManager.getOrCreate(framework);
    }

    @Bean
    @ConditionalOnMissingBean
    public AtmosphereLifecycle atmosphereLifecycle(AtmosphereFramework framework,
                                                   ApplicationContext applicationContext) {
        return new AtmosphereLifecycle(framework, applicationContext);
    }

    /**
     * Serves the registered A2A agent cards at {@code /.well-known/agent-card.json},
     * the well-known path of A2A v1.0.0 (specification section 8.2), and at the
     * pre-1.0 {@code /.well-known/agent.json} for existing clients.
     */
    @Bean
    @ConditionalOnMissingBean(name = "atmosphereWellKnownFilter")
    org.springframework.boot.web.servlet.FilterRegistrationBean<jakarta.servlet.Filter> atmosphereWellKnownFilter(
            AtmosphereFramework framework) {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<jakarta.servlet.Filter>(
                new WellKnownAgentFilter(framework));
        registration.addUrlPatterns("/.well-known/agent-card.json", "/.well-known/agent.json");
        registration.setOrder(-1);
        return registration;
    }

    /**
     * Serves the built-in AI console static assets from
     * {@code META-INF/resources/atmosphere/console/} before the Atmosphere
     * servlet (mapped to {@code /atmosphere/*}), or Spring's static resource
     * handler when {@code atmosphere.servlet-path} moves it, can answer for
     * them. Registered in the base auto-configuration, as on Spring Boot 4: the
     * console ships in this jar with or without {@code atmosphere-ai}.
     */
    @Bean
    @ConditionalOnMissingBean(name = "atmosphereConsoleFilter")
    org.springframework.boot.web.servlet.FilterRegistrationBean<jakarta.servlet.Filter> atmosphereConsoleFilter(
            AtmosphereProperties properties) {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<jakarta.servlet.Filter>(
                new ConsoleResourceFilter(properties.getMcpSandboxOrigin()));
        registration.addUrlPatterns("/atmosphere/console/*");
        registration.setOrder(0);
        return registration;
    }

    /**
     * Serves built-in console static assets from {@code META-INF/resources/atmosphere/console/}
     * before the Atmosphere servlet (mapped to {@code /atmosphere/*}) can intercept them.
     */
    static class ConsoleResourceFilter implements jakarta.servlet.Filter {

        private static final String CONSOLE_PREFIX = "/atmosphere/console";
        private static final String RESOURCE_BASE = "META-INF/resources/atmosphere/console/";

        // Configured MCP Apps sandbox origin (atmosphere.mcp-sandbox-origin),
        // or "" when unset. Threaded into the console HTML's frame-src below.
        private final String configuredSandboxOrigin;

        ConsoleResourceFilter(String configuredSandboxOrigin) {
            this.configuredSandboxOrigin = configuredSandboxOrigin == null
                    ? "" : configuredSandboxOrigin.trim();
        }

        /**
         * Whether {@code name} is the plain name of a bundle file: segments
         * separated by one {@code /}, none of them empty, {@code .} or
         * {@code ..}, and no {@code ;}, {@code %} or backslash anywhere.
         */
        static boolean isBundleResourceName(String name) {
            if (name == null || name.isEmpty() || name.indexOf(';') >= 0
                    || name.indexOf('%') >= 0 || name.indexOf('\\') >= 0) {
                return false;
            }
            for (var segment : name.split("/", -1)) {
                if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public void doFilter(jakarta.servlet.ServletRequest request,
                             jakarta.servlet.ServletResponse response,
                             jakarta.servlet.FilterChain chain)
                throws java.io.IOException, jakarta.servlet.ServletException {
            var httpReq = (jakarta.servlet.http.HttpServletRequest) request;
            var httpRes = (jakarta.servlet.http.HttpServletResponse) response;
            var path = httpReq.getRequestURI();
            var contextPath = httpReq.getContextPath();
            if (contextPath != null && path.startsWith(contextPath)) {
                path = path.substring(contextPath.length());
            }

            // The container matches this filter's mapping on the decoded path,
            // so a request that is here without the prefix spells it another
            // way ("/atmosphere/%63onsole/", "//atmosphere/console/").
            if (!path.startsWith(CONSOLE_PREFIX)) {
                httpRes.sendError(jakarta.servlet.http.HttpServletResponse.SC_NOT_FOUND);
                return;
            }

            var relativePath = path.substring(CONSOLE_PREFIX.length());
            if (relativePath.isEmpty() || relativePath.equals("/")) {
                relativePath = "/index.html";
            }

            if (relativePath.contains("..")) {
                httpRes.sendError(jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST);
                return;
            }

            var resourceName = relativePath.startsWith("/") ? relativePath.substring(1) : relativePath;
            // Only the name a bundle file has is looked up. Another spelling of
            // it ("//index.html", "./index.html", "index.html/", "index.html;x")
            // can resolve to the same file on a directory classpath, where the
            // headers below, keyed on the name, would not be set for it. Nor is
            // it passed on: with the Atmosphere servlet mapped elsewhere
            // (atmosphere.servlet-path), Spring's static resource handler is
            // next, and it decodes the path and serves the raw shell.
            if (!isBundleResourceName(resourceName)) {
                httpRes.sendError(jakarta.servlet.http.HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            var resourcePath = RESOURCE_BASE + resourceName;

            java.io.InputStream resource = Thread.currentThread().getContextClassLoader()
                    .getResourceAsStream(resourcePath);
            if (resource != null) {
                try (resource) {
                    var contentType = guessContentType(resourceName);
                    httpRes.setContentType(contentType);
                    // Baseline hardening on every console resource: block MIME
                    // sniffing and suppress referrer leakage. Safe on the
                    // cross-origin-framed sandbox.html and on static assets.
                    httpRes.setHeader("X-Content-Type-Options", "nosniff");
                    httpRes.setHeader("Referrer-Policy", "no-referrer");
                    // The console SPA shell (index.html) carries no static <meta>
                    // CSP: the MCP Apps sandbox frames a DISTINCT sibling origin
                    // (localhost<->127.0.0.1, or atmosphere.mcp-sandbox-origin) for
                    // isolation, and that origin is only known at request time. A
                    // meta CSP can't express it, and CSP combines by intersection so
                    // a runtime header can't loosen a restrictive meta. So the full
                    // policy is emitted here, with frame-src widened to the resolvable
                    // sandbox origins.
                    //
                    // NOT applied to sandbox.html: the sandbox proxy runs an inline
                    // bootstrap <script> and builds its OWN inner-app CSP; its
                    // isolation is the sandboxed opaque origin, so a script-src 'self'
                    // header would break the proxy bridge.
                    //
                    // Decided by what is served, not by the name asked for: on a
                    // file system that ignores case, "Index.html" is the shell too.
                    // Every HTML response is hardened but the sandbox proxy's.
                    if (contentType.startsWith("text/html") && !resourceName.equals("sandbox.html")) {
                        // Per-request nonce -> nonce-based strict CSP (no
                        // 'unsafe-inline'). The Vite build stamps a placeholder on
                        // the meta/script/link tags; we mint a fresh 128-bit value
                        // per response, substitute it into the served HTML, and
                        // match it in the CSP header. index.html is served no-store
                        // so a nonce is never reused; the hashed assets carry no
                        // nonce and stay cacheable.
                        var nonce = freshNonce();
                        var html = new String(resource.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                                .replace(NONCE_PLACEHOLDER, nonce);
                        httpRes.setHeader("Content-Security-Policy",
                                buildConsoleCsp(httpReq.getScheme(),
                                        httpReq.getHeader("Host"), configuredSandboxOrigin, nonce));
                        // Anti-clickjacking: the console is always the top frame (it
                        // frames the sandbox; nothing frames it). frame-ancestors
                        // 'none' in the CSP is the modern control; X-Frame-Options
                        // DENY covers legacy browsers. Deliberately NOT set on
                        // sandbox.html, which the MCP Apps proxy frames from a
                        // distinct sibling origin (localhost<->127.0.0.1).
                        httpRes.setHeader("X-Frame-Options", "DENY");
                        httpRes.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
                        httpRes.getOutputStream().write(html.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    } else {
                        resource.transferTo(httpRes.getOutputStream());
                    }
                }
                return;
            }

            chain.doFilter(request, response);
        }

        /** The literal nonce sentinel the Vite build stamps onto meta/script/link tags. */
        static final String NONCE_PLACEHOLDER = "__ATMO_CSP_NONCE__";
        private static final java.security.SecureRandom NONCE_RNG = new java.security.SecureRandom();

        /** A fresh, base64-encoded 128-bit CSP nonce for a single response. */
        static String freshNonce() {
            var b = new byte[16];
            NONCE_RNG.nextBytes(b);
            return java.util.Base64.getEncoder().encodeToString(b);
        }

        /**
         * The console's nonce-based strict Content-Security-Policy. {@code script-src}
         * and {@code style-src} carry the per-request {@code nonce}; {@code script-src}
         * adds {@code 'strict-dynamic'} so the nonced Vite entry propagates trust to its
         * hashed ES-module chunks (no {@code 'self'}, no {@code 'unsafe-inline'}).
         * {@code frame-src} lists the resolvable MCP Apps sandbox origins: {@code 'self'},
         * the dev loopback sibling ({@code localhost}<->{@code 127.0.0.1}, same
         * port/scheme), and the configured origin when set and not the current origin.
         * Unlike the Spring Boot 4 starter's, {@code connect-src} names no WebTransport
         * origin: this starter has no WebTransport server.
         * Package-visible for unit testing.
         */
        static String buildConsoleCsp(String scheme, String host, String configuredOrigin, String nonce) {
            var frameSrc = new StringBuilder("'self'");
            var sibling = siblingOrigin(scheme, host);
            if (sibling != null) {
                frameSrc.append(' ').append(sibling);
            }
            if (configuredOrigin != null && !configuredOrigin.isBlank()) {
                var trimmed = configuredOrigin.trim();
                var current = host != null && !host.isBlank() ? scheme + "://" + host : null;
                if (!trimmed.equals(current)) {
                    frameSrc.append(' ').append(trimmed);
                }
            }
            return "default-src 'self'; "
                    + "script-src 'nonce-" + nonce + "' 'strict-dynamic'; "
                    + "style-src 'self' 'nonce-" + nonce + "'; "
                    + "img-src 'self' data:; font-src 'self' data:; "
                    + "connect-src 'self' ws: wss:; "
                    + "frame-src " + frameSrc + "; object-src 'none'; "
                    + "base-uri 'none'; frame-ancestors 'none'; form-action 'self'";
        }

        /**
         * The loopback sibling origin: when the page is served from
         * {@code localhost} the sandbox is framed from {@code 127.0.0.1} (and
         * vice versa), same scheme and port. Returns {@code null} when the host
         * is neither loopback alias (no dev sibling to allow).
         */
        static String siblingOrigin(String scheme, String host) {
            if (host == null || host.isBlank() || scheme == null || scheme.isBlank()) {
                return null;
            }
            var colon = host.indexOf(':');
            var name = colon >= 0 ? host.substring(0, colon) : host;
            var port = colon >= 0 ? host.substring(colon) : "";
            String siblingName;
            if (name.equals("localhost")) {
                siblingName = "127.0.0.1";
            } else if (name.equals("127.0.0.1")) {
                siblingName = "localhost";
            } else {
                return null;
            }
            return scheme + "://" + siblingName + port;
        }

        private String guessContentType(String path) {
            if (path.endsWith(".html")) return "text/html; charset=utf-8";
            if (path.endsWith(".js")) return "application/javascript; charset=utf-8";
            if (path.endsWith(".css")) return "text/css; charset=utf-8";
            if (path.endsWith(".svg")) return "image/svg+xml";
            if (path.endsWith(".png")) return "image/png";
            if (path.endsWith(".ico")) return "image/x-icon";
            return "application/octet-stream";
        }
    }

    private Map<Class<? extends Annotation>, Set<Class<?>>> scanAnnotations(
            AtmosphereProperties properties) {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        for (Class<? extends Annotation> annotation : ATMOSPHERE_ANNOTATIONS) {
            scanner.addIncludeFilter(new AnnotationTypeFilter(annotation));
        }

        Set<Class<?>> classes = new HashSet<>();

        // Scan Atmosphere's annotation processor packages.
        // The core processors live in org.atmosphere.annotation; extension modules
        // (e.g. atmosphere-ai) place their processors in org.atmosphere.ai.processor etc.
        // Scanning the root org.atmosphere package ensures all framework-provided
        // @AtmosphereAnnotation processors are discovered regardless of module.
        scanPackage(scanner, "org.atmosphere", classes);

        // Scan user-configured packages
        var userPackages = new java.util.ArrayList<String>();
        if (properties.getPackages() != null) {
            for (String pkg : properties.getPackages().split(",")) {
                var trimmed = pkg.trim();
                if (!trimmed.isEmpty()) {
                    userPackages.add(trimmed);
                    scanPackage(scanner, trimmed, classes);
                }
            }
        }

        // Second pass: discover custom annotation types from @AtmosphereAnnotation processors
        // and re-scan user packages for classes annotated with those custom annotations.
        var customAnnotationTypes = new HashSet<Class<? extends Annotation>>();
        for (Class<?> clazz : classes) {
            var aa = clazz.getAnnotation(AtmosphereAnnotation.class);
            if (aa != null) {
                var target = aa.value();
                boolean isCore = false;
                for (var core : ATMOSPHERE_ANNOTATIONS) {
                    if (core.equals(target)) {
                        isCore = true;
                        break;
                    }
                }
                if (!isCore) {
                    customAnnotationTypes.add(target);
                }
            }
        }

        if (!customAnnotationTypes.isEmpty()) {
            var customScanner = new ClassPathScanningCandidateComponentProvider(false);
            for (var customAnnotation : customAnnotationTypes) {
                customScanner.addIncludeFilter(new AnnotationTypeFilter(customAnnotation));
            }
            for (String pkg : userPackages) {
                scanPackage(customScanner, pkg, classes);
            }
            logger.debug("Discovered {} custom Atmosphere annotation types: {}",
                    customAnnotationTypes.size(), customAnnotationTypes);
        }

        if (!classes.isEmpty()) {
            logger.info("Atmosphere Spring Boot scanner found {} annotated classes", classes.size());
        }

        // Build the same map structure as AnnotationScanningServletContainerInitializer
        Map<Class<? extends Annotation>, Set<Class<?>>> classesByAnnotation = new HashMap<>();
        for (Class<?> clazz : classes) {
            for (Annotation annotation : clazz.getAnnotations()) {
                classesByAnnotation.computeIfAbsent(annotation.annotationType(),
                        k -> new HashSet<>()).add(clazz);
            }
        }
        return classesByAnnotation;
    }

    private void scanPackage(ClassPathScanningCandidateComponentProvider scanner,
                             String packageName, Set<Class<?>> classes) {
        for (BeanDefinition bd : scanner.findCandidateComponents(packageName)) {
            try {
                classes.add(Class.forName(bd.getBeanClassName()));
            } catch (ClassNotFoundException e) {
                logger.warn("Could not load Atmosphere annotated class: {}", bd.getBeanClassName(), e);
            }
        }
    }

    @Bean
    @ConditionalOnMissingBean(name = "atmosphereServletRegistration")
    public ServletRegistrationBean<AtmosphereServlet> atmosphereServletRegistration(
            AtmosphereServlet servlet, AtmosphereProperties properties) {

        ServletRegistrationBean<AtmosphereServlet> registration =
                new ServletRegistrationBean<>(servlet, properties.getServletPath());
        registration.setName("atmosphereServlet");
        registration.setLoadOnStartup(properties.getOrder());
        registration.setAsyncSupported(true);

        Map<String, String> initParams = registration.getInitParameters();

        initParams.put(ApplicationConfig.DISABLE_ATMOSPHERE_INITIALIZER, "true");

        if (properties.getPackages() != null) {
            initParams.put(ApplicationConfig.ANNOTATION_PACKAGE, properties.getPackages());
        }

        initParams.put(ApplicationConfig.PROPERTY_SESSION_SUPPORT,
                String.valueOf(properties.isSessionSupport()));

        if (properties.getBroadcasterClass() != null) {
            initParams.put(ApplicationConfig.BROADCASTER_CLASS, properties.getBroadcasterClass());
        }

        if (properties.getBroadcasterCacheClass() != null) {
            initParams.put(ApplicationConfig.BROADCASTER_CACHE, properties.getBroadcasterCacheClass());
        }

        if (properties.getWebsocketSupport() != null) {
            initParams.put(ApplicationConfig.WEBSOCKET_SUPPORT,
                    String.valueOf(properties.getWebsocketSupport()));
        }

        if (properties.getHeartbeatInterval() != null) {
            initParams.put(ApplicationConfig.HEARTBEAT_INTERVAL_IN_SECONDS,
                    String.valueOf(properties.getHeartbeatInterval().toSeconds()));
        }

        initParams.putAll(properties.getInitParams());

        return registration;
    }

    /**
     * Serves {@code /.well-known/agent-card.json} and {@code /.well-known/agent.json}
     * by scanning the framework's handler registry for A2A handlers and returning
     * their agent cards, with relative interface URLs made absolute against the
     * request (A2A v1.0.0 requires an absolute interface URL).
     */
    static class WellKnownAgentFilter implements jakarta.servlet.Filter {

        private final AtmosphereFramework framework;

        WellKnownAgentFilter(AtmosphereFramework framework) {
            this.framework = framework;
        }

        @Override
        public void doFilter(jakarta.servlet.ServletRequest request,
                             jakarta.servlet.ServletResponse response,
                             jakarta.servlet.FilterChain chain)
                throws java.io.IOException, jakarta.servlet.ServletException {
            var httpReq = (jakarta.servlet.http.HttpServletRequest) request;
            var httpRes = (jakarta.servlet.http.HttpServletResponse) response;

            if (!"GET".equalsIgnoreCase(httpReq.getMethod())) {
                chain.doFilter(request, response);
                return;
            }

            // Collect agent card JSON from all registered A2A handlers
            var cardJsonList = new java.util.ArrayList<String>();
            for (var entry : framework.getAtmosphereHandlers().entrySet()) {
                try {
                    var wrapper = entry.getValue();
                    var handlerField = wrapper.getClass().getDeclaredField("atmosphereHandler");
                    handlerField.setAccessible(true);
                    var handler = handlerField.get(wrapper);
                    if (!"org.atmosphere.a2a.runtime.A2aHandler".equals(
                            handler.getClass().getName())) {
                        continue;
                    }
                    var phField = handler.getClass().getDeclaredField("protocolHandler");
                    phField.setAccessible(true);
                    var protocolHandler = phField.get(handler);
                    var cardMethod = protocolHandler.getClass()
                            .getMethod("agentCardJson", String.class);
                    var json = (String) cardMethod.invoke(protocolHandler, origin(httpReq));
                    if (json != null) {
                        cardJsonList.add(json);
                    }
                } catch (ReflectiveOperationException e) {
                    logger.trace("Failed to extract agent card from {}", entry.getKey(), e);
                }
            }

            if (cardJsonList.isEmpty()) {
                chain.doFilter(request, response);
                return;
            }

            httpRes.setStatus(200);
            httpRes.setContentType("application/json; charset=utf-8");
            if (cardJsonList.size() == 1) {
                httpRes.getWriter().write(cardJsonList.getFirst());
            } else {
                httpRes.getWriter().write("[" + String.join(",", cardJsonList) + "]");
            }
            httpRes.getWriter().flush();
        }

        /**
         * Scheme, host, non-default port and context path of the request — the
         * same origin {@code A2aHandler.origin} computes, repeated here because
         * atmosphere-a2a is an optional dependency this filter reaches only
         * reflectively.
         */
        static String origin(jakarta.servlet.http.HttpServletRequest request) {
            var scheme = request.getScheme();
            var host = request.getServerName();
            if (scheme == null || host == null || host.isBlank()) {
                return null;
            }
            if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
                host = "[" + host + "]";
            }
            var port = request.getServerPort();
            var defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                    || ("https".equalsIgnoreCase(scheme) && port == 443);
            var contextPath = request.getContextPath();
            return scheme.toLowerCase(java.util.Locale.ROOT) + "://" + host
                    + (port <= 0 || defaultPort ? "" : ":" + port)
                    + (contextPath == null ? "" : contextPath);
        }
    }

    /**
     * Named subclass of {@link AtmosphereServlet} that injects the pre-scanned
     * annotation map into the servlet context before framework initialization.
     * Using a named class (instead of an anonymous one) ensures stable class
     * naming for Spring AOT / GraalVM native image support.
     */
    static class AnnotationAwareAtmosphereServlet extends AtmosphereServlet {

        private final Map<Class<? extends Annotation>, Set<Class<?>>> annotationMap;

        AnnotationAwareAtmosphereServlet(
                Map<Class<? extends Annotation>, Set<Class<?>>> annotationMap) {
            this.annotationMap = annotationMap;
        }

        @Override
        public void init(ServletConfig sc) throws ServletException {
            // Set the annotation map just before framework.init() reads it.
            // This must happen here (not in a ServletContextInitializer) because
            // Atmosphere's AnnotationScanningServletContainerInitializer runs
            // after Spring's initializers and overwrites the attribute with an
            // empty map.
            sc.getServletContext().setAttribute(
                    DefaultAnnotationProcessor.ANNOTATION_ATTRIBUTE, annotationMap);
            super.init(sc);
        }
    }
}
