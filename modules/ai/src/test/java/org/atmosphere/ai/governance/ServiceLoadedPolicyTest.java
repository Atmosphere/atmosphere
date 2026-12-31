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
        Files.writeString(file, Broken.class.getName() + "\norg.example.Missing\n" + Slots.class.getName() + "\n");
        services = new URLClassLoader(new URL[]{classPath.toUri().toURL()}, before);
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
        assertInstanceOf(PolicyAdmissionGate.Result.Denied.class,
                PolicyAdmissionGate.admitToolCall(framework, "search", Map.of()));

        PolicyAdmissionGate.postResponse(framework, request, "done");
        assertInstanceOf(PolicyAdmissionGate.Result.Admitted.class, PolicyAdmissionGate.admit(framework, request),
                "the response gives the slot back to the same policy");
    }

    /** Keeps state, as a rate limit or a kill switch does. */
    public static final class Slots implements GovernancePolicy {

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
            return limit.evaluate(context);
        }
    }

    /** Cannot be created. */
    public static final class Broken implements GovernancePolicy {

        public Broken() {
            throw new IllegalStateException("not configured");
        }

        @Override
        public String name() {
            return "broken";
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
