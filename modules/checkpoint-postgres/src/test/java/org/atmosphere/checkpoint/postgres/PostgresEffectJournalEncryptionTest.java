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

import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.checkpoint.AesGcmCheckpointCipher;
import org.atmosphere.checkpoint.CheckpointCipher;
import org.atmosphere.checkpoint.SqliteEffectJournal;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Encryption at rest of the {@link PostgresEffectJournal} payload column, as
 * {@code SqliteEffectJournalEncryptionTest} pins it for the SQLite journal:
 * the database holds ciphertext, the journal reads plaintext back, a reopen
 * with the same key reads it, a row written in clear before the cipher was
 * installed still reads, a node with another key fails to open (two nodes
 * started at once with different keys included), a tampered payload fails the
 * read and a missing key fails the open instead of handing ciphertext back as
 * a payload, a node with no cipher fails the read and refuses to write a
 * payload once another node marked the database encrypted, and with no cipher
 * a payload that looks like ciphertext reads back as is.
 */
class PostgresEffectJournalEncryptionTest {

    private static final String SECRET = "{\"prompt\":\"my card is 4111-1111-1111-1111\"}";
    private static final String REASON = "tool failed: token sk-live-should-not-leak";

    private static DataSource dataSource;

    private String prefix;

    @BeforeAll
    static void database() {
        dataSource = PostgresTestDatabase.dataSource();
    }

    @BeforeEach
    void freshTables() {
        prefix = PostgresTestDatabase.freshPrefix();
    }

    private PostgresEffectJournal open(CheckpointCipher cipher) {
        return new PostgresEffectJournal(dataSource, prefix, 10, 10, Clock.systemUTC(), cipher);
    }

    private static CheckpointCipher newCipher() {
        var key = new byte[32];
        new SecureRandom().nextBytes(key);
        return AesGcmCheckpointCipher.fromBase64(Base64.getEncoder().encodeToString(key));
    }

