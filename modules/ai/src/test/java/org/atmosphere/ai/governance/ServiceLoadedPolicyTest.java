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
package org.atmosphere.ai.governance;

import org.atmosphere.ai.AiRequest;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Policies registered in {@code META-INF/services}, with a real framework and class path. */
class ServiceLoadedPolicyTest {

    @TempDir
    Path classPath;

    private final ClassLoader before = Thread.currentThread().getContextClassLoader();
    private URLClassLoader services;
    private final AtmosphereFramework framework = new AtmosphereFramework();

    @BeforeEach
    void register() throws Exception {
        var file = classPath.resolve("META-INF/services/" + GovernancePolicy.class.getName());
        Files.createDirectories(file.getParent());
        Files.writeString(file, Broken.class.getName() + "\norg.example.Missing\n" + Nameless.class.getName() + "\n"
                + Unlinkable.class.getName() + "\n" + Slots.class.getName() + "\n");
        services = new URLClassLoader(new URL[]{classPath.toUri().toURL()}, before) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals(Unlinkable.class.getName())) {
                    throw new NoClassDefFoundError("a missing library");
                }
                return super.loadClass(name, resolve);
            }
        };
        Thread.currentThread().setContextClassLoader(services);
    }

    @AfterEach
    void restore() throws Exception {
        Thread.currentThread().setContextClassLoader(before);
        services.close();
        framework.destroy();
    }

    @Test
    void anApplicationHasOneInstance() {
        var installed = GovernancePolicies.installed(framework);
        assertEquals(List.of("slots"), installed.stream().map(GovernancePolicy::name).toList(),
                "one that cannot be created does not hide the next");
        assertSame(installed.getFirst(), GovernancePolicies.installed(framework).getFirst());

        var other = new AtmosphereFramework();
        try {
            assertNotSame(installed.getFirst(), GovernancePolicies.installed(other).getFirst());
        } finally {
            other.destroy();
        }
    }

    @Test
    void theFirstLookupMayComeFromAThreadThatDoesNotSeeTheApplication() {
        assertEquals(List.of("slots"), names(services, ClassLoader.getPlatformClassLoader()));
    }

    /** As when the container is embedded by an application that has a loader of its own. */
    @Test
    void theContainersLoaderMayNotSeeTheApplication() throws Exception {
        var urls = new URL[]{classPath.toUri().toURL(),
                GovernancePolicies.class.getProtectionDomain().getCodeSource().getLocation(),
                Slots.class.getProtectionDomain().getCodeSource().getLocation()};
        var container = new ClassLoader(ClassLoader.getPlatformClassLoader()) { };
        var context = org.mockito.Mockito.mock(jakarta.servlet.ServletContext.class);
        org.mockito.Mockito.when(context.getClassLoader()).thenReturn(container);
        var embedding = new AtmosphereFramework() {
            @Override
            public jakarta.servlet.ServletContext getServletContext() {
                return context;
            }
        };
        try (var own = new URLClassLoader(urls, before) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith("org.atmosphere.ai.")) {
                    return super.loadClass(name, resolve);
                }
                var loaded = findLoadedClass(name);
                return loaded != null ? loaded : findClass(name);
            }
        }) {
            Thread.currentThread().setContextClassLoader(own);
            var found = (List<?>) own.loadClass(GovernancePolicies.class.getName())
                    .getMethod("installed", AtmosphereFramework.class).invoke(null, embedding);
            assertEquals(List.of(Unlinkable.class.getName(), Slots.class.getName()), found.stream().map(p -> p.getClass().getName()).toList());
        } finally {
            embedding.destroy();
        }
    }

    @Test
    void aThreadOfAnotherApplicationDoesNotBringItsPolicies() {
        assertEquals(List.of(), names(before, new ClassLoader(null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                return services.loadClass(name);
            }

            @Override
            protected java.util.Enumeration<URL> findResources(String name) throws java.io.IOException {
                return services.getResources(name);
            }
        }));
    }

    @Test
    void aThreadWhoseLoaderExtendsTheApplicationsAddsItsOwn() {
        assertEquals(List.of("slots"), names(before, services));
        int created = Slots.CREATED.get();
        try (var child = new URLClassLoader(new URL[0], services)) {
            assertEquals(List.of("slots"), names(services, child));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        assertEquals(created + 1, Slots.CREATED.get(), "one seen from both loaders is created once");
    }

    /** What a new application finds when a thread with that loader is the first to ask. */
    private static List<String> names(ClassLoader application, ClassLoader thread) {
        var context = org.mockito.Mockito.mock(jakarta.servlet.ServletContext.class);
        org.mockito.Mockito.when(context.getClassLoader()).thenReturn(application);
        var framework = new AtmosphereFramework() {
            @Override
            public jakarta.servlet.ServletContext getServletContext() {
                return context;
            }
        };
        try {
            Thread.currentThread().setContextClassLoader(thread);
            return GovernancePolicies.installed(framework).stream().map(GovernancePolicy::name).toList();
        } finally {
            framework.destroy();
        }
    }

    @Test
    void aPolicyPublishedLaterIsAdded() {
        GovernancePolicies.installed(framework);
        framework.getAtmosphereConfig().properties()
                .put(GovernancePolicy.POLICIES_PROPERTY, List.of(new DenyListPolicy("words", "forbidden")));
        assertEquals(List.of("slots", "words"),
                GovernancePolicies.installed(framework).stream().map(GovernancePolicy::name).toList());
    }

    @Test
    void theGateAppliesItToRequestsAndToolCalls() {
        var request = new AiRequest("hi");
        assertInstanceOf(PolicyAdmissionGate.Result.Admitted.class, PolicyAdmissionGate.admit(framework, request));
        var denied = assertInstanceOf(PolicyAdmissionGate.Result.Denied.class,
                PolicyAdmissionGate.admit(framework, request), "its only slot is taken");
        assertEquals("slots", denied.policyName());
        for (int i = 0; i < 3; i++) {
            assertInstanceOf(PolicyAdmissionGate.Result.Admitted.class,
                    PolicyAdmissionGate.admitToolCall(framework, "search", Map.of()), "a tool call is not a turn");
        }
        assertInstanceOf(PolicyAdmissionGate.Result.Denied.class,
                PolicyAdmissionGate.admitToolCall(framework, "forbidden", Map.of()));

        PolicyAdmissionGate.postResponse(framework, request, "done");
        assertInstanceOf(PolicyAdmissionGate.Result.Admitted.class, PolicyAdmissionGate.admit(framework, request),
                "the response gives the slot back to the same policy");
    }

    /** Keeps state, as a rate limit or a kill switch does. */
    public static final class Slots implements GovernancePolicy {
        static final java.util.concurrent.atomic.AtomicInteger CREATED = new java.util.concurrent.atomic.AtomicInteger();

        public Slots() {
            CREATED.incrementAndGet();
        }

        private final GovernancePolicy limit = new ConcurrencyLimitPolicy("slots", 1);

        @Override
        public String name() {
            return limit.name();
        }

        @Override
        public String source() {
            return limit.source();
        }

        @Override
        public String version() {
            return limit.version();
        }

        @Override
        public PolicyDecision evaluate(PolicyContext context) {
            if (context.request().message().equals("call_tool:forbidden")) {
                return PolicyDecision.deny("this tool");
            }
            return limit.evaluate(context);
        }
    }

    /** Cannot say its name. */
    public static final class Nameless extends Named {
        @Override
        public String name() {
            throw new IllegalStateException("no name");
        }
    }

    /** Lacks a library. */
    public static final class Unlinkable extends Named {
    }

    /** Cannot be created. */
    public static final class Broken extends Named {

        public Broken() {
            throw new IllegalStateException("not configured");
        }
    }

    /** Admits everything. */
    public abstract static class Named implements GovernancePolicy {

        @Override
        public String name() {
            return getClass().getSimpleName();
        }

        @Override
        public String source() {
            return "code:broken";
        }

        @Override
        public String version() {
            return "1";
        }

        @Override
        public PolicyDecision evaluate(PolicyContext context) {
            return PolicyDecision.admit();
        }
    }
}
