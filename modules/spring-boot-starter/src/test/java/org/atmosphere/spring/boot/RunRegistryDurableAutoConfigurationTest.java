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

import org.atmosphere.ai.resume.InMemoryRunJournal;
import org.atmosphere.ai.resume.RunEvent;
import org.atmosphere.ai.resume.RunJournal;
import org.atmosphere.ai.resume.RunRegistryHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the opt-in crash-durable run-resume wiring (P2.21): off by default;
 * when enabled, installs a journal-backed {@code RunRegistry} into the holder.
 * The bundled default is the crash-durable SQLite journal when the checkpoint
 * module <em>and</em> the SQLite driver are present; {@code journal=memory}
 * opts back to the in-memory journal, and a supplied durable {@link RunJournal}
 * bean always wins. This starter's test classpath deliberately omits the SQLite
 * driver (its bundled-store paths supply their own beans), so the SQLite default
 * is pinned in the SB3 starter test that ships the driver — here the in-memory
 * opt-out and the user-bean path are pinned.
 */
class RunRegistryDurableAutoConfigurationTest {

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtmosphereAutoConfiguration.class,
                    AtmosphereAiAutoConfiguration.class));

    @BeforeEach
    @AfterEach
    void resetHolder() {
        RunRegistryHolder.reset();
    }

    /**
     * Two applications in one JVM each install their own journaled registry,
     * and closing one leaves the other's in place. The registry used to be one
     * per JVM: the second installer replaced the first's, and the first context
     * to close reset it for every application still running, dropping its runs.
     */
    @Test
    void eachApplicationHasItsOwnRegistryAndClosingOneKeepsTheOther() {
        var durable = contextRunner.withPropertyValues(
                "atmosphere.ai.resume.durable.enabled=true",
                "atmosphere.ai.resume.journal=memory");
        durable.run(first -> {
            var firstRegistry = registryOf(first);
            durable.run(second -> assertThat(registryOf(second))
                    .as("the second application installs its own registry")
                    .isNotSameAs(firstRegistry));
            assertThat(registryOf(first))
                    .as("closing the second application leaves the first's registry in place")
                    .isSameAs(firstRegistry);
            assertThat(firstRegistry.journal()).isInstanceOf(InMemoryRunJournal.class);
            assertThat(RunRegistryHolder.get().journal())
                    .as("no application installs into the process default")
                    .isSameAs(RunJournal.NOOP);
        });
    }

    @Test
    void offByDefaultLeavesHolderWithNoopJournal() {
        contextRunner.run(context -> {
            assertThat(context).doesNotHaveBean(AtmosphereAiAutoConfiguration.RunRegistryInstaller.class);
            assertThat(registryOf(context).journal())
                    .as("no installer means the default in-memory (NOOP-journal) registry")
                    .isSameAs(RunJournal.NOOP);
        });
    }

    @Test
    void enabledWithMemoryBackendInstallsInMemoryNonDurable() {
        contextRunner
                .withPropertyValues(
                        "atmosphere.ai.resume.durable.enabled=true",
                        "atmosphere.ai.resume.journal=memory")
                .run(context -> {
                    assertThat(context).hasSingleBean(AtmosphereAiAutoConfiguration.RunRegistryInstaller.class);
                    var journal = registryOf(context).journal();
                    assertThat(journal).isInstanceOf(InMemoryRunJournal.class);
                    assertThat(journal.durable())
                            .as("the in-memory opt-out must not advertise crash-durability")
                            .isFalse();
                });
    }

    @Test
    void enabledWithDurableJournalBeanInstallsIt() {
        var durable = new RecordingDurableJournal();
        contextRunner
                .withBean(RunJournal.class, () -> durable)
                .withPropertyValues("atmosphere.ai.resume.durable.enabled=true")
                .run(context -> {
                    var journal = registryOf(context).journal();
                    assertThat(journal)
                            .as("a supplied durable journal bean is installed onto the live registry")
                            .isSameAs(durable);
                    assertThat(journal.durable()).isTrue();
                });
    }

    /** Minimal durable-reporting journal so the test can assert the durable path. */
    private static final class RecordingDurableJournal implements RunJournal {
        @Override
        public void recordRun(RunRecord run) {
            // no-op
        }

        @Override
        public void appendEvent(String runId, RunEvent event) {
            // no-op
        }

        @Override
        public void removeRun(String runId) {
            // no-op
        }

        @Override
        public List<RunRecord> loadAll() {
            return List.of();
        }

        @Override
        public List<RunEvent> loadEvents(String runId) {
            return List.of();
        }

        @Override
        public boolean durable() {
            return true;
        }
    }

    /** The run registry of the application {@code context} serves. */
    private static org.atmosphere.ai.resume.RunRegistry registryOf(
            org.springframework.context.ApplicationContext context) {
        return org.atmosphere.ai.resume.RunRegistries.of(
                context.getBean(org.atmosphere.cpr.AtmosphereFramework.class).getAtmosphereConfig());
    }
}
