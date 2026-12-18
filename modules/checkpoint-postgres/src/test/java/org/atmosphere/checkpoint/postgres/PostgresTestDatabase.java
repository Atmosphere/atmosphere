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
package org.atmosphere.checkpoint.postgres;

import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * One PostgreSQL container for the effect journal tests of this JVM, each test
 * on tables of its own ({@link #freshPrefix()}).
 *
 * <p><b>Docker policy</b>, as {@code PgVectorBackendIntegrationTest}'s: the
 * tests are skipped when Docker is unavailable, but that is a hard failure
 * under {@code CI}, since a journal test that silently skips in the lane that
 * gates merges would read green while nothing had spoken to a database. The
 * probe retries for a while, so a Docker daemon still starting is not taken
 * for an absent one.</p>
 */
final class PostgresTestDatabase {

    private static final DockerImageName IMAGE = DockerImageName.parse("postgres:16-alpine");

    /** How long to keep probing for a Docker daemon before declaring it absent. */
    private static final Duration DOCKER_PROBE_TIMEOUT = Duration.ofSeconds(60);

    /** Gap between Docker probes. */
    private static final Duration DOCKER_PROBE_INTERVAL = Duration.ofSeconds(2);

    private static PostgreSQLContainer<?> container;
    private static DataSource dataSource;
    private static Boolean dockerAvailable;

    private PostgresTestDatabase() {
    }

    /**
     * The shared database, started on first use; the calling test is skipped
     * (or, under {@code CI}, fails) when Docker is unavailable. The container is
     * reaped with the JVM by Testcontainers.
     */
    static synchronized DataSource dataSource() {
        if (dataSource != null) {
            return dataSource;
        }
        if (dockerAvailable == null) {
            dockerAvailable = isDockerAvailable();
        }
        if (!dockerAvailable && isCi()) {
            throw new IllegalStateException("Docker is required for the PostgreSQL effect journal tests and CI "
                    + "is set. Skipping here would leave the journal's cross-node guarantees unproven while the "
                    + "lane reports green.");
        }
        assumeTrue(dockerAvailable, "Docker unavailable: skipping the PostgreSQL effect journal tests");
        container = new PostgreSQLContainer<>(IMAGE)
                .withDatabaseName("atmosphere_runs")
                .withUsername("atmosphere")
                .withPassword("atmosphere");
        container.start();
        var ds = new PGSimpleDataSource();
        ds.setUrl(container.getJdbcUrl());
        ds.setUser(container.getUsername());
        ds.setPassword(container.getPassword());
        dataSource = ds;
        return dataSource;
    }

    /** A table prefix no other test uses. */
    static String freshPrefix() {
        return "ej_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    static boolean isCi() {
        var ci = System.getenv("CI");
        return ci != null && !ci.isBlank() && !"false".equalsIgnoreCase(ci.trim());
    }

    static synchronized boolean dockerAvailable() {
        if (dockerAvailable == null) {
            dockerAvailable = isDockerAvailable();
        }
        return dockerAvailable;
    }

    private static boolean isDockerAvailable() {
        var deadline = System.nanoTime() + DOCKER_PROBE_TIMEOUT.toNanos();
        do {
            try {
                if (DockerClientFactory.instance().isDockerAvailable()) {
                    return true;
                }
            } catch (Exception e) {
                // Daemon not up yet (or not reachable). Retry until the window
                // closes; a genuinely Docker-less environment still fails below.
            }
            try {
                Thread.sleep(DOCKER_PROBE_INTERVAL.toMillis());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        } while (System.nanoTime() < deadline);
        return false;
    }
}
