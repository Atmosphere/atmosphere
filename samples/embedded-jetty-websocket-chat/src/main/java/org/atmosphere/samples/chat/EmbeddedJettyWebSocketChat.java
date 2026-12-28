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
package org.atmosphere.samples.chat;

import jakarta.servlet.DispatcherType;
import org.eclipse.jetty.ee10.servlet.DefaultServlet;
import org.eclipse.jetty.ee10.servlet.FilterHolder;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.ee10.websocket.jakarta.server.config.JakartaWebSocketServletContainerInitializer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.resource.ResourceFactory;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereServlet;
import org.atmosphere.util.ConsoleHeadersFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumSet;

public class EmbeddedJettyWebSocketChat {
    private static final Logger log = LoggerFactory.getLogger(EmbeddedJettyWebSocketChat.class);

    public static void main(String[] args) throws Exception {
        new EmbeddedJettyWebSocketChat().run();
    }

    private void run() throws Exception {
        Server server = new Server();
        ServerConnector connector = new ServerConnector(server);
        // Honor the SERVER_PORT env var (the convention the Spring Boot samples
        // use), then the -Dserver.port system property, then the default.
        String envPort = System.getenv("SERVER_PORT");
        connector.setPort(envPort != null && !envPort.isBlank()
                ? Integer.parseInt(envPort.trim())
                : Integer.getInteger("server.port", 8080));
        server.addConnector(connector);

        ServletContextHandler context = new ServletContextHandler(ServletContextHandler.SESSIONS);
        context.setContextPath("/");
        // A plain ServletContextHandler (unlike a WAR's WebAppContext) does NOT hide the
        // reserved WEB-INF/META-INF directories, so the DefaultServlet below would happily
        // serve /WEB-INF/web.xml and the /META-INF/maven/**/pom.properties tree to any
        // unauthenticated client (broken access control + exact-version disclosure). Mark
        // them as protected targets so Jetty returns 404 for those paths.
        context.setProtectedTargets(new String[]{"/WEB-INF", "/META-INF"});

        // Use target/webapp first (contains all dependencies), fallback to src/main/webapp,
        // then classpath (fat JAR). Bind the ResourceFactory to the server's lifecycle so
        // the JAR mount is released on shutdown — ResourceFactory.root() is the JVM-scoped
        // singleton and logs "Leaked Mount" at startup when we pin a jar:!/webapp/ URL to it.
        var resourceFactory = ResourceFactory.of(server);
        Path resourceBasePath = Paths.get("target/webapp").toAbsolutePath();
        boolean filesystemMode = false;
        if (!Files.exists(resourceBasePath)) {
            resourceBasePath = Paths.get("src/main/webapp").toAbsolutePath();
        }
        if (Files.exists(resourceBasePath)) {
            context.setBaseResource(resourceFactory.newResource(resourceBasePath.toUri()));
            filesystemMode = true;
        } else {
            // Running from fat JAR — serve static files from classpath /webapp/
            var classpathResource = getClass().getClassLoader().getResource("webapp/");
            if (classpathResource != null) {
                context.setBaseResource(resourceFactory.newResource(classpathResource.toURI()));
            } else {
                log.error("webapp directory not found on filesystem or classpath");
                throw new IllegalStateException("No webapp directory found");
            }
        }

        // Console self-configuration endpoint — the bundled Atmosphere Console
        // (webapp/atmosphere/console, synced by scripts/sync-console-bundle.sh)
        // reads it to pick the broadcast dialect and the /chat endpoint.
        context.addServlet(new ServletHolder("console-info", ConsoleInfoServlet.class),
                "/api/console/info");

        // The Console page expects its Content-Security-Policy as a response
        // header, which a static file servlet does not send.
        var consoleHeaders = new FilterHolder(new ConsoleHeadersFilter());
        consoleHeaders.setAsyncSupported(true);
        context.addFilter(consoleHeaders, ConsoleHeadersFilter.URL_PATTERN, EnumSet.of(DispatcherType.REQUEST));

        // Add DefaultServlet to serve static content (/ redirects to /atmosphere/console/)
        ServletHolder defaultServlet = new ServletHolder("default", DefaultServlet.class);
        defaultServlet.setInitParameter("dirAllowed", "false");
        defaultServlet.setInitParameter("welcomeServlets", "true");
        defaultServlet.setInitParameter("redirectWelcome", "true");
        context.addServlet(defaultServlet, "/*");

        // Configure WebSocket FIRST - must be configured before AtmosphereServlet init
        JakartaWebSocketServletContainerInitializer.configure(context, (servletContext, serverContainer) -> {
            // ServerContainer is now available in ServletContext
            log.info("WebSocket ServerContainer configured: {}", serverContainer.getClass().getName());
        });

        // Add AtmosphereServlet - will auto-detect JSR356 support after WebSocket is configured  
        ServletHolder atmosphereServlet = new ServletHolder(AtmosphereServlet.class);
        atmosphereServlet.setInitParameter(ApplicationConfig.ANNOTATION_PACKAGE, "org.atmosphere.samples.chat");
        atmosphereServlet.setInitParameter(ApplicationConfig.WEBSOCKET_CONTENT_TYPE, "application/json");
        atmosphereServlet.setInitParameter(ApplicationConfig.WEBSOCKET_SUPPORT, "true");
        // Jetty closes a WebSocket that carried nothing for 30 s (its default idle timeout),
        // and the default server heartbeat is 60 s, so every idle chat dropped and
        // reconnected twice a minute. A heartbeat inside the idle window keeps it open.
        atmosphereServlet.setInitParameter(ApplicationConfig.HEARTBEAT_INTERVAL_IN_SECONDS, "20");
        atmosphereServlet.setInitOrder(1); // Load on startup AFTER WebSocket configured
        atmosphereServlet.setAsyncSupported(true);
        context.addServlet(atmosphereServlet, "/chat/*");

        server.setHandler(context);

        log.info("Resource base: {}", context.getBaseResource());
        if (context.getBaseResource() != null) {
            log.info("Resource base exists: {}", context.getBaseResource().exists());
            if (filesystemMode) {
                Path indexPath = resourceBasePath.resolve("index.html");
                if (Files.exists(indexPath)) {
                    log.info("index.html found at {}", indexPath);
                } else {
                    log.warn("index.html not found at {}", indexPath);
                }
            }
            // classpath mode serves from jar:.../webapp/; probing the filesystem path
            // would always miss and log a misleading WARN.
        } else {
            log.info("No file system resource base configured, using classpath only");
        }
        log.info("Default servlet path spec: /*");
        log.info("Atmosphere servlet path spec: /chat/*");
        log.info("WebSocket support added");

        server.start();
        log.info("Server started on port {}", connector.getPort());
        server.join();
    }
}