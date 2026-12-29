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

import org.atmosphere.admin.AdminEventHandler;
import org.atmosphere.admin.AdminEventProducer;
import org.atmosphere.admin.AdminMcpBridge;
import org.atmosphere.admin.AdminReadGate;
import org.atmosphere.admin.AtmosphereAdmin;
import org.atmosphere.admin.ControlAuthorizer;
import org.atmosphere.admin.a2a.TaskController;
import org.atmosphere.admin.ai.AiRuntimeController;
import org.atmosphere.admin.ai.GovernanceController;
import org.atmosphere.admin.coordinator.CoordinatorController;
import org.atmosphere.admin.metrics.MetricsController;
import org.atmosphere.admin.mcp.McpController;
import org.atmosphere.cpr.AtmosphereFramework;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;

/**
 * Auto-configuration that wires the Atmosphere Admin control plane when
 * {@code atmosphere-admin} is on the classpath.
 *
 * <p>Creates the {@link AtmosphereAdmin} facade and optional subsystem
 * controllers (coordinator, A2A tasks, AI runtimes, MCP registry) based
 * on classpath detection.</p>
 */
@AutoConfiguration(after = AtmosphereAutoConfiguration.class)
@ConditionalOnClass(AtmosphereAdmin.class)
@ConditionalOnBean(AtmosphereFramework.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "atmosphere.admin.enabled", matchIfMissing = true)
@EnableConfigurationProperties(AtmosphereProperties.class)
public class AtmosphereAdminAutoConfiguration {

