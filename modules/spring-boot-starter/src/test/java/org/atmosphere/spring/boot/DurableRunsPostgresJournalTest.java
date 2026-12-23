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

import org.atmosphere.ai.resume.DurableRunScopeHolder;
import org.atmosphere.ai.resume.DurableRunSpineHolder;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.checkpoint.postgres.PostgresEffectJournal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code atmosphere.durable-runs.journal=postgres} against a real PostgreSQL:
 * the application opens the shared journal over its {@code DataSource}, a pool
 * of one connection here, which every journal operation hands back as it got
 * it (auto-commit and isolation level as the pool set them, never leaked);
 * the node announces itself while it runs and withdraws as it shuts down, the
 * pool outliving the installer even when created after it.
 *
 * <p><b>Docker policy</b>, as the journal's own tests: skipped when Docker is
 * unavailable, a hard failure under {@code CI}.</p>
 */
class DurableRunsPostgresJournalTest {

    private static PostgreSQLContainer<?> container;

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtmosphereAutoConfiguration.class,
                    AtmosphereAiAutoConfiguration.class));

    @TempDir
    Path tmp;

    @BeforeAll
    static void database() {
        var docker = dockerAvailable();
        var ci = System.getenv("CI");
        if (!docker && ci != null && !ci.isBlank() && !"false".equalsIgnoreCase(ci.trim())) {
            throw new IllegalStateException("Docker is required for the PostgreSQL journal tests and CI is set");
        }
        assumeTrue(docker, "Docker unavailable: skipping the PostgreSQL journal tests");
        container = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withDatabaseName("atmosphere_runs")
                .withUsername("atmosphere")
                .withPassword("atmosphere");
        container.start();
    }

    private static boolean dockerAvailable() {
        var deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        do {
            try {
                if (DockerClientFactory.instance().isDockerAvailable()) {
                    return true;
                }
            } catch (RuntimeException e) {
                // Not up yet: probe again until the window closes.
            }
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        } while (System.nanoTime() < deadline);
        return false;
    }

    @BeforeEach
    @AfterEach
    void reset() throws SQLException {
        DurableRunSpineHolder.reset();
        DurableRunScopeHolder.clear();
        if (container != null) {
            try (var conn = physical(); var stmt = conn.createStatement()) {
                // Each test starts on an empty database.
                stmt.execute("DROP SCHEMA public CASCADE");
                stmt.execute("CREATE SCHEMA public");
            }
        }
    }

    private static Connection physical() throws SQLException {
        var ds = new PGSimpleDataSource();
        ds.setUrl(container.getJdbcUrl());
        ds.setUser(container.getUsername());
        ds.setPassword(container.getPassword());
        return ds.getConnection();
    }

    /** How many nodes are alive in the default tables now. */
    private static int liveNodes() throws SQLException {
        try (var conn = physical(); var stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT COUNT(*) FROM effect_journal_node")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    @Test
    void theApplicationOpensTheSharedJournalAndHandsItsOnePooledConnectionBackAsItGotIt() throws Exception {
        try (var pool = new OneConnectionPool(physical())) {
            contextRunner
                    .withBean("dataSource", DataSource.class, () -> pool)
                    .withPropertyValues(
                            "atmosphere.durable-runs.enabled=true",
                            "atmosphere.durable-runs.journal=postgres",
                            "atmosphere.durable-runs.path=" + tmp.resolve("node.db"))
                    .run(context -> {
                        assertThat(context.getStartupFailure()).isNull();
                        var journal = context.getBean(AtmosphereAiAutoConfiguration.DurableRunSpineInstaller.class)
                                .resolvedJournal();
                        assertThat(journal).isInstanceOf(PostgresEffectJournal.class);
                        assertThat(journal.name()).isEqualTo("postgres");
                        assertThat(liveNodes()).as("the node announced itself").isEqualTo(1);

                        journal.appendPending("run-1", EffectKind.TOOL_CALL, "k1", "digest");
                        journal.commit("run-1", "k1", "{\"ok\":true}");
                        assertThat(journal.lookupCommitted("run-1", "k1")).isPresent();
                        assertThat(journal.claimLease("run-1", "node", Duration.ofMinutes(1))).isTrue();
                        journal.releaseLease("run-1", "node");

                        assertThat(pool.givenBack()).as("no connection leaked").isTrue();
                        assertThat(pool.physicalAutoCommit()).as("auto-commit as the pool set it").isFalse();
                        assertThat(pool.physicalIsolation()).as("isolation as the pool set it")
                                .isEqualTo(Connection.TRANSACTION_SERIALIZABLE);
                    });
            assertThat(liveNodes()).as("the node withdrew as it shut down").isZero();
            assertThat(pool.usedAfterClose.get()).isZero();
        }
    }

    @Test
    void aDataSourceCreatedAfterTheInstallerStillOutlivesIt() throws Exception {
        try (var pool = new OneConnectionPool(physical())) {
            contextRunner
                    // Lazy: created only when the installer reads it, after the installer itself.
                    .withBean("dataSource", DataSource.class, () -> pool, definition -> definition.setLazyInit(true))
                    .withPropertyValues(
                            "atmosphere.durable-runs.enabled=true",
                            "atmosphere.durable-runs.journal=postgres",
                            "atmosphere.durable-runs.path=" + tmp.resolve("node.db"))
                    .run(context -> {
                        assertThat(context.getStartupFailure()).isNull();
                        assertThat(liveNodes()).isEqualTo(1);
                        // Spring destroys a bean's dependents before it: the installer, which lets the
                        // node's leases and presence go through the journal, before the pool.
                        var installer = context.getBeanNamesForType(
                                AtmosphereAiAutoConfiguration.DurableRunSpineInstaller.class);
                        assertThat(installer).hasSize(1);
                        assertThat(context.getBeanFactory().getDependentBeans("dataSource"))
                                .as("the pool outlives the installer")
                                .contains(installer[0]);
                    });
            assertThat(pool.usedAfterClose.get()).as("the installer reached the database before the pool closed")
                    .isZero();
            assertThat(liveNodes()).as("the node withdrew as it shut down").isZero();
        }
    }

    /**
     * A pool of one connection, set as a pool might hand it out (auto-commit
     * off, serializable). A borrower waits for the connection, as from a
     * pool: one not given back within the wait is a leak. It closes (Spring
     * destroys it) without closing the physical connection, which the test
     * closes.
     */
    static final class OneConnectionPool implements DataSource, AutoCloseable,
            org.springframework.beans.factory.DisposableBean {
        private final Connection physical;
        private final Semaphore connection = new Semaphore(1);
        private volatile boolean closed;
        final AtomicInteger usedAfterClose = new AtomicInteger();

        OneConnectionPool(Connection physical) throws SQLException {
            this.physical = physical;
            physical.setAutoCommit(false);
            physical.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        }

        /** Borrows the connection as the journal would, so nothing else uses it meanwhile. */
        private <T> T borrowed(java.util.concurrent.Callable<T> read) throws Exception {
            if (!connection.tryAcquire(10, TimeUnit.SECONDS)) {
                throw new AssertionError("the pool's one connection was never given back: a connection leaked");
            }
            try {
                return read.call();
            } finally {
                connection.release();
            }
        }

        /** Whether the connection is given back now, within a pool's wait for it. */
        boolean givenBack() throws Exception {
            return borrowed(() -> true);
        }

        boolean physicalAutoCommit() throws Exception {
            return borrowed(physical::getAutoCommit);
        }

        int physicalIsolation() throws Exception {
            return borrowed(physical::getTransactionIsolation);
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (closed) {
                usedAfterClose.incrementAndGet();
                throw new SQLException("the pool is closed");
            }
            try {
                if (!connection.tryAcquire(10, TimeUnit.SECONDS)) {
                    throw new SQLException("the pool's one connection was never given back: a connection leaked");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("interrupted waiting for the pool's connection", e);
            }
            var open = new java.util.concurrent.atomic.AtomicBoolean(true);
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        if ("close".equals(method.getName())) {
                            // Back to the pool, as it is: what the journal left is what the next borrower gets.
                            if (open.compareAndSet(true, false)) {
                                connection.release();
                            }
                            return null;
                        }
                        if ("isClosed".equals(method.getName())) {
                            return !open.get();
                        }
                        try {
                            return method.invoke(physical, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return getConnection();
        }

        @Override
        public void destroy() {
            closed = true;
        }

        @Override
        public void close() throws SQLException {
            closed = true;
            if (physical.getAutoCommit()) {
                physical.close();
            } else {
                physical.rollback();
                physical.close();
            }
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
