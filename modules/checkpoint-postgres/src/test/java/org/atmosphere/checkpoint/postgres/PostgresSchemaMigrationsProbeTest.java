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

import org.atmosphere.checkpoint.SchemaMigrations;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The legacy-adoption probe of {@link SchemaMigrations} on PostgreSQL, whose
 * metadata search takes {@code _} as a wildcard and spans every schema: a
 * fresh store is not taken for an unstamped one because a table of another
 * store matches its name as a pattern, or has its name in another schema.
 */
class PostgresSchemaMigrationsProbeTest {

    private static DataSource dataSource;

    @BeforeAll
    static void database() {
        dataSource = PostgresTestDatabase.dataSource();
    }

    /** Migrates {@code component}, whose one step creates its table; returns how many steps ran. */
    private static int migrate(Connection conn, String component) throws SQLException {
        var applied = new AtomicInteger();
        SchemaMigrations.migrate(conn, component, List.of(c -> {
            applied.incrementAndGet();
            try (var stmt = c.createStatement()) {
                stmt.execute("CREATE TABLE IF NOT EXISTS " + component + " (id VARCHAR PRIMARY KEY)");
            }
        }));
        return applied.get();
    }

    private static boolean exists(Connection conn, String schema, String table) throws SQLException {
        try (var ps = conn.prepareStatement("SELECT 1 FROM information_schema.tables "
                + "WHERE table_schema = ? AND table_name = ?")) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (var rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    @Test
    void aTableMatchingTheNameOnlyAsAPatternIsNotAdopted() throws SQLException {
        var base = PostgresTestDatabase.freshPrefix();
        var component = base + "_store";
        try (var conn = dataSource.getConnection()) {
            try (var stmt = conn.createStatement()) {
                // "_" matches any one character in a metadata search pattern.
                stmt.execute("CREATE TABLE " + base + "xstore (id VARCHAR PRIMARY KEY)");
            }
            assertEquals(1, migrate(conn, component), "a fresh store runs its first step");
            assertTrue(exists(conn, "public", component), "its table is created");
        }
    }

    @Test
    void aTableOfTheSameNameInAnotherSchemaIsNotAdopted() throws SQLException {
        var component = PostgresTestDatabase.freshPrefix() + "_store";
        var other = "other_" + PostgresTestDatabase.freshPrefix();
        try (var conn = dataSource.getConnection()) {
            try (var stmt = conn.createStatement()) {
                stmt.execute("CREATE SCHEMA " + other);
                stmt.execute("CREATE TABLE " + other + "." + component + " (id VARCHAR PRIMARY KEY)");
            }
            assertEquals(1, migrate(conn, component), "a fresh store in this schema runs its first step");
            assertTrue(exists(conn, "public", component), "its table is created in the connection's schema");
        }
    }

    @Test
    void anUnstampedStoreInTheConnectionsSchemaIsStillAdopted() throws SQLException {
        var component = PostgresTestDatabase.freshPrefix() + "_store";
        try (var conn = dataSource.getConnection()) {
            try (var stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE " + component + " (id VARCHAR PRIMARY KEY)");
            }
            assertEquals(0, migrate(conn, component), "its tables predate stamping: adopted, no step runs");
            assertEquals(1, SchemaMigrations.readVersion(conn, component));
        }
    }
}