    private static final Logger logger = LoggerFactory.getLogger(AtmosphereAdminAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    public AtmosphereAdmin atmosphereAdmin(
            AtmosphereFramework framework,
            org.springframework.beans.factory.ObjectProvider<ControlAuthorizer> authorizerProvider,
            @org.springframework.beans.factory.annotation.Value(
                    "${atmosphere.admin.require-principal:true}") boolean requirePrincipalDefault) {
        // Micrometer wiring is in MicrometerAdminConfiguration (below) —
        // keeping it in a separate @ConditionalOnClass class avoids
        // TypeNotPresentException when Micrometer is not on the classpath.
        var admin = new AtmosphereAdmin(framework, 1000);
        // Install the authorizer in priority order:
        //   1. user-supplied @Bean ControlAuthorizer (wins always)
        //   2. REQUIRE_PRINCIPAL when atmosphere.admin.require-principal=true (default)
        //   3. DENY_ALL fallback — fail-closed per Correctness Invariant #6
        var custom = authorizerProvider.getIfAvailable();
        if (custom != null) {
            admin.setAuthorizer(custom);
            logger.info("Atmosphere Admin authorizer: {} (custom @Bean)",
                    custom.getClass().getName());
        } else if (requirePrincipalDefault) {
            admin.setAuthorizer(ControlAuthorizer.REQUIRE_PRINCIPAL);
            logger.info("Atmosphere Admin authorizer: REQUIRE_PRINCIPAL (default). "
                    + "Supply a @Bean ControlAuthorizer for fine-grained role/scope checks.");
        } else {
            admin.setAuthorizer(ControlAuthorizer.DENY_ALL);
            logger.warn("Atmosphere Admin authorizer: DENY_ALL — all mutating admin "
                    + "actions will be rejected. Set atmosphere.admin.require-principal=true "
                    + "or supply a @Bean ControlAuthorizer to enable mutations.");
        }
        return admin;
    }

    /** Wires Micrometer metrics into admin — only loaded when Micrometer is on the classpath. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    @ConditionalOnBean(AtmosphereAdmin.class)
    static class MicrometerAdminConfiguration implements org.springframework.beans.factory.SmartInitializingSingleton {
        private final AtmosphereAdmin admin;
        private final org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider;

        MicrometerAdminConfiguration(AtmosphereAdmin admin,
                org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider) {
            this.admin = admin;
            this.meterRegistryProvider = meterRegistryProvider;
        }

        @Override
        public void afterSingletonsInstantiated() {
            var meterRegistry = meterRegistryProvider.getIfAvailable();
            if (meterRegistry != null) {
                admin.setMetricsController(new MetricsController(meterRegistry));
                logger.debug("Atmosphere Admin: Metrics controller wired (Micrometer)");
            }
        }
    }

    /**
     * Deferred admin setup: registers the event WebSocket handler and installs
     * the event producer AFTER the servlet container starts (and therefore after
     * {@code AtmosphereServlet.init()} creates the {@code BroadcasterFactory}).
     */
    @Bean
    @ConditionalOnBean(AtmosphereAdmin.class)
    public org.springframework.context.SmartLifecycle atmosphereAdminLifecycle(
            AtmosphereFramework framework,
            org.springframework.beans.factory.ObjectProvider<org.atmosphere.auth.TokenValidator>
                    validatorProvider,
            org.springframework.core.env.Environment env) {
        var gate = new AdminReadGate(new ReadGateSettings(validatorProvider.getIfAvailable(), env));
        return new org.springframework.context.SmartLifecycle() {
            private volatile boolean running;
            private volatile AdminEventProducer producer;
            private volatile org.atmosphere.cpr.HandshakeRoles.Registration handshakeRoles;

            @Override
            public void start() {
                if (running) return; // idempotent
                try {
                    handshakeRoles = AdminEventHandler.register(framework, gate);
                    producer = new AdminEventProducer(framework);
                    producer.install();
                    running = true;
                    logger.info("Atmosphere Admin dashboard at /atmosphere/admin/");
                    logger.info("Atmosphere Admin REST API at /api/admin/*");
                } catch (Exception e) {
                    logger.warn("Admin event setup failed (app continues without admin events): {}",
                            e.getMessage());
                }
            }

            @Override
            public void stop() {
                running = false;
                var roles = handshakeRoles;
                handshakeRoles = null;
                if (roles != null) {
                    roles.close();
                }
                // Each step runs even when an earlier one fails, so a broken
                // uninstall cannot leave the admin handler mounted.
                var current = producer;
                producer = null;
                if (current != null) {
                    try {
                        current.uninstall();
                    } catch (RuntimeException e) {
                        logger.warn("Failed to uninstall the admin event producer", e);
                    }
                }
                try {
                    framework.removeAtmosphereHandler(AdminEventHandler.ADMIN_BROADCASTER_ID);
                } catch (RuntimeException e) {
                    logger.warn("Failed to remove the admin event handler", e);
                }
            }

            @Override
            public boolean isRunning() { return running; }

            @Override
            public int getPhase() { return Integer.MAX_VALUE - 2; }
        };
    }

    /** What {@link AdminApiAuthFilter} asks an HTTP read for when the general read gate is on. */
    private record ReadGateSettings(org.atmosphere.auth.TokenValidator validator,
                                    org.springframework.core.env.Environment env)
            implements AdminReadGate.Settings {

        @Override
        public boolean authRequired() {
            return readAuthRequired(env);
        }

        @Override
        public boolean acceptsToken(String token) {
            return validator != null
                    && validator.validate(token) instanceof org.atmosphere.auth.TokenValidator.Valid;
        }

        @Override
        public boolean acceptsTokensOf(Class<?> other) {
            return isClassOf(validator, other);
        }

        @Override
        public String requiredRole() {
            return AtmosphereAdminAutoConfiguration.requiredRole(env);
        }
    }

    /** Whether {@code validator} is the class of {@code bean}, itself or behind a proxy. */
    private static boolean isClassOf(org.atmosphere.auth.TokenValidator bean, Class<?> validator) {
        return bean != null && (validator == bean.getClass()
                || validator == org.springframework.aop.support.AopUtils.getTargetClass(bean));
    }

    private static boolean readAuthRequired(org.springframework.core.env.Environment env) {
        return Boolean.parseBoolean(
                env.getProperty("atmosphere.admin.http-read-auth-required", "false"));
    }

    @Bean
    public FilterRegistrationBean<AdminResourceFilter> adminResourceFilter() {
        var reg = new FilterRegistrationBean<>(new AdminResourceFilter());
        reg.addUrlPatterns("/atmosphere/admin/*");
        reg.setOrder(-1);
        return reg;
    }

    /**
     * Validates {@code X-Atmosphere-Auth} on every {@code /api/admin/*}
     * request via the Spring-supplied {@code TokenValidator} bean and
     * surfaces the resolved principal to Spring MVC. {@code AuthInterceptor}
     * only runs inside the Atmosphere handler chain, which does not
     * cover {@code /api/admin/*} (that path is served by Spring MVC's
     * DispatcherServlet). Without this filter the admin REST endpoints
     * reject the token-carrying writes with 401 because
     * {@code guardWrite}'s principal lookup finds nothing.
     *
     * <p>Registered unconditionally. The {@code TokenValidator} is optional: when
     * absent, the filter resolves no principal, so the
     * {@code atmosphere.admin.http-read-auth-required} gate denies every admin
     * read (fail closed) rather than being silently ignored — the previous
     * {@code @ConditionalOnBean} skipped the whole filter without a validator,
     * turning the flag into a no-op (Correctness Invariant #6: default deny).
     * Writes always go through {@code guardWrite}, which already denies without
     * a principal regardless of this filter.</p>
     */
    @Bean
    public FilterRegistrationBean<AdminApiAuthFilter> adminApiAuthFilter(
            org.springframework.beans.factory.ObjectProvider<org.atmosphere.auth.TokenValidator>
                    validatorProvider,
            org.springframework.core.env.Environment env) {
        var validator = validatorProvider.getIfAvailable();
        if (validator == null && Boolean.parseBoolean(
                env.getProperty("atmosphere.admin.http-read-auth-required", "false"))) {
            logger.warn("atmosphere.admin.http-read-auth-required=true but no "
                    + "TokenValidator bean is present — all /api/admin/* reads will be "
                    + "denied (fail closed). Define a TokenValidator bean to authenticate "
                    + "admin reads, or unset the flag for an open read plane.");
        }
        var reg = new FilterRegistrationBean<>(new AdminApiAuthFilter(validator, env));
        reg.addUrlPatterns("/api/admin/*");
        reg.setOrder(0);
        return reg;
    }

    /**
     * Surfaces the {@code X-Atmosphere-Auth}-resolved principal onto
     * Spring MVC requests so {@code AtmosphereAdminEndpoint.guardWrite}
     * can enforce authn+authz. Absent tokens or invalid tokens leave
     * the principal unset so guardWrite still returns 401 (default deny,
     * Correctness Invariant #6).
     */
    static class AdminApiAuthFilter implements Filter {

        /** May be {@code null} when no {@code TokenValidator} bean is present. */
        private final org.atmosphere.auth.TokenValidator validator;
        private final org.springframework.core.env.Environment env;

        AdminApiAuthFilter(org.atmosphere.auth.TokenValidator validator,
                           org.springframework.core.env.Environment env) {
            this.validator = validator;
            this.env = env;
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            var httpReq = (HttpServletRequest) request;
            var principal = authenticate(httpReq);
            // Opt-in read auth gate: when
            // atmosphere.admin.http-read-auth-required=true, reject
            // anonymous reads (GET/HEAD/OPTIONS) too. Default false so
            // existing demo consoles keep working; production operators
            // flip the flag. Writes go through guardWrite on the
            // endpoint and aren't double-gated here.
            //
            // Exception: the agent-workspace surfaces (model-written file
            // contents, plans) are default-DENY regardless of the general
            // read gate — they hold arbitrary model/user content, materially
            // more sensitive than the metrics the open read plane exposes
            // (Correctness Invariant #6). Demos that want the console
            // Workspace tab without a token opt out explicitly with
            // atmosphere.admin.workspace-read-auth-required=false.
            String gate;
            try {
                gate = principal == null && isReadMethod(httpReq)
                        ? deniedBy(httpReq) : null;
            } catch (IllegalArgumentException e) {
                // A path that cannot be decoded cannot be routed either.
                logger.trace("Refusing an admin request whose path cannot be decoded", e);
                ((HttpServletResponse) response).sendError(HttpServletResponse.SC_BAD_REQUEST);
                return;
            }
            if (gate != null && !admitsContainerCaller(httpReq, (HttpServletResponse) response, gate)) {
                return;
            }
            if (principal != null) {
                chain.doFilter(new AuthenticatedHttpRequest(httpReq, principal), response);
                return;
            }
            chain.doFilter(request, response);
        }

        /**
         * The principal of the {@code X-Atmosphere-Auth} token {@code httpReq}
         * carries, also set as its {@code org.atmosphere.auth.principal}
         * attribute; {@code null} without a valid token.
         */
        java.security.Principal authenticate(HttpServletRequest httpReq) {
            var token = httpReq.getHeader("X-Atmosphere-Auth");
            if (token == null || token.isBlank()) {
                // Fall back to the ?X-Atmosphere-Auth= query string
                // since browsers cannot set custom headers on WebSocket /
                // EventSource upgrades; the REST surface supports it too
                // so test fixtures that share the token-in-query flow
                // work.
                token = httpReq.getParameter("X-Atmosphere-Auth");
            }
            if (validator != null && token != null && !token.isBlank()
                    && validator.validate(token)
                            instanceof org.atmosphere.auth.TokenValidator.Valid valid) {
                httpReq.setAttribute("org.atmosphere.auth.principal", valid.principal());
                return valid.principal();
            }
            return null;
        }

        /**
         * Whether a gated read is admitted for the caller the container or Spring
         * Security authenticated. With {@code atmosphere.admin.required-role} set
         * that caller needs the role, as for a write; otherwise any will do.
         * Writes the refusal when it is not: 401 for nobody, 403 without the role.
         */
        boolean admitsContainerCaller(HttpServletRequest req, HttpServletResponse res, String gate)
                throws IOException {
            if (!hasContainerPrincipal(req)) {
                refuse(res, gate);
                return false;
            }
            var role = requiredRole(env);
            if (role == null || req.isUserInRole(role)) {
                return true;
            }
            res.setStatus(HttpServletResponse.SC_FORBIDDEN);
            res.setContentType("application/json");
            res.getWriter().write("{\"error\":\"Forbidden: caller lacks required role\"}");
            return false;
        }

        /**
         * Whether the container or Spring Security authenticated the caller. A
         * read by one is not anonymous, as on Quarkus. The principal is not
         * copied to the {@code org.atmosphere.auth.principal} attribute, which
         * names the caller of an Atmosphere token only.
         */
        static boolean hasContainerPrincipal(HttpServletRequest req) {
            var caller = req.getUserPrincipal();
            return caller != null && caller.getName() != null && !caller.getName().isBlank();
        }

        /**
         * The property of the read gate that refuses an anonymous read of
         * {@code req}, or {@code null} when no gate refuses it.
         */
        private String deniedBy(HttpServletRequest req) {
            return deniedBy(routedPath(req));
        }

        /**
         * The property of the read gate that refuses an anonymous read of
         * {@code path}, or {@code null} when no gate refuses it. {@code path}
         * is a path as Spring MVC routes it: the decoded path without
         * {@code ;} parameters, or the pattern of the handler it matched.
         */
        String deniedBy(String path) {
            if (isReadAuthRequired()) {
                return "atmosphere.admin.http-read-auth-required";
            }
            if (isSensitiveWorkspaceRead(path)) {
                return "atmosphere.admin.workspace-read-auth-required";
            }
            if (isSensitiveContentRead(path)) {
                return "atmosphere.admin.content-read-auth-required";
            }
            return null;
        }

        /**
         * The request's path as Spring MVC routes it: each segment decoded and
         * without its {@code ;} parameters, repeated and trailing slashes
         * dropped. The raw {@code getRequestURI()} is not that path:
         * {@code /audit;x} and {@code /audi%74} both reach the {@code /audit}
         * handler.
         *
         * @throws IllegalArgumentException when a segment cannot be decoded
         */
        static String routedPath(HttpServletRequest req) {
            var uri = req.getRequestURI();
            if (uri == null) {
                return "";
            }
            var path = new StringBuilder();
            for (var element : org.springframework.http.server.PathContainer
                    .parsePath(uri).elements()) {
                if (element instanceof org.springframework.http.server.PathContainer.PathSegment segment
                        && !segment.valueToMatch().isEmpty()) {
                    // A slash the segment encoded (%2F) is part of its value, not a separator.
                    path.append('/').append(segment.valueToMatch().replace("/", "%2F"));
                }
            }
            return path.toString();
        }

        /** Answers {@code 401} and names the gate that refused the read. */
        static void refuse(HttpServletResponse httpRes, String gate) throws IOException {
            httpRes.setStatus(401);
            httpRes.setContentType("application/json");
            // Name the gate that refused this read: the hint used to name
            // the general read gate even when it was off and a content or
            // workspace gate had refused, which sent operators to a flag
            // that changed nothing.
            httpRes.getWriter().write(
                    "{\"error\":\"Admin read operations require authentication\","
                    + "\"hint\":\"Send X-Atmosphere-Auth header or set "
                    + gate + "=false\"}");
            httpRes.getWriter().flush();
        }

        private boolean isReadAuthRequired() {
            return readAuthRequired(env);
        }

        /**
         * Whether this request reads an agent-workspace surface that exposes
         * workspace internals — a plan document, the file listing or a file's
         * content — and that surface still requires authentication (the
         * default; {@code atmosphere.admin.workspace-read-auth-required=false}
         * opts a demo out, loudly at its own risk).
         *
         * <p>The {@code /api/admin/workspace/owners} discovery endpoint is
         * deliberately NOT gated: it returns only agent names plus
         * plan/filesystem booleans — the same existence information already
         * exposed by {@code /api/admin/agents} and the console itself — and
         * the console probes it on load for every app, so gating it would
         * emit a spurious 401 resource error on consoles that never open the
         * Workspace tab. The sensitive data (plan text, file names, file
         * bodies) stays default-deny.</p>
         */
        private boolean isSensitiveWorkspaceRead(String uri) {
            if (!Boolean.parseBoolean(env.getProperty(
                    "atmosphere.admin.workspace-read-auth-required", "true"))) {
                return false;
            }
            return uri != null
                    && uri.matches(".*/api/admin/agents/[^/]+/(plan|files|files/content)$");
        }

        /**
         * Whether this request reads a recorded-content observability surface
         * that carries arbitrary user/model content — the governance decision
         * log ({@code context_snapshot} embeds a 200-char preview of the
         * request message AND the response, plus user/session/agent/
         * conversation ids — see {@code GovernanceDecisionLog#snapshot}), the
         * control audit log (broadcast/unicast message bodies + principals),
         * the coordination journal (agent-to-agent message content), and the
         * dev inspector ({@code DevInspectorEntry} retains a 2000-char preview
         * of both the prompt and the response — the single most content-dense
         * admin read there is), and lineage ({@code /ai/lineage}: user and
         * conversation ids per turn, plus the prompt when content capture is
         * on). These are the same "arbitrary model/user
         * content" class the workspace surfaces guard, so they are default-DENY
         * too, independent of the general read gate (Correctness Invariant #6).
         * A demo that wants these console tabs open without a token opts out
         * explicitly, at its own risk, with
         * {@code atmosphere.admin.content-read-auth-required=false}.
         *
         * <p>Gated with them, for the same reason: the journal's tree view, an
         * agent's rules, facts and stored conversations, the workflow definitions
         * (agent arguments, approval messages) and the pending workflow
         * approvals (tool arguments), eval runs and datasets (prompts and
         * answers) and A2A tasks (their status messages).</p>
         *
         * <p>Deliberately NOT gated: {@code /workflow/plans} and its
         * {@code verify} (the {@code @Orchestration} plans the application's
         * own code declares), {@code /governance/summary},
         * {@code /governance/health}, {@code /governance/policies} (policy
         * metadata, no request content) and {@code /governance/commitments}
         * (Ed25519-signed records meant for external SIEM verification against
         * the published key) — those carry no user/model content and stay on
         * the open read plane.</p>
         */
        private boolean isSensitiveContentRead(String uri) {
            if (!contentReadAuthRequired(env)) {
                return false;
            }
            return uri != null
                    && uri.matches(".*/api/admin/(governance/decisions|audit|journal(/[^/]+(/(log|tree))?)?"
                            + "|tape/runs(/[^/]+/(steps|replay))?|ai/dev/inspector|ai/lineage"
                            + "|agents/[^/]+/(rules|facts|conversation/[^/]+)|workflow(/(?!plans$)[^/]+)?"
                            + "|evals/(runs|dataset)(/[^/]+)?|tasks(/[^/]+)?)$");
        }

        static boolean isReadMethod(HttpServletRequest req) {
            var method = req.getMethod();
            return "GET".equalsIgnoreCase(method)
                    || "HEAD".equalsIgnoreCase(method)
                    || "OPTIONS".equalsIgnoreCase(method);
        }
    }

    /**
     * Applies the admin read gates to the handler Spring MVC matched, and
     * carries the token's principal to an admin write served under a prefix.
     * {@link AdminApiAuthFilter} runs before routing and reads the path
     * itself; this runs after routing and reads the matched handler's own
     * pattern, so a path spelling the filter does not know still cannot reach
     * a gated handler anonymously.
     */
    static class AdminReadGateInterceptor
            implements org.springframework.web.servlet.HandlerInterceptor {

        private final AdminApiAuthFilter gates;

        AdminReadGateInterceptor(AdminApiAuthFilter gates) {
            this.gates = gates;
        }

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response,
                                 Object handler) throws IOException {
            if (!(handler instanceof org.springframework.web.method.HandlerMethod method)
                    || !isAdminController(method.getBeanType())) {
                // A handler of the application's own.
                return true;
            }
            // The whole pattern: an application may serve its controllers under a prefix.
            var pattern = request.getAttribute(
                    org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            var matched = pattern instanceof String text ? routedPattern(text) : null;
            var gate = deniedBy(gates, matched, declaredPaths(method));
            if (NOT_ADMIN_API.equals(gate)) {
                return true;
            }
            // Under a prefix the filter, mapped to /api/admin/*, did not read the
            // token. Read it for a write too: the controller's own write gate
            // takes the caller from the attribute this sets.
            var authenticated = request.getAttribute("org.atmosphere.auth.principal") != null
                    || gates.authenticate(request) != null;
            if (authenticated || !AdminApiAuthFilter.isReadMethod(request)) {
                return true;
            }
            if (gate == null) {
                return true;
            }
            return gates.admitsContainerCaller(request, response, gate);
        }
    }

    /**
     * The paths the handler's own annotations map it at: the controller's
     * {@code @RequestMapping} path followed by the method's. Unlike the
     * matched pattern, they do not change with the application's path
     * matching (a prefix, a suffix pattern such as {@code /audit.*}).
     * Empty when the handler carries no mapping to read.
     */
    static java.util.List<String> declaredPaths(org.springframework.web.method.HandlerMethod handler) {
        var method = handler.getMethod();
        var mapping = method == null ? null : org.springframework.core.annotation.AnnotatedElementUtils
                .findMergedAnnotation(method, org.springframework.web.bind.annotation.RequestMapping.class);
        if (mapping == null) {
            return java.util.List.of();
        }
        var type = org.springframework.core.annotation.AnnotatedElementUtils.findMergedAnnotation(
                handler.getBeanType(), org.springframework.web.bind.annotation.RequestMapping.class);
        var bases = type == null || type.path().length == 0 ? new String[] {""} : type.path();
        var paths = mapping.path().length == 0 ? new String[] {""} : mapping.path();
        var declared = new java.util.ArrayList<String>();
        for (var base : bases) {
            for (var path : paths) {
                declared.add(routedPattern("/" + base + "/" + path));
            }
        }
        return declared;
    }

    /**
     * The property of the read gate that refuses an anonymous read of the
     * handler, by the pattern the request matched or by a path the handler
     * declares; {@code null} when no gate refuses it or it is not a handler of
     * the admin API.
     */
    private static String deniedBy(AdminApiAuthFilter gates, String matched, java.util.List<String> declared) {
        String gate = null;
        var adminApi = false;
        // An admin path of theirs: the starter's other controllers are not the admin API.
        if (matched != null && matched.matches(".*/api/admin(/.*)?")) {
            adminApi = true;
            gate = gates.deniedBy(matched);
        }
        for (var path : declared) {
            if (gate == null && path.matches("/api/admin(/.*)?")) {
                adminApi = true;
                gate = gates.deniedBy(path);
            }
        }
        return adminApi ? gate : NOT_ADMIN_API;
    }

    /** Marks a handler that is not one of the admin API. */
    private static final String NOT_ADMIN_API = "";

    /**
     * A matched pattern as the gates name a path: without repeated or
     * trailing slashes. The gates name {@code /api/admin/audit}; a pattern
     * that reaches the gate as {@code /api/admin/audit/}, from a matcher that
     * reports the slash or a prefix that ends in one, is the same route.
     */
    static String routedPattern(String pattern) {
        return pattern.replaceAll("/{2,}", "/").replaceAll("/+$", "");
    }

    /**
     * Whether {@code controller} is one of this starter's controllers, or a
     * subclass of one in any package: the ones that serve the admin API,
     * whatever prefix the application puts before their paths. A proxy of one
     * is in its package too.
     */
    static boolean isAdminController(Class<?> controller) {
        var starter = AtmosphereAdminEndpoint.class.getPackageName();
        for (var type = controller; type != null; type = type.getSuperclass()) {
            if (type.getPackageName().equals(starter)) {
                return true;
            }
        }
        return false;
    }

    /** Registers {@link AdminReadGateInterceptor} with Spring MVC. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.web.servlet.config.annotation.WebMvcConfigurer")
    static class AdminReadGateConfiguration {

        @Bean
        org.springframework.web.servlet.config.annotation.WebMvcConfigurer
                atmosphereAdminReadGateConfigurer(
                        FilterRegistrationBean<AdminApiAuthFilter> adminApiAuthFilter) {
            var interceptor = new AdminReadGateInterceptor(adminApiAuthFilter.getFilter());
            return new org.springframework.web.servlet.config.annotation.WebMvcConfigurer() {
                @Override
                public void addInterceptors(
                        org.springframework.web.servlet.config.annotation.InterceptorRegistry registry) {
                    registry.addInterceptor(interceptor);
                }
            };
        }
    }

    /**
     * Wraps the servlet request so {@code getUserPrincipal()} returns the
     * token-resolved principal. Spring MVC, Jakarta Security, and the
     * admin endpoint's {@code guardWrite} all read the standard servlet
     * method — wrapping is simpler than duplicating the lookup at every
     * site.
     */
    static class AuthenticatedHttpRequest
            extends jakarta.servlet.http.HttpServletRequestWrapper {

        private final java.security.Principal principal;

        AuthenticatedHttpRequest(HttpServletRequest req, java.security.Principal principal) {
            super(req);
            this.principal = principal;
        }

        @Override
        public java.security.Principal getUserPrincipal() {
            return principal;
        }
    }

    /**
     * Serves admin dashboard static assets from
     * {@code META-INF/resources/atmosphere/admin/}.
     */
    static class AdminResourceFilter implements Filter {

        private static final String PREFIX = "/atmosphere/admin";
        private static final String RESOURCE_BASE = "META-INF/resources/atmosphere/admin/";

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            var httpReq = (HttpServletRequest) request;
            var httpRes = (HttpServletResponse) response;
            var path = httpReq.getRequestURI();

            if (!path.startsWith(PREFIX)) {
                chain.doFilter(request, response);
                return;
            }

            var relativePath = path.substring(PREFIX.length());
            if (relativePath.isEmpty() || relativePath.equals("/")) {
                relativePath = "/index.html";
            }

            if (relativePath.contains("..")) {
                httpRes.sendError(HttpServletResponse.SC_BAD_REQUEST);
                return;
            }

            // Don't intercept the event stream WebSocket or REST API paths
            if (relativePath.startsWith("/events")) {
                chain.doFilter(request, response);
                return;
            }

            var resourceName = relativePath.startsWith("/")
                    ? relativePath.substring(1) : relativePath;
            var resourcePath = RESOURCE_BASE + resourceName;

            InputStream resource = Thread.currentThread().getContextClassLoader()
                    .getResourceAsStream(resourcePath);
            if (resource != null) {
                try (resource) {
                    httpRes.setContentType(guessContentType(resourceName));
                    resource.transferTo(httpRes.getOutputStream());
                }
                return;
            }

            chain.doFilter(request, response);
        }

        private String guessContentType(String path) {
            if (path.endsWith(".html")) return "text/html; charset=utf-8";
            if (path.endsWith(".js")) return "application/javascript; charset=utf-8";
            if (path.endsWith(".css")) return "text/css; charset=utf-8";
            return "application/octet-stream";
        }
    }

