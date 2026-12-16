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
import java.util.ArrayList;
import java.util.Base64;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code commitIfPending} on the {@link SqliteEffectJournal}: a committed step
 * is never overwritten, a pending or failed one is committed, an unknown run
 * or key is refused, of racing writers exactly one commits (on one instance
 * and across two instances sharing the file), and the payload is encrypted
 * under the journal's cipher.
 */
class SqliteCommitIfPendingTest {

    private static final String SECRET = "{\"outcome\":\"GIVEN\",\"answer\":\"card 4111-1111-1111-1111\"}";

    @TempDir
    Path tempDir;

    @Test
    void aCommittedStepIsNotOverwrittenAndPendingOrFailedOnesAreCommitted() {
        try (var journal = new SqliteEffectJournal(tempDir.resolve("runs.db"))) {
            assertTrue(journal.supportsCommitIfPending());
            journal.appendPending("r1", EffectKind.HUMAN_INPUT, "committed", "d");
            journal.commit("r1", "committed", "first");
            journal.appendPending("r1", EffectKind.HUMAN_INPUT, "pending", "d");
            journal.appendPending("r1", EffectKind.HUMAN_INPUT, "failed", "d");
            journal.markFailed("r1", "failed", "withdrawn");

            assertFalse(journal.commitIfPending("r1", "committed", "second"));
            assertEquals("first", journal.lookupCommitted("r1", "committed").orElseThrow().resultPayload());

            assertTrue(journal.commitIfPending("r1", "pending", "p"));
            assertEquals("p", journal.lookupCommitted("r1", "pending").orElseThrow().resultPayload());
            assertFalse(journal.commitIfPending("r1", "pending", "p2"), "a second commit is refused");

            assertTrue(journal.commitIfPending("r1", "failed", "f"));
            var failed = journal.lookupCommitted("r1", "failed").orElseThrow();
            assertEquals(EffectStatus.COMMITTED, failed.status());
            assertEquals("f", failed.resultPayload());
        }
    }

    @Test
    void anUnknownRunOrKeyIsRefusedWithoutAnEffect() {
        try (var journal = new SqliteEffectJournal(tempDir.resolve("unknown.db"))) {
            assertFalse(journal.commitIfPending("nope", "k", "x"));
            journal.appendPending("r1", EffectKind.HUMAN_INPUT, "k", "d");
            assertFalse(journal.commitIfPending("r1", "other", "x"));
            assertEquals(1, journal.fold("r1").size());
            assertTrue(journal.lookupCommitted("r1", "other").isEmpty());
        }
    }

    @Test
    void twoInstancesSharingTheFileNeverOverwriteEachOther() {
        var db = tempDir.resolve("shared.db");
        try (var a = new SqliteEffectJournal(db); var b = new SqliteEffectJournal(db)) {
            a.appendPending("r1", EffectKind.HUMAN_INPUT, "k", "d");

            assertTrue(a.commitIfPending("r1", "k", "from-a"));
            assertFalse(b.commitIfPending("r1", "k", "from-b"),
                    "the guard is in the statement, not only under one instance's lock");
            assertEquals("from-a", b.lookupCommitted("r1", "k").orElseThrow().resultPayload());
        }
    }

    @Test
    void ofRacingWritersExactlyOneCommits() throws Exception {
        var db = tempDir.resolve("race.db");
        int writers = 8;
        try (var a = new SqliteEffectJournal(db); var b = new SqliteEffectJournal(db)) {
            var journals = new SqliteEffectJournal[]{a, b};
            for (int round = 0; round < 20; round++) {
                var key = "k" + round;
                a.appendPending("race", EffectKind.HUMAN_INPUT, key, "d");
                var start = new CountDownLatch(1);
                try (var pool = Executors.newFixedThreadPool(writers)) {
                    var results = new ArrayList<Future<Boolean>>();
                    for (int w = 0; w < writers; w++) {
                        var journal = journals[w % 2];
                        var payload = "writer-" + w;
                        Callable<Boolean> task = () -> {
                            start.await();
                            return journal.commitIfPending("race", key, payload);
                        };
                        results.add(pool.submit(task));
                    }
                    start.countDown();
                    int wins = 0;
                    String winner = null;
                    for (int w = 0; w < writers; w++) {
                        if (results.get(w).get(30, TimeUnit.SECONDS)) {
                            wins++;
                            winner = "writer-" + w;
                        }
                    }
                    assertEquals(1, wins, "exactly one writer commits in round " + round);
                    assertEquals(winner, a.lookupCommitted("race", key).orElseThrow().resultPayload());
                }
            }
        }
    }

    @Test
    void theConditionallyCommittedPayloadIsEncryptedAtRest() throws Exception {
        var db = tempDir.resolve("encrypted.db");
        var key = new byte[32];
        new SecureRandom().nextBytes(key);
        var cipher = AesGcmCheckpointCipher.fromBase64(Base64.getEncoder().encodeToString(key));
        try (var journal = new SqliteEffectJournal(db, 10, 10, cipher)) {
            journal.appendPending("r1", EffectKind.HUMAN_INPUT, "k", "digest");
            assertTrue(journal.commitIfPending("r1", "k", SECRET));

            var onDisk = storedPayload(db, "r1", "k");
            assertTrue(onDisk.startsWith(AesGcmCheckpointCipher.PREFIX), "ciphertext on disk: " + onDisk);
            assertFalse(onDisk.contains("4111"), "the plaintext must not be in the file");
            assertEquals(SECRET, journal.lookupCommitted("r1", "k").orElseThrow().resultPayload());

            assertFalse(journal.commitIfPending("r1", "k", "other"));
            assertEquals(onDisk, storedPayload(db, "r1", "k"), "a refused commit leaves the row untouched");
        }
    }

    private static String storedPayload(Path db, String runId, String key) throws SQLException {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             var ps = conn.prepareStatement(
                     "SELECT result_payload FROM effect_journal WHERE run_id = ? AND idempotency_key = ?")) {
            ps.setString(1, runId);
            ps.setString(2, key);
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next(), "the row exists on disk");
                return rs.getString(1);
            }
        }
    }
}
