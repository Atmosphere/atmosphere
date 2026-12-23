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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code commitIfPending} on the {@link SqliteEffectJournal}: the payload is
 * encrypted under the journal's cipher, and a refused commit leaves the stored
 * row untouched. What every journal keeps (a committed step never overwritten,
 * of racing writers exactly one commits) is {@link SqliteEffectJournalContractTest}.
 */
class SqliteCommitIfPendingTest {

    private static final String SECRET = "{\"outcome\":\"GIVEN\",\"answer\":\"card 4111-1111-1111-1111\"}";

    @TempDir
    Path tempDir;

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
