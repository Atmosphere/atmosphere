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
package org.atmosphere.checkpoint;

import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins encryption at rest of the {@link SqliteEffectJournal} payload column:
 * the file holds ciphertext, the journal reads plaintext back, a reopen with
 * the same key reads it, a row written in clear before the cipher was
 * installed still reads, a wrong key fails the read and a missing key fails
 * the open instead of handing ciphertext back as a payload, and with no cipher
 * a payload that looks like ciphertext reads back as is.
 */
class SqliteEffectJournalEncryptionTest {

    private static final String SECRET = "{\"prompt\":\"my card is 4111-1111-1111-1111\"}";
    private static final String REASON = "tool failed: token sk-live-should-not-leak";

    @TempDir
    Path tempDir;

    private static String newKey() {
        var key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private static String storedColumn(Path db, String runId, String key, String column) throws SQLException {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             var ps = conn.prepareStatement("SELECT " + column
                     + " FROM effect_journal WHERE run_id = ? AND idempotency_key = ?")) {
            ps.setString(1, runId);
            ps.setString(2, key);
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next(), "the row exists on disk");
                return rs.getString(1);
            }
        }
    }

    @Test
    void committedPayloadIsCiphertextOnDiskAndPlaintextThroughTheJournal() throws Exception {
        var db = tempDir.resolve("runs.db");
        var key = newKey();
        try (var journal = new SqliteEffectJournal(db, 10, 10, AesGcmCheckpointCipher.fromBase64(key))) {
            journal.appendPending("r1", EffectKind.PROMPT_INPUT, "k-seed", "digest");
            journal.commit("r1", "k-seed", SECRET);

            var onDisk = storedColumn(db, "r1", "k-seed", "result_payload");
            assertNotNull(onDisk);
            assertTrue(onDisk.startsWith(AesGcmCheckpointCipher.PREFIX),
                    "the stored payload carries the cipher envelope: " + onDisk);
            assertFalse(onDisk.contains("4111"), "the plaintext must not be in the file");
            assertEquals("digest", storedColumn(db, "r1", "k-seed", "request_digest"),
                    "the request digest (a hash) is stored as is");

            assertEquals(SECRET, journal.lookupCommitted("r1", "k-seed").orElseThrow().resultPayload());
            assertEquals(SECRET, journal.fold("r1").get(0).resultPayload());
        }
        try (var reopened = new SqliteEffectJournal(db, 10, 10, AesGcmCheckpointCipher.fromBase64(key))) {
            assertEquals(SECRET, reopened.lookupCommitted("r1", "k-seed").orElseThrow().resultPayload(),
                    "a journal reopened with the same key reads the payload");
        }
    }

    @Test
    void failureReasonIsEncryptedToo() throws Exception {
        var db = tempDir.resolve("failed.db");
        try (var journal = new SqliteEffectJournal(db, AesGcmCheckpointCipher.fromBase64(newKey()))) {
            journal.appendPending("r1", EffectKind.TOOL_CALL, "k-tool", "digest");
            journal.markFailed("r1", "k-tool", REASON);

            var onDisk = storedColumn(db, "r1", "k-tool", "result_payload");
            assertTrue(onDisk.startsWith(AesGcmCheckpointCipher.PREFIX), onDisk);
            assertFalse(onDisk.contains("sk-live"), "the failure reason must not be in the file");

            var record = journal.fold("r1").get(0);
            assertEquals(EffectStatus.FAILED, record.status());
            assertEquals(REASON, record.resultPayload());
        }
    }

    @Test
    void aPlaintextRowWrittenBeforeTheCipherStillReads() {
        var db = tempDir.resolve("legacy.db");
        try (var journal = new SqliteEffectJournal(db, 10, 10)) {
            journal.appendPending("r1", EffectKind.RUN_INPUT, "k-old", "digest");
            journal.commit("r1", "k-old", SECRET);
        }
        try (var reopened = new SqliteEffectJournal(db, 10, 10, AesGcmCheckpointCipher.fromBase64(newKey()))) {
            assertEquals(SECRET, reopened.lookupCommitted("r1", "k-old").orElseThrow().resultPayload(),
                    "a row written in clear passes through the cipher");
            reopened.appendPending("r1", EffectKind.LLM_ROUND, "k-new", "digest");
            reopened.commit("r1", "k-new", "new-round");
            var folded = reopened.fold("r1");
            assertEquals(SECRET, folded.get(0).resultPayload());
            assertEquals("new-round", folded.get(1).resultPayload());
        }
    }

    @Test
    void aWrongKeyFailsTheReadRatherThanReturningCiphertext() {
        var db = tempDir.resolve("wrong.db");
        try (var journal = new SqliteEffectJournal(db, AesGcmCheckpointCipher.fromBase64(newKey()))) {
            journal.appendPending("r1", EffectKind.MODEL_TURN, "k-turn", "digest");
            journal.commit("r1", "k-turn", SECRET);
        }
        try (var reopened = new SqliteEffectJournal(db, AesGcmCheckpointCipher.fromBase64(newKey()))) {
            assertThrows(IllegalStateException.class, () -> reopened.lookupCommitted("r1", "k-turn"),
                    "a payload that does not decrypt must fail the lookup");
            assertThrows(IllegalStateException.class, () -> reopened.fold("r1"),
                    "a payload that does not decrypt must fail the fold");
        }
    }

    @Test
    void noCipherOnAnEncryptedFileRefusesToOpenRatherThanReturningCiphertext() {
        var db = tempDir.resolve("nokey.db");
        var key = newKey();
        try (var journal = new SqliteEffectJournal(db, AesGcmCheckpointCipher.fromBase64(key))) {
            journal.appendPending("r1", EffectKind.TOOL_CALL, "k-tool", "digest");
            journal.commit("r1", "k-tool", SECRET);
        }
        var failure = assertThrows(SqliteEffectJournal.CipherRequiredException.class,
                () -> new SqliteEffectJournal(db));
        assertTrue(failure.getMessage().contains("no cipher"), failure.getMessage());
        // The refusal releases the file: a reopen with the key still reads it.
        try (var reopened = new SqliteEffectJournal(db, AesGcmCheckpointCipher.fromBase64(key))) {
            assertEquals(SECRET, reopened.lookupCommitted("r1", "k-tool").orElseThrow().resultPayload());
        }
    }

    @Test
    void aJournalWithNoCipherFailsTheReadOnceAnotherOpenerMarkedTheFileEncrypted() {
        var db = tempDir.resolve("shared.db");
        try (var plain = new SqliteEffectJournal(db)) {
            try (var sealed = new SqliteEffectJournal(db, AesGcmCheckpointCipher.fromBase64(newKey()))) {
                sealed.appendPending("r1", EffectKind.LLM_ROUND, "k-round", "digest");
                sealed.commit("r1", "k-round", SECRET);
            }
            assertThrows(SqliteEffectJournal.CipherRequiredException.class,
                    () -> plain.lookupCommitted("r1", "k-round"),
                    "a journal opened before the marker must not replay ciphertext as a payload");
            assertThrows(SqliteEffectJournal.CipherRequiredException.class, () -> plain.fold("r1"));
        }
    }

    @Test
    void withNoCipherAPayloadThatLooksLikeCiphertextReadsBackAsIs() {
        var db = tempDir.resolve("lookalike.db");
        var lookalike = AesGcmCheckpointCipher.PREFIX + "hello";
        try (var journal = new SqliteEffectJournal(db)) {
            journal.appendPending("r1", EffectKind.TOOL_CALL, "k-tool", "digest");
            journal.commit("r1", "k-tool", lookalike);
            assertEquals(lookalike, journal.lookupCommitted("r1", "k-tool").orElseThrow().resultPayload());
        }
        try (var reopened = new SqliteEffectJournal(db)) {
            assertEquals(lookalike, reopened.lookupCommitted("r1", "k-tool").orElseThrow().resultPayload(),
                    "tool output that starts with the envelope prefix is data, not ciphertext");
            assertEquals(lookalike, reopened.fold("r1").get(0).resultPayload());
        }
    }

    @Test
    void encryptsAtRestReportsTheInstalledCipher() {
        try (var plain = new SqliteEffectJournal(tempDir.resolve("p.db"));
             var nullCipher = new SqliteEffectJournal(tempDir.resolve("n.db"), 10, 10, (CheckpointCipher) null);
             var none = new SqliteEffectJournal(tempDir.resolve("x.db"), CheckpointCipher.NONE);
             var sealed = new SqliteEffectJournal(tempDir.resolve("s.db"),
                     AesGcmCheckpointCipher.fromBase64(newKey()))) {
            assertFalse(plain.encryptsAtRest(), "no cipher: not encrypted");
            assertFalse(nullCipher.encryptsAtRest(), "a null cipher means NONE");
            assertFalse(none.encryptsAtRest(), "the identity cipher is not encryption");
            assertTrue(sealed.encryptsAtRest(), "an AES-GCM cipher is encryption at rest");
        }
    }
}
