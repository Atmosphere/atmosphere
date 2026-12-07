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
package org.atmosphere.ai.resume;

import org.atmosphere.ai.ExecutionHandle;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each application has its own run registry: a run one application started is
 * not found under its id by another, the registry installed on one application
 * is that application's only, and its removal leaves a registry installed in
 * its place. The registry used to be one per JVM, so one application's reattach
 * could find another's run and the first application to shut down reset the
 * registry for every other.
 */
class RunRegistriesTest {

    private AtmosphereFramework first;
    private AtmosphereFramework second;

    @BeforeEach
    void setUp() {
        RunRegistryHolder.reset();
        first = new AtmosphereFramework();
        first.init();
        second = new AtmosphereFramework();
        second.init();
    }

    @AfterEach
    void tearDown() {
        if (!first.isDestroyed()) {
            first.destroy();
        }
        second.destroy();
        RunRegistryHolder.reset();
    }

    private static RunRegistry of(AtmosphereFramework framework) {
        return RunRegistries.of(framework.getAtmosphereConfig());
    }

    @Test
    void aRunIsFoundInItsOwnApplicationOnly() {
        var run = of(first).register("/chat", "alice", "s1", new ExecutionHandle.Settable(null));

        assertSame(of(first), of(first), "one registry per application");
        assertTrue(of(first).lookup(run.runId()).isPresent());
        assertTrue(of(second).lookup(run.runId()).isEmpty(),
                "another application's reattach does not find this run by its id");
        assertTrue(RunRegistryHolder.get().lookup(run.runId()).isEmpty(), "nor does the process default");
    }

    @Test
    void anInstalledRegistryIsItsApplicationsOnlyAndItsRemovalKeepsAReplacement() {
        var journaled = new RunRegistry();
        var replacement = new RunRegistry();
        RunRegistries.install(first.getAtmosphereConfig(), journaled);

        assertSame(journaled, of(first));
        assertNotSame(journaled, of(second), "the other application keeps its own");

        RunRegistries.install(first.getAtmosphereConfig(), replacement);
        assertFalse(RunRegistries.uninstall(first.getAtmosphereConfig(), journaled),
                "a registry installed in its place stays");
        assertSame(replacement, of(first));
        assertTrue(RunRegistries.uninstall(first.getAtmosphereConfig(), replacement));
        assertNotSame(replacement, of(first), "the application is back on its own registry");
    }

    @Test
    void aRegistryInstalledAsTheProcessDefaultServesEveryApplication() {
        var processDefault = new RunRegistry();
        RunRegistryHolder.install(processDefault);

        assertSame(processDefault, of(first), "code with no application can install one every application uses");
        assertSame(processDefault, of(second));
    }

    @Test
    void aDestroyedApplicationUsesTheProcessDefault() {
        first.destroy();

        assertSame(RunRegistryHolder.get(), of(first));
    }

    @Test
    void aDepartedClientIsForgottenInEveryApplicationsRegistry() {
        var firstBuffer = org.mockito.Mockito.spy(new RunEventReplayBuffer());
        var secondBuffer = org.mockito.Mockito.spy(new RunEventReplayBuffer());
        of(first).register("/chat", "alice", "s1", new ExecutionHandle.Settable(null), firstBuffer, null);
        of(second).register("/chat", "bob", "s2", new ExecutionHandle.Settable(null), secondBuffer, null);

        RunRegistries.forEachLive(registry -> registry.forgetConsumer("client-1"));

        org.mockito.Mockito.verify(firstBuffer).forget("client-1");
        org.mockito.Mockito.verify(secondBuffer).forget("client-1");
    }
}
