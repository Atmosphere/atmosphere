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