    private String storedColumn(String runId, String key, String column) throws SQLException {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("SELECT " + column + " FROM " + prefix
                     + " WHERE run_id = ? AND idempotency_key = ?")) {
            ps.setString(1, runId);
            ps.setString(2, key);
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next(), "the row exists in the database");
                return rs.getString(1);
            }
        }
    }

    @Test
    void committedPayloadIsCiphertextInTheDatabaseAndPlaintextThroughTheJournal() throws Exception {
        var cipher = newCipher();
        var journal = open(cipher);
        assertTrue(journal.encryptsAtRest());
        journal.appendPending("r1", EffectKind.PROMPT_INPUT, "k-seed", "digest");
        journal.commit("r1", "k-seed", SECRET);

        var stored = storedColumn("r1", "k-seed", "result_payload");
        assertNotNull(stored);
        assertTrue(stored.startsWith(AesGcmCheckpointCipher.PREFIX), "the cipher envelope: " + stored);
        assertFalse(stored.contains("4111"), "the plaintext must not be in the database");
        assertEquals("digest", storedColumn("r1", "k-seed", "request_digest"),
                "the request digest (a hash) is stored as is");
        assertEquals(SECRET, journal.lookupCommitted("r1", "k-seed").orElseThrow().resultPayload());
        assertEquals(SECRET, journal.fold("r1").get(0).resultPayload());

        assertEquals(SECRET, open(cipher).lookupCommitted("r1", "k-seed").orElseThrow().resultPayload(),
                "another node with the same key reads the payload");
    }

    @Test
    void failureReasonAndConditionalCommitsAreEncryptedToo() throws Exception {
        var journal = open(newCipher());
        journal.appendPending("r1", EffectKind.TOOL_CALL, "k-tool", "digest");
        journal.markFailed("r1", "k-tool", REASON);
        var stored = storedColumn("r1", "k-tool", "result_payload");
        assertTrue(stored.startsWith(AesGcmCheckpointCipher.PREFIX), stored);
        assertFalse(stored.contains("sk-live"), "the failure reason must not be in the database");
        var record = journal.fold("r1").get(0);
        assertEquals(EffectStatus.FAILED, record.status());
        assertEquals(REASON, record.resultPayload());

        journal.appendPending("r1", EffectKind.HUMAN_INPUT, "k-answer", "digest");
        assertTrue(journal.commitIfPending("r1", "k-answer", SECRET));
        var committed = storedColumn("r1", "k-answer", "result_payload");
        assertTrue(committed.startsWith(AesGcmCheckpointCipher.PREFIX), committed);
        assertFalse(journal.commitIfPending("r1", "k-answer", "other"));
        assertEquals(committed, storedColumn("r1", "k-answer", "result_payload"),
                "a refused commit leaves the row untouched");
    }

    @Test
    void aPlaintextRowWrittenBeforeTheCipherStillReads() {
        var plain = open(CheckpointCipher.NONE);
        plain.appendPending("r1", EffectKind.RUN_INPUT, "k-old", "digest");
        plain.commit("r1", "k-old", SECRET);

        var sealed = open(newCipher());
        assertEquals(SECRET, sealed.lookupCommitted("r1", "k-old").orElseThrow().resultPayload(),
                "a row written in clear passes through the cipher");
        sealed.appendPending("r1", EffectKind.LLM_ROUND, "k-new", "digest");
        sealed.commit("r1", "k-new", "new-round");
        var folded = sealed.fold("r1");
        assertEquals(SECRET, folded.get(0).resultPayload());
        assertEquals("new-round", folded.get(1).resultPayload());
    }

    @Test
    void aNodeWithAnotherKeyFailsToOpenBeforeItWritesAnything() {
        var journal = open(newCipher());
        journal.appendPending("r1", EffectKind.MODEL_TURN, "k-turn", "digest");
        journal.commit("r1", "k-turn", SECRET);

        assertThrows(PostgresEffectJournal.KeyMismatchException.class, () -> open(newCipher()),
                "a node whose key does not match the database's must not open it");
        assertEquals(SECRET, journal.lookupCommitted("r1", "k-turn").orElseThrow().resultPayload());
    }

    @Test
    void ofTwoNodesStartingAtOnceWithDifferentKeysOnlyOneOpens() throws Exception {
        var keys = List.of(newCipher(), newCipher());
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var opened = new ArrayList<Future<PostgresEffectJournal>>();
            for (var key : keys) {
                opened.add(pool.submit(() -> {
                    start.await();
                    return open(key);
                }));
            }
            start.countDown();
            var succeeded = 0;
            var mismatched = 0;
            for (var future : opened) {
                try {
                    future.get(60, TimeUnit.SECONDS);
                    succeeded++;
                } catch (ExecutionException e) {
                    assertInstanceOf(PostgresEffectJournal.KeyMismatchException.class, e.getCause());
                    mismatched++;
                }
            }
            assertEquals(1, succeeded, "the first key recorded is the database's");
            assertEquals(1, mismatched, "the other node is refused");
        }
    }

    @Test
    void theKeyCheckIsCiphertextAndNeverTheKey() throws SQLException {
        var key = new byte[32];
        new SecureRandom().nextBytes(key);
        var base64 = Base64.getEncoder().encodeToString(key);
        open(AesGcmCheckpointCipher.fromBase64(base64));
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("SELECT meta_value FROM " + prefix + "_meta WHERE meta_key = ?")) {
            ps.setString(1, "payload_key_check");
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next(), "the key check is recorded");
                var check = rs.getString(1);
                assertTrue(check.startsWith(AesGcmCheckpointCipher.PREFIX), check);
                assertFalse(check.contains(base64), "the key is never stored");
            }
        }
        assertEquals(SECRET, roundTrip(open(AesGcmCheckpointCipher.fromBase64(base64))),
                "the same key opens the database again");
    }

    private static String roundTrip(PostgresEffectJournal journal) {
        journal.appendPending("rt", EffectKind.TOOL_CALL, "k", "digest");
        journal.commit("rt", "k", SECRET);
        return journal.lookupCommitted("rt", "k").orElseThrow().resultPayload();
    }

    @Test
    void aTamperedPayloadFailsTheReadRatherThanReturningCiphertext() throws SQLException {
        var journal = open(newCipher());
        journal.appendPending("r1", EffectKind.MODEL_TURN, "k-turn", "digest");
        journal.commit("r1", "k-turn", SECRET);
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("UPDATE " + prefix + " SET result_payload = ? WHERE run_id = ?")) {
            ps.setString(1, AesGcmCheckpointCipher.PREFIX + Base64.getEncoder().encodeToString(new byte[64]));
            ps.setString(2, "r1");
            ps.executeUpdate();
        }
        assertThrows(IllegalStateException.class, () -> journal.lookupCommitted("r1", "k-turn"),
                "a payload that does not decrypt must fail the lookup");
        assertThrows(IllegalStateException.class, () -> journal.fold("r1"),
                "a payload that does not decrypt must fail the fold");
    }

    @Test
    void aNodeWithNoCipherRefusesToWriteOnceAnotherNodeMarkedTheDatabaseEncrypted() throws SQLException {
        var plain = open(CheckpointCipher.NONE);
        plain.appendPending("r1", EffectKind.TOOL_CALL, "k-tool", "digest");
        plain.appendPending("r1", EffectKind.TOOL_CALL, "k-other", "digest");
        plain.appendPending("r1", EffectKind.TOOL_CALL, "k-failed", "digest");
        open(newCipher());

        assertThrows(SqliteEffectJournal.CipherRequiredException.class, () -> plain.commit("r1", "k-tool", SECRET),
                "a payload is not written in clear among encrypted ones");
        assertThrows(SqliteEffectJournal.CipherRequiredException.class,
                () -> plain.commitIfPending("r1", "k-other", SECRET));
        plain.markFailed("r1", "k-failed", REASON);
        assertEquals(EffectStatus.PENDING.name(), storedColumn("r1", "k-failed", "status"),
                "the failure is logged, never recorded in clear");
        assertNull(storedColumn("r1", "k-tool", "result_payload"));
        assertNull(storedColumn("r1", "k-other", "result_payload"));
    }

    @Test
    void noCipherOnAnEncryptedDatabaseRefusesToOpenRatherThanReturningCiphertext() {
        var cipher = newCipher();
        var journal = open(cipher);
        journal.appendPending("r1", EffectKind.TOOL_CALL, "k-tool", "digest");
        journal.commit("r1", "k-tool", SECRET);

        var failure = assertThrows(SqliteEffectJournal.CipherRequiredException.class,
                () -> open(CheckpointCipher.NONE));
        assertTrue(failure.getMessage().contains("no cipher"), failure.getMessage());
        assertEquals(SECRET, open(cipher).lookupCommitted("r1", "k-tool").orElseThrow().resultPayload());
    }

    @Test
    void aNodeWithNoCipherFailsTheReadOnceAnotherNodeMarkedTheDatabaseEncrypted() {
        var plain = open(CheckpointCipher.NONE);
        var sealed = open(newCipher());
        sealed.appendPending("r1", EffectKind.LLM_ROUND, "k-round", "digest");
        sealed.commit("r1", "k-round", SECRET);

        assertThrows(SqliteEffectJournal.CipherRequiredException.class,
                () -> plain.lookupCommitted("r1", "k-round"),
                "a node opened before the marker must not replay ciphertext as a payload");
        assertThrows(SqliteEffectJournal.CipherRequiredException.class, () -> plain.fold("r1"));
    }

    @Test
    void withNoCipherAPayloadThatLooksLikeCiphertextReadsBackAsIs() {
        var lookalike = AesGcmCheckpointCipher.PREFIX + "hello";
        var journal = open(CheckpointCipher.NONE);
        assertFalse(journal.encryptsAtRest());
        journal.appendPending("r1", EffectKind.TOOL_CALL, "k-tool", "digest");
        journal.commit("r1", "k-tool", lookalike);
        assertEquals(lookalike, journal.lookupCommitted("r1", "k-tool").orElseThrow().resultPayload());
        assertEquals(lookalike, open(CheckpointCipher.NONE).fold("r1").get(0).resultPayload(),
                "tool output that starts with the envelope prefix is data, not ciphertext");
    }
}