    /**
     * Whether reading recorded content (what users and models wrote) needs an
     * authenticated caller, over HTTP and through the admin MCP tools.
     */
    static boolean contentReadAuthRequired(org.springframework.core.env.Environment env) {
        return Boolean.parseBoolean(env.getProperty(
                "atmosphere.admin.content-read-auth-required", "true"));
    }

    /**
     * The role {@code atmosphere.admin.required-role} asks of a caller the
     * container or Spring Security authenticated, over HTTP and through the
     * admin MCP tools, which also ask it of a caller whose token the HTTP admin
     * does not accept; {@code null} when it is unset or blank.
     */
    static String requiredRole(org.springframework.core.env.Environment env) {
        var role = env.getProperty("atmosphere.admin.required-role", "");
        return role != null && !role.isBlank() ? role.trim() : null;
    }

    /**
     * Registers admin operations as MCP tools when an McpRegistry bean is available.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(name = "mcpRegistry")
    @ConditionalOnProperty(name = "atmosphere.admin.mcp-tools", matchIfMissing = true)
    static class AdminMcpBridgeConfiguration {

        @Bean
        AdminMcpBridge atmosphereAdminMcpBridge(
                AtmosphereAdmin admin,
                org.atmosphere.mcp.registry.McpRegistry mcpRegistry,
                AtmosphereProperties properties,
                @org.springframework.beans.factory.annotation.Autowired(required = false)
                ControlAuthorizer customAuthorizer,
                @org.springframework.beans.factory.annotation.Autowired(required = false)
                org.atmosphere.auth.TokenValidator tokenValidator,
                org.springframework.core.env.Environment env) {
            // Read tools (list, describe) keep ALLOW_ALL because they're
            // information-only, but for those that return recorded content (the
            // audit log, the coordination journal, A2A tasks): these are gated
            // as their HTTP reads are, and open with the same opt-out. Write
            // tools (scale, kill, reload) default to REQUIRE_PRINCIPAL so the
            // admin MCP surface isn't a no-auth mutation channel (Correctness
            // Invariant #6 — default deny). Applications that expose admin
            // writes intentionally can inject their own ControlAuthorizer bean
            // to override.
            // Without that bean a write needs a principal and the admin's authorizer,
            // as over HTTP: DENY_ALL with atmosphere.admin.require-principal=false.
            ControlAuthorizer writeAuthorizer = customAuthorizer != null
                    ? customAuthorizer
                    : (action, target, principal) ->
                            ControlAuthorizer.REQUIRE_PRINCIPAL.authorize(action, target, principal)
                                    && admin.authorizer().authorize(action, target, principal);
            ControlAuthorizer contentReadAuthorizer = customAuthorizer != null
                    ? customAuthorizer
                    : ControlAuthorizer.REQUIRE_PRINCIPAL;
            var contentGated = contentReadAuthRequired(env);
            var tokenExemption = tokenExemption(tokenValidator);
            var bridge = new AdminMcpBridge(admin, mcpRegistry,
                    customAuthorizer != null ? customAuthorizer : ControlAuthorizer.ALLOW_ALL,
                    contentGated ? contentReadAuthorizer : ControlAuthorizer.ALLOW_ALL,
                    () -> contentGated ? requiredRole(env) : null, tokenExemption);
            bridge.registerReadTools();
            if (Boolean.TRUE.toString().equalsIgnoreCase(
                    properties.getAdminMcpWriteTools())) {
                // Rebuild the bridge with the stricter authorizer before
                // mounting write tools so ALLOW_ALL never reaches a
                // mutation surface.
                var writeBridge = new AdminMcpBridge(admin, mcpRegistry, writeAuthorizer,
                        writeAuthorizer, () -> requiredRole(env), tokenExemption);
                writeBridge.registerWriteTools();
            }
            return bridge;
        }

        /**
         * Which token callers the required role is not asked of: those whose
         * token the HTTP admin accepts too. It validates tokens with the
         * {@code TokenValidator} bean only ({@link AdminApiAuthFilter}), so
         * there are none without that bean, and a token another validator
         * accepted, one an {@code AuthInterceptor} or the MCP endpoint was given,
         * counts only when it is of the bean's class.
         */
        private static java.util.function.Predicate<Class<?>> tokenExemption(
                org.atmosphere.auth.TokenValidator bean) {
            return validator -> bean != null && (validator == null || isClassOf(bean, validator));
        }
    }

    /**
     * Wires the AI runtime controller when the AI module is available.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.atmosphere.ai.AgentRuntimeResolver")
    static class AiAdminConfiguration {

        @Bean
        AiRuntimeController atmosphereAdminAiRuntimeController(AtmosphereAdmin admin,
                AtmosphereFramework framework) {
            // This application's runtimes: the framework's AI environment
            // (the context's own, attached at startup), never another
            // context's in the same JVM.
            var controller = new AiRuntimeController(
                    () -> org.atmosphere.ai.AiEnvironment.find(framework.getAtmosphereConfig())
                            .orElseGet(org.atmosphere.ai.AiEnvironment::current));
            admin.setAiRuntimeController(controller);
            logger.debug("Atmosphere Admin: AI runtime controller wired");
            return controller;
        }

        @Bean
        org.atmosphere.admin.ai.LineageController atmosphereAdminLineageController(
                AtmosphereAdmin admin) {
            // Reads LineageRecorderHolder per request, so it reports whatever
            // recorder is installed (the AI auto-configuration's default
            // in-memory one, an application's own, or none).
            var controller = new org.atmosphere.admin.ai.LineageController();
            admin.setLineageController(controller);
            logger.debug("Atmosphere Admin: lineage controller wired");
            return controller;
        }

        @Bean
        @ConditionalOnClass(name = "org.atmosphere.ai.governance.GovernancePolicy")
        GovernanceController atmosphereAdminGovernanceController(
                AtmosphereAdmin admin, AtmosphereFramework framework,
                @org.springframework.beans.factory.annotation.Value(
                        "${atmosphere.ai.governance.decision-log.capacity:500}")
                int decisionLogCapacity) {
            // Populate the queryable governance decision trail out-of-box so the
            // console's governance view — and any Kafka/Postgres AuditSink — record
            // admit AND deny decisions (deny/error are also SLF4J-logged regardless).
            // Bounded ring buffer (Backpressure invariant); set capacity 0 to disable.
            // Install only over the NOOP so an operator's own install(...) (e.g. one
            // already carrying audit sinks) is never clobbered.
            if (decisionLogCapacity > 0
                    && org.atmosphere.ai.governance.GovernanceDecisionLog.installed().capacity() == 0) {
                org.atmosphere.ai.governance.GovernanceDecisionLog.install(decisionLogCapacity);
                logger.debug("Atmosphere Admin: governance decision log installed (capacity={})",
                        decisionLogCapacity);
            }
            var controller = new GovernanceController(framework);
            admin.setGovernanceController(controller);
            logger.debug("Atmosphere Admin: governance policy controller wired");
            return controller;
        }
    }

    /**
     * Wires the plan-and-verify controller backing the console's Validation
     * tab. Only active when {@code atmosphere-verifier} is on the classpath
     * AND the application exposes a {@link org.atmosphere.verifier.PlanAndVerify}
     * bean — the controller reflects the runtime chain, so without a real
     * orchestrator there is nothing to report (Correctness Invariant #5,
     * Runtime Truth). The example source is optional.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.atmosphere.verifier.PlanAndVerify")
    static class VerifierAdminConfiguration {

        @Bean
        @ConditionalOnBean(org.atmosphere.verifier.PlanAndVerify.class)
        org.atmosphere.admin.ai.VerifierController atmosphereAdminVerifierController(
                AtmosphereAdmin admin,
                org.atmosphere.verifier.PlanAndVerify planAndVerify,
                org.springframework.beans.factory.ObjectProvider<
                        org.atmosphere.admin.ai.VerifierExampleSource> exampleSource) {
            var controller = new org.atmosphere.admin.ai.VerifierController(
                    planAndVerify, exampleSource.getIfAvailable());
            admin.setVerifierController(controller);
            logger.debug("Atmosphere Admin: plan-and-verify controller wired");
            return controller;
        }
    }

    /**
     * Wires the MCP controller when an McpRegistry bean is available.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(name = "mcpRegistry")
    static class McpAdminConfiguration {

        @Bean
        McpController atmosphereAdminMcpController(AtmosphereAdmin admin,
                                                    org.atmosphere.mcp.registry.McpRegistry mcpRegistry) {
            var controller = new McpController(mcpRegistry);
            admin.setMcpController(controller);
            logger.debug("Atmosphere Admin: MCP controller wired");
            return controller;
        }
    }

    /**
     * Wires the A2A task controller when a TaskManager bean is available.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(name = "taskManager")
    static class A2aAdminConfiguration {

        @Bean
        TaskController atmosphereAdminTaskController(AtmosphereAdmin admin,
                                                      org.atmosphere.a2a.runtime.TaskManager taskManager) {
            var controller = new TaskController(taskManager);
            admin.setTaskController(controller);
            logger.debug("Atmosphere Admin: A2A task controller wired");
            return controller;
        }
    }

    /**
     * Wires the opt-in inner-loop dev inspector.
     *
     * <p>Gated on the dev-inspector's <em>own</em> type, not on a neighbouring
     * module. The bean previously sat inside {@code CoordinatorAdminConfiguration}
     * ({@code @ConditionalOnClass(AgentFleet)}), so any application without
     * {@code atmosphere-coordinator} silently got no recorder — the read
     * endpoint answered but every turn went unrecorded. Hoisting it to the
     * top-level configuration fixed that but broke the opposite case: a
     * servlet-only application with neither {@code atmosphere-ai} nor the
     * coordinator failed to start with {@code NoClassDefFoundError}, because
     * a top-level {@code @Bean} method's signature is resolved whenever the
     * enclosing configuration is introspected. Its own nested, correctly-gated
     * configuration is the only placement that satisfies both.</p>
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.atmosphere.ai.devinspector.DevInspectorRecorder")
    static class DevInspectorAdminConfiguration {

        /**
         * Opt-in inner-loop dev inspector. Off by default — enable with
         * {@code atmosphere.ai.dev-inspector.enabled=true}. Installs a bounded
         * in-memory recorder so the {@code AiStreamingSession} decorator captures
         * each turn (prompt/response/tools/usage), and wires the read controller
         * the {@code /api/admin/ai/dev/inspector} routes serve.
         *
         * <p><strong>Dev-only:</strong> records prompt/response content — do not
         * enable in production (a startup warning fires).</p>
         */
        @Bean
        @ConditionalOnProperty(name = "atmosphere.ai.dev-inspector.enabled", havingValue = "true")
        org.atmosphere.admin.ai.DevInspectorController atmosphereDevInspectorController(
                AtmosphereAdmin admin,
                @org.springframework.beans.factory.annotation.Value(
                        "${atmosphere.ai.dev-inspector.capacity:100}") int capacity) {
            var recorder = new org.atmosphere.ai.devinspector.InMemoryDevInspectorRecorder(capacity);
            org.atmosphere.ai.devinspector.DevInspectorRecorderHolder.install(recorder);
            var controller = new org.atmosphere.admin.ai.DevInspectorController(recorder);
            admin.setDevInspectorController(controller);
            logger.warn("Atmosphere dev inspector ENABLED (capacity={}) — records prompt/response "
                    + "content; dev-only, do not enable in production.", capacity);
            return controller;
        }
    }

    /**
     * Wires the coordinator controller when the coordinator module is available.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.atmosphere.coordinator.fleet.AgentFleet")
    static class CoordinatorAdminConfiguration {

        @Bean
        CoordinatorController atmosphereAdminCoordinatorController(AtmosphereAdmin admin,
                org.atmosphere.cpr.AtmosphereFramework framework) {
            // Fleet instances are created by CoordinatorProcessor at endpoint
            // registration and published into the framework property bag under
            // CoordinatorController.FLEETS_PROPERTY. The supplier reads the bag
            // on every call, so the reported roster is runtime truth regardless
            // of bean-vs-framework startup ordering. (This wiring was previously
            // an empty immutable map — /api/admin/coordinators always returned
            // [] and the "populated later" hook it referenced never existed.)
            // The journal is read back from those fleets for the same reason:
            // the processor resolves it itself (often via ServiceLoader, never
            // a bean), so a fixed NOOP here reported an empty journal that existed.
            var fleets = fleetsSupplier(framework);
            var controller = new CoordinatorController(fleets,
                    new org.atmosphere.admin.coordinator.FleetCoordinationJournal(fleets,
                            org.atmosphere.coordinator.journal.CoordinationJournal.NOOP));
            admin.setCoordinatorController(controller);
            logger.debug("Atmosphere Admin: Coordinator controller wired");
            return controller;
        }

        private static java.util.function.Supplier<java.util.Map<String,
                org.atmosphere.coordinator.fleet.AgentFleet>> fleetsSupplier(
                org.atmosphere.cpr.AtmosphereFramework framework) {
            return () -> {
                try {
                    var cfg = framework.getAtmosphereConfig();
                    if (cfg != null && cfg.properties()
                            .get(CoordinatorController.FLEETS_PROPERTY) instanceof java.util.Map<?, ?> fleets) {
                        // Module-owned key, written only by CoordinatorProcessor.
                        @SuppressWarnings("unchecked")
                        var typed = (java.util.Map<String, org.atmosphere.coordinator.fleet.AgentFleet>) fleets;
                        return typed;
                    }
                } catch (Exception e) {
                    logger.debug("Coordinator fleets not available", e);
                }
                return java.util.Map.<String, org.atmosphere.coordinator.fleet.AgentFleet>of();
            };
        }

        /**
         * Wires the agent-to-agent flow viewer backing the
         * {@code /api/admin/flow} endpoints. Reads the journals the registered
         * fleets record into, plus the Spring-bridged
         * {@link org.atmosphere.coordinator.journal.CoordinationJournal} bean when
         * one exists, so it sees the same event stream as the coordinator pipeline
         * whether the journal came from a bean or from {@code ServiceLoader}.
         */
        @Bean
        org.atmosphere.admin.flow.FlowController atmosphereAdminFlowController(
                AtmosphereAdmin admin,
                org.atmosphere.cpr.AtmosphereFramework framework,
                org.springframework.beans.factory.ObjectProvider<
                        org.atmosphere.coordinator.journal.CoordinationJournal> journalProvider) {
            var beanJournal = journalProvider.getIfAvailable(
                    () -> org.atmosphere.coordinator.journal.CoordinationJournal.NOOP);
            var journal = new org.atmosphere.admin.coordinator.FleetCoordinationJournal(
                    fleetsSupplier(framework), beanJournal);
            var controller = new org.atmosphere.admin.flow.FlowController(journal);
            admin.setFlowController(controller);
            logger.debug("Atmosphere Admin: Flow controller wired (bean journal={})",
                    beanJournal.getClass().getSimpleName());
            return controller;
        }

        /**
         * Agent-state controller backing {@code /api/admin/agents/{id}/...}
         * (facts, notes, conversation, rules, workspace). Reads the live
         * per-agent {@link org.atmosphere.ai.state.AgentState} registry the
         * {@code AgentProcessor} publishes as agents initialize, so the
         * admin plane inspects the SAME state instances the runtime uses
         * (registre#21).
         */
        @Bean
        org.atmosphere.admin.state.StateController atmosphereAdminStateController(
                AtmosphereAdmin admin, AtmosphereFramework framework) {
            var controller = new org.atmosphere.admin.state.StateController(() -> {
                @SuppressWarnings("unchecked")
                var registry = (java.util.Map<String, org.atmosphere.ai.state.AgentState>)
                        framework.getAtmosphereConfig().properties().getOrDefault(
                                org.atmosphere.admin.state.StateController.STATES_PROPERTY,
                                java.util.Map.<String, org.atmosphere.ai.state.AgentState>of());
                return registry;
            });
            admin.setStateController(controller);
            logger.debug("Atmosphere Admin: State controller wired");
            return controller;
        }

        /**
         * Wires the workflow authoring + execution controller backing the
         * {@code /api/admin/workflow} endpoints. Uses an in-memory store
         * by default; production deployments should provide a
         * {@link org.atmosphere.admin.workflow.WorkflowStore} bean
         * (JDBC, Redis, etc.) which this method picks up automatically.
         * {@code atmosphere.admin.workflow.engine} selects the engine:
         * {@code plan} (the default) or {@code graph}; any other value fails
         * startup.
         */
        @Bean
        org.atmosphere.admin.workflow.WorkflowController atmosphereAdminWorkflowController(
                AtmosphereAdmin admin,
                org.atmosphere.cpr.AtmosphereFramework framework,
                org.springframework.beans.factory.ObjectProvider<
                        org.atmosphere.admin.workflow.WorkflowStore> storeProvider,
                org.springframework.core.env.Environment env) {
            // Resolved first: an unknown engine fails startup before anything is built.
            var engine = org.atmosphere.admin.workflow.WorkflowEngines.create(
                    env.getProperty(org.atmosphere.admin.workflow.WorkflowEngine.PROPERTY),
                    // The engine dispatches saved manifests against the same live
                    // fleet roster the coordinator controller reports (registre#1).
                    fleetsSupplier(framework));
            // Created here, closed with the application: gates still waiting fail closed.
            framework.getAtmosphereConfig().shutdownHook(engine::close);
            if (framework.isDestroyed()) {
                // Registered after the framework ran its shutdown hooks: release it here.
                engine.close();
            }
            var store = storeProvider.getIfAvailable(
                    org.atmosphere.admin.workflow.InMemoryWorkflowStore::new);
            var controller = new org.atmosphere.admin.workflow.WorkflowController(
                    store, admin.authorizer(), admin.auditLog(), engine);
            admin.setWorkflowController(controller);
            logger.debug("Atmosphere Admin: Workflow controller wired (store={}, engine={})",
                    store.name(), engine.name());
            return controller;
        }

        /**
         * Eval run store: durable SQLite when {@code atmosphere.admin.evals.db}
         * points at a database file, bounded in-memory otherwise (500 runs per
         * baseline, oldest evicted). A user-defined
         * {@link org.atmosphere.admin.evals.EvalRunStore} bean still wins.
         * Fail-fast: a configured path with no SQLite driver aborts startup
         * rather than silently falling back to in-memory.
         */
        @Bean
        @ConditionalOnMissingBean(org.atmosphere.admin.evals.EvalRunStore.class)
        org.atmosphere.admin.evals.EvalRunStore atmosphereAdminEvalRunStore(
                org.springframework.core.env.Environment env) {
            var db = env.getProperty("atmosphere.admin.evals.db", "");
            if (!db.isBlank()) {
                return new org.atmosphere.admin.evals.SqliteEvalRunStore(java.nio.file.Path.of(db));
            }
            return new org.atmosphere.admin.evals.InMemoryEvalRunStore();
        }

        /**
         * Eval dataset store: same selection rule as
         * {@link #atmosphereAdminEvalRunStore} — SQLite (sharing the
         * {@code atmosphere.admin.evals.db} file) when configured, bounded
         * in-memory otherwise.
         */
        @Bean
        @ConditionalOnMissingBean(org.atmosphere.admin.evals.EvalDatasetStore.class)
        org.atmosphere.admin.evals.EvalDatasetStore atmosphereAdminEvalDatasetStore(
                org.springframework.core.env.Environment env) {
            var db = env.getProperty("atmosphere.admin.evals.db", "");
            if (!db.isBlank()) {
                return new org.atmosphere.admin.evals.SqliteEvalDatasetStore(java.nio.file.Path.of(db));
            }
            return new org.atmosphere.admin.evals.InMemoryEvalDatasetStore();
        }

        /**
         * Wires the eval-dashboard controller backing the
         * {@code /api/admin/evals/*} endpoints over the store beans above.
         * The dataset runner ({@code POST /api/admin/evals/run}) is picked up
         * when {@link EvalRunnerConfiguration} is active; without it the route
         * reports 503.
         */
        @Bean
        org.atmosphere.admin.evals.EvalController atmosphereAdminEvalController(
                AtmosphereAdmin admin,
                org.atmosphere.admin.evals.EvalRunStore store,
                org.atmosphere.admin.evals.EvalDatasetStore datasetStore,
                org.springframework.beans.factory.ObjectProvider<
                        org.atmosphere.coordinator.journal.CoordinationJournal> journalProvider,
                org.springframework.beans.factory.ObjectProvider<
                        org.atmosphere.admin.evals.SampledLiveScorer> liveScorerProvider,
                org.springframework.beans.factory.ObjectProvider<
                        org.atmosphere.admin.evals.EvalRunner> runnerProvider) {
            // Journaling is opt-in (NOOP by default) — promotion is reachable
            // but returns empty until an app registers a CoordinationJournal.
            var journal = journalProvider.getIfAvailable(
                    () -> org.atmosphere.coordinator.journal.CoordinationJournal.NOOP);
            // Online scoring is opt-in — an app supplies a SampledLiveScorer bean
            // (with its own LiveScorer judge) to enable it.
            var liveScorer = liveScorerProvider.getIfAvailable();
            var runner = runnerProvider.getIfAvailable();
            var controller = new org.atmosphere.admin.evals.EvalController(
                    store, datasetStore, journal, liveScorer, runner,
                    admin.authorizer(), admin.auditLog());
            admin.setEvalController(controller);
            logger.debug("Atmosphere Admin: Eval controller wired (store={}, dataset={}, "
                            + "liveScoring={}, runner={})",
                    store.name(), datasetStore.name(), liveScorer != null, runner != null);
            return controller;
        }

    }

    /**
     * Wires the eval dataset runner behind {@code POST /api/admin/evals/run}.
     * Requires the AI runtime SPI (target + judge execution) and
     * {@code atmosphere-ai-test} (the {@code LlmJudge} the shipped
     * {@link org.atmosphere.admin.evals.LlmJudgeLiveScorer} bridges to); when
     * either is absent the bean stays out and the route reports 503 —
     * advertised state matches wired state.
     *
     * <p>Tunables ({@code atmosphere.admin.evals.runner.*}): {@code judge-model}
     * (default: the active runtime's default model), {@code pass-threshold}
     * (aggregate + rubric bar, default 0.7), {@code case-timeout-ms} (default
     * 30s), {@code max-concurrency} (virtual-thread bound, default 4).</p>
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = {"org.atmosphere.coordinator.fleet.AgentFleet",
            "org.atmosphere.ai.AgentRuntimeResolver", "org.atmosphere.ai.test.LlmJudge"})
    static class EvalRunnerConfiguration {

        @Bean
        org.atmosphere.admin.evals.EvalRunner atmosphereAdminEvalRunner(
                org.atmosphere.admin.evals.EvalDatasetStore datasetStore,
                org.atmosphere.admin.evals.EvalRunStore runStore,
                org.springframework.core.env.Environment env,
                org.springframework.beans.factory.ObjectProvider<
                        org.atmosphere.cpr.AtmosphereFramework> frameworkProvider) {
            var defaultJudgeModel = env.getProperty("atmosphere.admin.evals.runner.judge-model", "");
            var threshold = env.getProperty(
                    "atmosphere.admin.evals.runner.pass-threshold", Double.class, 0.7);
            var timeoutMs = env.getProperty(
                    "atmosphere.admin.evals.runner.case-timeout-ms", Long.class, 30_000L);
            var concurrency = env.getProperty(
                    "atmosphere.admin.evals.runner.max-concurrency", Integer.class, 4);
            java.util.function.Function<String, org.atmosphere.admin.evals.EvalRunner.CaseScorer>
                    scorerFactory = judgeModel -> {
                        var model = judgeModel == null || judgeModel.isBlank()
                                ? defaultJudgeModel : judgeModel;
                        var judge = new org.atmosphere.ai.test.LlmJudge(
                                aiEnvironment(frameworkProvider).runtimes().resolve(), model);
                        return new org.atmosphere.admin.evals.LlmJudgeLiveScorer(judge, threshold);
                    };
            logger.debug("Atmosphere Admin: Eval runner wired (concurrency={}, caseTimeoutMs={}, "
                    + "passThreshold={})", concurrency, timeoutMs, threshold);
            var runner = new org.atmosphere.admin.evals.EvalRunner(
                    () -> aiEnvironment(frameworkProvider).runtimes().resolve(), scorerFactory,
                    datasetStore, runStore, concurrency,
                    java.time.Duration.ofMillis(timeoutMs), threshold);
            // Route dataset replays through the durable batch surface whenever
            // it is live. Resolved per run (not at bean creation) because the
            // batch executor only exists once atmosphere.ai.batch.enabled is
            // on AND an @Agent / @AiEndpoint has registered — runtime truth,
            // never classpath or config intent (Correctness Invariant #5).
            runner.setBatchExecutorSupplier(() -> {
                var framework = frameworkProvider.getIfAvailable();
                return framework == null ? null
                        : org.atmosphere.ai.batch.BatchServingRegistrar.executor(framework)
                                .orElse(null);
            });
            return runner;
        }

        /**
         * The AI environment of this context's framework, else
         * {@link org.atmosphere.ai.AiEnvironment#current()}.
         */
        private static org.atmosphere.ai.AiEnvironment aiEnvironment(
                org.springframework.beans.factory.ObjectProvider<
                        org.atmosphere.cpr.AtmosphereFramework> frameworkProvider) {
            var framework = frameworkProvider.getIfAvailable();
            return framework != null
                    ? org.atmosphere.ai.AiEnvironment.find(framework.getAtmosphereConfig())
                            .orElseGet(org.atmosphere.ai.AiEnvironment::current)
                    : org.atmosphere.ai.AiEnvironment.current();
        }
    }
}
