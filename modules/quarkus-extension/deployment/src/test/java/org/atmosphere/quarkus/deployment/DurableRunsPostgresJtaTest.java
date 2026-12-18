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
package org.atmosphere.quarkus.deployment;

import io.quarkus.arc.Arc;
import io.quarkus.maven.dependency.ArtifactDependency;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

import org.atmosphere.ai.resume.DetachedEffectJournal;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.checkpoint.postgres.PostgresEffectJournal;
import org.atmosphere.quarkus.runtime.AtmosphereDurableRunsProducer;
import org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code quarkus.atmosphere.durable-runs.journal=postgres} over an Agroal
 * datasource under Narayana JTA, against a real PostgreSQL in a container:
 * the journal opens over the default datasource, and an
 * effect recorded from a thread inside a JTA transaction is committed when the
 * effect happens, whatever the transaction does after. Agroal enlists a
 * connection in the transaction of the thread using it; the producer runs the
 * journal's calls on threads of their own so it never is.
 *
 * <p><b>Docker policy</b>, as the journal's own tests: skipped when Docker is
 * unavailable, a hard failure under {@code CI}.</p>
 */
public class DurableRunsPostgresJtaTest {

    private static final String QUARKUS_VERSION = System.getProperty("quarkus.version", "3.39.5");

    private static final PostgreSQLContainer<?> DATABASE = database();

    private static PostgreSQLContainer<?> database() {
        var docker = false;
        try {
            docker = DockerClientFactory.instance().isDockerAvailable();
        } catch (RuntimeException e) {
            // No Docker: decided below.
        }
        var ci = System.getenv("CI");
        if (!docker && ci != null && !ci.isBlank() && !"false".equalsIgnoreCase(ci.trim())) {
            throw new IllegalStateException("Docker is required for the PostgreSQL journal tests and CI is set");
        }
        if (!docker) {
            return null;
        }
        var container = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withDatabaseName("atmosphere_runs")
                .withUsername("atmosphere")
                .withPassword("atmosphere");
        container.start();
        return container;
    }

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .setForcedDependencies(List.of(
                    new ArtifactDependency("io.quarkus", "quarkus-agroal-deployment", null, "jar", QUARKUS_VERSION),
                    new ArtifactDependency("io.quarkus", "quarkus-jdbc-postgresql-deployment", null, "jar",
                            QUARKUS_VERSION),
                    new ArtifactDependency("io.quarkus", "quarkus-narayana-jta-deployment", null, "jar",
                            QUARKUS_VERSION)))
            .withApplicationRoot(jar -> jar.addClasses(DurableRunsPostgresJtaTest.class))
            .overrideConfigKey("quarkus.atmosphere.packages", "org.atmosphere.quarkus.deployment")
            .overrideConfigKey("quarkus.http.test-port", "0")
            .overrideConfigKey("quarkus.datasource.db-kind", "postgresql")
            .overrideConfigKey("quarkus.datasource.devservices.enabled", "false")
            .overrideConfigKey("quarkus.datasource.jdbc.url",
                    DATABASE != null ? DATABASE.getJdbcUrl() : "jdbc:postgresql://localhost:1/none")
            .overrideConfigKey("quarkus.datasource.username", DATABASE != null ? DATABASE.getUsername() : "none")
            .overrideConfigKey("quarkus.datasource.password", DATABASE != null ? DATABASE.getPassword() : "none")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.enabled", String.valueOf(DATABASE != null))
            .overrideConfigKey("quarkus.atmosphere.durable-runs.journal", "postgres")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.path",
                    Path.of(System.getProperty("java.io.tmpdir"), "atmosphere-durable-runs-quarkus-jta-test.db")
                            .toString());

    @Inject
    AtmosphereDurableRunsProducer producer;

    @Test
    public void anEffectRecordedInsideARolledBackTransactionStaysRecorded() throws Exception {
        assumeTrue(DATABASE != null, "Docker unavailable: skipping the PostgreSQL journal test");
        assertTrue(producer.installed(), "the producer installed the durable-run spine");
        var framework = LazyAtmosphereConfigurator.getFramework();
        var spine = framework != null
                ? DurableRuns.of(framework.getAtmosphereConfig()).spine()
                : org.atmosphere.ai.resume.DurableRunSpineHolder.get();
        var journal = assertInstanceOf(DetachedEffectJournal.class, spine.journal(),
                "the PostgreSQL journal's calls run on threads of their own");
        assertInstanceOf(PostgresEffectJournal.class, journal.journal());

        // The transaction manager through reflection: jakarta.transaction is on
        // this application's classpath only, not on this module's.
        var managerType = Class.forName("jakarta.transaction.TransactionManager", true,
                Thread.currentThread().getContextClassLoader());
        var manager = Arc.container().instance(managerType).get();
        managerType.getMethod("begin").invoke(manager);
        try {
            journal.appendPending("run-tx", EffectKind.TOOL_CALL, "k", "digest");
            journal.commit("run-tx", "k", "charged");
        } finally {
            managerType.getMethod("rollback").invoke(manager);
        }
        assertEquals("charged", journal.lookupCommitted("run-tx", "k").orElseThrow().resultPayload(),
                "the effect happened: the application's rollback must not erase its record");
        journal.removeRun("run-tx");
    }
}
