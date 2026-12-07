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

import org.atmosphere.ai.cost.CostAccountant;
import org.atmosphere.ai.guardrails.PiiRedactionGuardrail;
import org.atmosphere.ai.resume.InMemoryRunJournal;
import org.atmosphere.checkpoint.SqliteRunJournal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Parity for the non-routing AI beans on the <strong>Spring Boot 3</strong>
 * starter: opt-in guardrails, the cost-accountant installer, and the
 * crash-durable run-registry installer. Mirrors the SB4 starter's AI
 * auto-configuration so an SB3 deployment is no longer missing these AI beans.
 */
class AtmosphereAiBeansAutoConfigurationTest {

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtmosphereAutoConfiguration.class,
                    AtmosphereAiAutoConfiguration.class))
            .withPropertyValues("atmosphere.ai.mode=fake", "atmosphere.ai.model=llama3.2");

    @Test
    void piiGuardrailOffByDefault() {
        contextRunner.run(context ->
                assertThat(context).doesNotHaveBean(PiiRedactionGuardrail.class));
    }

    @Test
    void piiGuardrailWiredWhenEnabled() {
        contextRunner
                .withPropertyValues("atmosphere.ai.guardrails.pii.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(PiiRedactionGuardrail.class);
                    // The stream-path complement is wired under the same flag.
                    assertThat(context).hasSingleBean(org.atmosphere.ai.filter.PiiRedactionFilter.class);
                });
    }

    @Test
    void costAccountantInstallerIsNoopByDefault() {
        contextRunner.run(context -> {
            var installer = context.getBean(
                    AtmosphereAiAutoConfiguration.CostAccountantInstaller.class);
            assertThat(installer.source()).contains("NOOP");
            assertThat(installer.accountant()).isSameAs(CostAccountant.NOOP);
        });
    }

    @Test
    void costAccountantInstallerPrefersUserBean() {
        contextRunner
                .withBean("userAccountant", CostAccountant.class,
                        AtmosphereAiBeansAutoConfigurationTest::userAccountant)
                .run(context -> {
                    var installer = context.getBean(
                            AtmosphereAiAutoConfiguration.CostAccountantInstaller.class);
                    assertThat(installer.source()).isEqualTo("user-bean");
                    assertThat(installer.accountant()).isNotSameAs(CostAccountant.NOOP);
                });
    }

    @Test
    void runRegistryInstallerOffByDefault() {
        contextRunner.run(context ->
                assertThat(context).doesNotHaveBean(
                        AtmosphereAiAutoConfiguration.RunRegistryInstaller.class));
    }

    @Test
    void runRegistryInstallerUsesSqliteJournalWhenEnabled(@TempDir Path tempDir) {
        // atmosphere-checkpoint + sqlite-jdbc are on the test classpath, so the
        // bundled default is the crash-durable SQLite run journal.
        contextRunner
                .withPropertyValues(
                        "atmosphere.ai.resume.durable.enabled=true",
                        "atmosphere.ai.resume.path=" + tempDir.resolve("run-journal.db"))
                .run(context -> {
                    var installer = context.getBean(
                            AtmosphereAiAutoConfiguration.RunRegistryInstaller.class);
                    assertThat(installer.journal()).isInstanceOf(SqliteRunJournal.class);
                    assertThat(installer.journal().durable())
                            .as("bundled SQLite run journal is crash-durable")
                            .isTrue();
                });
    }

    @Test
    void runRegistryInstallerHonorsMemoryOptOut() {
        contextRunner
                .withPropertyValues(
                        "atmosphere.ai.resume.durable.enabled=true",
                        "atmosphere.ai.resume.journal=memory")
                .run(context -> {
                    var installer = context.getBean(
                            AtmosphereAiAutoConfiguration.RunRegistryInstaller.class);
                    assertThat(installer.journal()).isInstanceOf(InMemoryRunJournal.class);
                    assertThat(installer.journal().durable())
                            .as("the in-memory opt-out must not advertise crash-durability")
                            .isFalse();
                });
    }

    /**
     * Two applications in one JVM each install their own journaled run
     * registry, and closing one leaves the other's in place: the registry used
     * to be one per JVM, replaced by the second installer and reset for every
     * application by the first context to close.
     */
    @Test
    void eachApplicationHasItsOwnRunRegistryAndClosingOneKeepsTheOther() {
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
            assertThat(org.atmosphere.ai.resume.RunRegistryHolder.installed())
                    .as("no application installs into the process default")
                    .isEmpty();
        });
    }

    /** The run registry of the application {@code context} serves. */
    private static org.atmosphere.ai.resume.RunRegistry registryOf(
            org.springframework.context.ApplicationContext context) {
        return org.atmosphere.ai.resume.RunRegistries.of(
                context.getBean(org.atmosphere.cpr.AtmosphereFramework.class).getAtmosphereConfig());
    }

    /** A distinct (non-NOOP) CostAccountant so the user-bean path is exercised. */
    private static CostAccountant userAccountant() {
        return (tenantId, usage, model) -> {
            // test double — records nothing
        };
    }
}
