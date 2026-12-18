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

import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.checkpoint.AesGcmCheckpointCipher;
import org.atmosphere.checkpoint.CheckpointCipher;
import org.atmosphere.checkpoint.SchemaMigrations;
import org.atmosphere.checkpoint.SqliteEffectJournal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;

/**
 * Crash-durable {@link EffectJournal} in a PostgreSQL database that several
 * nodes share: a run one node released (parked on a human's question) or left
 * behind (it crashed) is found and driven on by any other node of the
 * application. Same contract and semantics as the single-node
 * {@link SqliteEffectJournal}: the same tables, the same two-phase memo, the
 * same terminal-only retention and the same payload encryption, with every
 * guard that SQLite gets from its single writer held by the database instead.
 *
 * <h2>Schema</h2>
 *
 * Four tables named after a prefix ({@code effect_journal} by default, see
 * {@link #PostgresEffectJournal(DataSource, String, int, int, Clock, CheckpointCipher)}):
 * <ul>
 *   <li>{@code <prefix>} — the append-only history; {@code PRIMARY KEY
 *       (run_id, seq)} with a monotonic per-run {@code seq} as the fold order and
 *       {@code UNIQUE(run_id, idempotency_key)} for the two-phase memo.</li>
 *   <li>{@code <prefix>_run_meta} — per-run status and creation time; retention
 *       evicts only <em>terminal</em> runs, oldest first.</li>
 *   <li>{@code <prefix>_run_lease} — the single-writer lease.</li>
 *   <li>{@code <prefix>_meta} — whether the payloads are encrypted.</li>
 * </ul>
 * The schema is created and versioned on construction through
 * {@link SchemaMigrations} (component {@code <prefix>}), under a session-level
 * advisory lock ({@code pg_advisory_lock}) so the nodes starting at once create
 * it one after the other; a creation that still loses a catalog race to another
 * store is retried once.
 *
 * <h2>Concurrency between nodes</h2>
 *
 * Every operation runs in its own transaction at {@code READ COMMITTED}, which
 * this journal sets on the connection for the transaction and restores after
 * (a pool handing out a stricter level would turn the waits below into
 * serialization failures, never into two winners, but it is not relied on).
 * <ul>
 *   <li><b>Lease.</b> {@link #claimLease} is one
 *       {@code INSERT ... ON CONFLICT (run_id) DO UPDATE ... WHERE
 *       expires_at <= now OR owner = me}; the claim is won when the statement
 *       inserted or updated the row. PostgreSQL locks the conflicting row and
 *       evaluates the {@code WHERE} against its latest committed version, so
 *       of two nodes claiming the same free or expired lease the second waits
 *       for the first, then sees a live lease of another owner and changes
 *       nothing. {@link #renewLease} and {@link #releaseLease} are single
 *       statements conditioned on the owner.</li>
 *   <li><b>Commit.</b> {@link #commitIfPending} is one
 *       {@code UPDATE ... WHERE status <> 'COMMITTED'}: a second writer
 *       blocks on the row lock of the first, re-checks the condition against
 *       the committed row and updates nothing, so exactly one gets
 *       {@code true}. {@link #markFailed} never demotes a committed step, by
 *       the same conditional update. {@link #commit} is unconditional, as on
 *       SQLite.</li>
 *   <li><b>Append.</b> {@link #appendPending} locks the run's
 *       {@code run_meta} row ({@code SELECT ... FOR UPDATE}) before it reads
 *       the existing key, the effect count and the next {@code seq}, so the
 *       appends of one run are serialized across nodes and {@code seq} stays
 *       gap-free and unique. {@link #removeRun} and retention take the same
 *       row lock before deleting.</li>
 * </ul>
 * Lease expiry compares instants of the {@link Clock} of the node that writes
 * them: the nodes sharing a database need clocks synchronized well within the
 * lease time, as for any lease kept by expiry.
 *
 * <p>A shared journal lists every node's steps to every node: a reconcile pass
 * of {@code ParkWakes} on one node lists the runs parked by the others, and
 * decides what it does with them by what that node holds, and by the leases
 * this journal keeps.</p>
 *
 * <h2>Encryption at rest</h2>
 *
 * As {@link SqliteEffectJournal}: a {@link CheckpointCipher} installed at
 * construction encrypts the {@code result_payload} column (committed payloads
 * and the reason {@link #markFailed} records) on write and decrypts it on every
 * read; the other columns stay in clear. Opening with a cipher records that in
 * {@code <prefix>_meta}; opening such a database again with no cipher fails at
 * construction with a {@link SqliteEffectJournal.CipherRequiredException}, and
 * so does a read, by a journal with no cipher, of a value with the envelope
 * prefix once another node marked the database. A value that does not decrypt
 * (wrong key, tampered data) fails the read with an
 * {@link IllegalStateException}. The default, {@link CheckpointCipher#NONE},
 * stores payloads in clear and logs a startup WARN; {@link #encryptsAtRest()}
 * reports the posture.
 *
 * <h2>Ownership (Correctness Invariant #1)</h2>
 *
 * The {@link DataSource} is the caller's: the journal borrows a connection per
 * operation and never closes the {@code DataSource}. It owns nothing else, so
 * it has nothing to close.
 *
 * <h2>Backpressure (Correctness Invariant #3)</h2>
 *
 * {@link #appendPending} rejects past {@link #maxEffectsPerRun()} (failing the
 * run, never dropping recorded effects); run retention is bounded by
 * {@code maxRuns} over terminal runs only.
 *
 * <p>Requires PostgreSQL 9.5 or later ({@code ON CONFLICT}). The module pins no
 * JDBC driver: the operator supplies it with the {@code DataSource}.</p>
 *
 * @since 4.0
 */
public final class PostgresEffectJournal implements EffectJournal {

    private static final Logger logger = LoggerFactory.getLogger(PostgresEffectJournal.class);

    /** Default table prefix. */
    public static final String DEFAULT_TABLE_PREFIX = "effect_journal";

    /** Longest table prefix: the index names built from it stay within PostgreSQL's 63 characters. */
    public static final int MAX_TABLE_PREFIX_LENGTH = 32;

    /** Default cap on retained runs (terminal runs evicted oldest-first past this). */
    public static final int DEFAULT_MAX_RUNS = SqliteEffectJournal.DEFAULT_MAX_RUNS;

    /** Default hard per-run effect cap, matching {@code durable-runs.max-effects-per-run}. */
    public static final int DEFAULT_MAX_EFFECTS_PER_RUN = SqliteEffectJournal.DEFAULT_MAX_EFFECTS_PER_RUN;

    private static final String RUN_META_RUNNING = "RUNNING";

    /** Marker row recording that the database's payloads are encrypted. */
    private static final String PAYLOAD_CIPHER_KEY = "payload_cipher";
    private static final String PAYLOAD_CIPHER_ENCRYPTED = "encrypted";

    /** The advisory lock key the journals hold while they create or migrate their schema. */
    private static final long SCHEMA_LOCK = 0x41746d6f4a726e6cL;

    /** Attempts of {@link #appendPending} when the run is removed between its insert and its lock. */
    private static final int APPEND_ATTEMPTS = 3;

    private final DataSource dataSource;
    private final String prefix;
    private final String effects;
    private final String runMeta;
    private final String runLease;
    private final String meta;
    private final int maxRuns;
    private final int maxEffectsPerRun;
    private final Clock clock;
    private final CheckpointCipher cipher;

    /** Open over the given database with the default table prefix, bounds and clock, payloads in clear. */
    public PostgresEffectJournal(DataSource dataSource) {
        this(dataSource, CheckpointCipher.NONE);
    }

    /** Open over the given database with the default table prefix, bounds and clock. */
    public PostgresEffectJournal(DataSource dataSource, CheckpointCipher cipher) {
        this(dataSource, DEFAULT_MAX_RUNS, DEFAULT_MAX_EFFECTS_PER_RUN, cipher);
    }

    /**
     * Open over the given database with the default table prefix and clock and
     * explicit bounds; {@code cipher} encrypts the payload column ({@code null}
     * means {@link CheckpointCipher#NONE}).
     */
    public PostgresEffectJournal(DataSource dataSource, int maxRuns, int maxEffectsPerRun,
                                 CheckpointCipher cipher) {
        this(dataSource, DEFAULT_TABLE_PREFIX, maxRuns, maxEffectsPerRun, Clock.systemUTC(), cipher);
    }

    /**
     * Open over the given database, creating or migrating the schema.
     *
     * @param dataSource       the database; the journal never closes it
     * @param tablePrefix      the tables' name prefix: a simple identifier of at
     *                         most {@value #MAX_TABLE_PREFIX_LENGTH} characters
     * @param maxRuns          retain at most this many runs (terminal ones evicted first)
     * @param maxEffectsPerRun the hard per-run effect cap
     * @param clock            the clock of lease expiry, creation times and record times
     * @param cipher           encryption at rest of the payload column; {@code null}
     *                         means {@link CheckpointCipher#NONE}
     * @throws SqliteEffectJournal.CipherRequiredException if the database holds
     *         encrypted payloads and no cipher is given
     * @throws IllegalStateException if the schema cannot be created, or is newer
     *         than this build
     */
    public PostgresEffectJournal(DataSource dataSource, String tablePrefix, int maxRuns, int maxEffectsPerRun,
                                 Clock clock, CheckpointCipher cipher) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        if (tablePrefix == null || tablePrefix.length() > MAX_TABLE_PREFIX_LENGTH
                || !tablePrefix.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("tablePrefix must be a simple identifier (letters, digits, "
                    + "underscore) of at most " + MAX_TABLE_PREFIX_LENGTH + " characters, got: " + tablePrefix);
        }
        if (maxRuns <= 0) {
            throw new IllegalArgumentException("maxRuns must be > 0, got " + maxRuns);
        }
        if (maxEffectsPerRun <= 0) {
            throw new IllegalArgumentException("maxEffectsPerRun must be > 0, got " + maxEffectsPerRun);
        }
        // Unquoted identifiers fold to lower case in PostgreSQL: use that name
        // everywhere, so the metadata probe of the migration finds the table.
        this.prefix = tablePrefix.toLowerCase(java.util.Locale.ROOT);
        this.effects = prefix;
        this.runMeta = prefix + "_run_meta";
        this.runLease = prefix + "_run_lease";
        this.meta = prefix + "_meta";
        this.maxRuns = maxRuns;
        this.maxEffectsPerRun = maxEffectsPerRun;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.cipher = cipher != null ? cipher : CheckpointCipher.NONE;
        try {
            createSchema();
            checkPayloadCipherMarker();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to open the PostgreSQL effect journal (tables " + prefix
                    + "*)", e);
        }
        if (this.cipher == CheckpointCipher.NONE) {
            logger.warn("PostgresEffectJournal persists effect payloads as PLAINTEXT at rest in the {} tables — "
                    + "prompt and run seeds, LLM rounds, tool results and raw model output (taken before "
                    + "guardrails and output filters) land unmasked in the database, readable by anything "
                    + "with access to it. Fix: new PostgresEffectJournal(dataSource, maxRuns, maxEffectsPerRun, "
                    + "new AesGcmCheckpointCipher(key)). The posture is also readable at runtime via "
                    + "PostgresEffectJournal.encryptsAtRest().", prefix);
        }
    }

    // --- schema ----------------------------------------------------------------

    private void createSchema() throws SQLException {
        try {
            migrate();
        } catch (SQLException first) {
            // The journals of the nodes serialize on an advisory lock, but
            // another store creating the shared version table at the same
            // moment can win that catalog race. A second pass finds it created.
            logger.debug("Effect journal schema creation raced another store; retrying once", first);
            try {
                migrate();
            } catch (SQLException second) {
                second.addSuppressed(first);
                throw second;
            }
        }
    }

    private void migrate() throws SQLException {
        try (var conn = dataSource.getConnection()) {
            // A session-level advisory lock serializes the schema creation of
            // the journals of every node: the migration commits step by step,
            // so a transaction-level lock would be released too early.
            try (var stmt = conn.createStatement()) {
                stmt.execute("SELECT pg_advisory_lock(" + SCHEMA_LOCK + ")");
            }
            try {
                migrateLocked(conn);
            } finally {
                try (var stmt = conn.createStatement()) {
                    stmt.execute("SELECT pg_advisory_unlock(" + SCHEMA_LOCK + ")");
                }
                if (!conn.getAutoCommit()) {
                    // A pooled connection handed out with auto-commit off goes
                    // back with no transaction open.
                    conn.commit();
                }
            }
        }
    }

    private void migrateLocked(Connection conn) throws SQLException {
        SchemaMigrations.migrate(conn, prefix, List.of(c -> {
            try (var stmt = c.createStatement()) {
                stmt.execute("CREATE TABLE IF NOT EXISTS " + effects + " ("
                        + "run_id VARCHAR NOT NULL, "
                        + "seq BIGINT NOT NULL, "
                        + "kind VARCHAR(64) NOT NULL, "
                        + "idempotency_key VARCHAR NOT NULL, "
                        + "status VARCHAR(16) NOT NULL, "
                        + "request_digest VARCHAR, "
                        + "result_payload TEXT, "
                        + "recorded_at VARCHAR(64) NOT NULL, "
                        + "PRIMARY KEY (run_id, seq), "
                        + "UNIQUE (run_id, idempotency_key))");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + runMeta + " ("
                        + "run_id VARCHAR PRIMARY KEY, "
                        + "status VARCHAR(16) NOT NULL, "
                        + "created_at BIGINT NOT NULL)");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + runLease + " ("
                        + "run_id VARCHAR PRIMARY KEY, "
                        + "owner VARCHAR NOT NULL, "
                        + "expires_at BIGINT NOT NULL)");
                stmt.execute("CREATE TABLE IF NOT EXISTS " + meta + " ("
                        + "meta_key VARCHAR(64) PRIMARY KEY, "
                        + "meta_value VARCHAR(64) NOT NULL)");
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_" + prefix + "_meta_status_created ON "
                        + runMeta + " (status, created_at)");
                // The pending steps, which pendingSteps pages through.
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_" + prefix + "_pending ON " + effects
                        + " (kind, run_id, seq) WHERE status = 'PENDING'");
                // The committed human-input steps, which committedSteps pages
                // through: committed steps of every kind are most of the history.
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_" + prefix + "_committed_human_input ON "
                        + effects + " (run_id, seq) WHERE status = 'COMMITTED' AND kind = '"
                        + EffectKind.HUMAN_INPUT.name() + "'");
            }
        }));
    }

    /**
     * Records in the database that its payloads are encrypted, and refuses to
     * open an encrypted database with no cipher, as {@link SqliteEffectJournal}
     * does with its file.
     */
    private void checkPayloadCipherMarker() throws SQLException {
        inTransaction(conn -> {
            if (cipher != CheckpointCipher.NONE) {
                try (var ps = conn.prepareStatement("INSERT INTO " + meta + " (meta_key, meta_value) "
                        + "VALUES (?, ?) ON CONFLICT (meta_key) DO NOTHING")) {
                    ps.setString(1, PAYLOAD_CIPHER_KEY);
                    ps.setString(2, PAYLOAD_CIPHER_ENCRYPTED);
                    ps.executeUpdate();
                }
                return null;
            }
            if (markedEncrypted(conn)) {
                throw new SqliteEffectJournal.CipherRequiredException("PostgreSQL effect journal (tables "
                        + prefix + "*) was opened with a cipher before and holds encrypted payloads, but no "
                        + "cipher is installed: refusing to open it rather than replay ciphertext as payloads. "
                        + "Open it with the key it was written with.");
            }
            return null;
        });
    }

    private boolean markedEncrypted(Connection conn) throws SQLException {
        try (var ps = conn.prepareStatement("SELECT 1 FROM " + meta + " WHERE meta_key = ?")) {
            ps.setString(1, PAYLOAD_CIPHER_KEY);
            try (var rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Decrypts a stored payload. With no cipher, a value that starts with the
     * envelope prefix is data unless the database was marked encrypted after
     * this journal opened it: then it fails the read rather than replay
     * ciphertext as a payload.
     */
    private String decryptPayload(Connection conn, String stored) throws SQLException {
        if (cipher == CheckpointCipher.NONE && stored != null
                && stored.startsWith(AesGcmCheckpointCipher.PREFIX) && markedEncrypted(conn)) {
            throw new SqliteEffectJournal.CipherRequiredException("Effect journal payload is encrypted but no "
                    + "cipher is installed: open the journal with the key it was written with");
        }
        return cipher.decrypt(stored);
    }

    // --- EffectJournal ------------------------------------------------------------

    @Override
    public long appendPending(String runId, EffectKind kind, String idempotencyKey, String requestDigest) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        long[] appended;
        try {
            appended = inTransaction(conn -> {
                boolean newRun = lockRun(conn, runId);
                // Idempotent re-append: an existing key returns its recorded seq.
                try (var ps = conn.prepareStatement("SELECT seq FROM " + effects
                        + " WHERE run_id = ? AND idempotency_key = ?")) {
                    ps.setString(1, runId);
                    ps.setString(2, idempotencyKey);
                    try (var rs = ps.executeQuery()) {
                        if (rs.next()) {
                            return new long[]{rs.getLong(1), 0};
                        }
                    }
                }
                long count;
                long seq;
                try (var ps = conn.prepareStatement("SELECT COUNT(*), COALESCE(MAX(seq), -1) + 1 FROM "
                        + effects + " WHERE run_id = ?")) {
                    ps.setString(1, runId);
                    try (var rs = ps.executeQuery()) {
                        rs.next();
                        count = rs.getLong(1);
                        seq = rs.getLong(2);
                    }
                }
                if (count >= maxEffectsPerRun) {
                    throw new RejectedExecutionException("Effect cap exceeded for run " + runId
                            + " (maxEffectsPerRun=" + maxEffectsPerRun + "); failing the run rather "
                            + "than dropping recorded effects");
                }
                try (var ps = conn.prepareStatement("INSERT INTO " + effects
                        + " (run_id, seq, kind, idempotency_key, status, request_digest, result_payload, "
                        + "recorded_at) VALUES (?, ?, ?, ?, 'PENDING', ?, NULL, ?)")) {
                    ps.setString(1, runId);
                    ps.setLong(2, seq);
                    ps.setString(3, kind.name());
                    ps.setString(4, idempotencyKey);
                    ps.setString(5, requestDigest);
                    ps.setString(6, clock.instant().toString());
                    ps.executeUpdate();
                }
                return new long[]{seq, newRun ? 1 : 0};
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to append effect for run " + runId, e);
        }
        if (appended[1] == 1) {
            evictOldestTerminalIfOverCapacity();
        }
        return appended[0];
    }

    /**
     * Creates the run's {@code run_meta} row if it has none and locks it for
     * the transaction, serializing the run's appends across nodes. A run
     * removed by another node between the insert and the lock is created
     * again.
     *
     * @return whether this call created the run
     */
    private boolean lockRun(Connection conn, String runId) throws SQLException {
        boolean created = false;
        for (int attempt = 0; attempt < APPEND_ATTEMPTS; attempt++) {
            try (var ps = conn.prepareStatement("INSERT INTO " + runMeta + " (run_id, status, created_at) "
                    + "VALUES (?, ?, ?) ON CONFLICT (run_id) DO NOTHING")) {
                ps.setString(1, runId);
                ps.setString(2, RUN_META_RUNNING);
                ps.setLong(3, clock.millis());
                created |= ps.executeUpdate() == 1;
            }
            try (var ps = conn.prepareStatement("SELECT status FROM " + runMeta
                    + " WHERE run_id = ? FOR UPDATE")) {
                ps.setString(1, runId);
                try (var rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return created;
                    }
                }
            }
        }
        throw new SQLException("run " + runId + " was removed while its effect was being appended, "
                + APPEND_ATTEMPTS + " times");
    }

    @Override
    public void commit(String runId, String idempotencyKey, String resultPayload) {
        int updated;
        try {
            updated = inTransaction(conn -> {
                try (var ps = conn.prepareStatement("UPDATE " + effects
                        + " SET status = ?, result_payload = ? WHERE run_id = ? AND idempotency_key = ?")) {
                    ps.setString(1, EffectStatus.COMMITTED.name());
                    ps.setString(2, cipher.encrypt(resultPayload));
                    ps.setString(3, runId);
                    ps.setString(4, idempotencyKey);
                    return ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to commit effect for run " + runId, e);
        }
        if (updated == 0) {
            throw new IllegalStateException("commit without appendPending for key "
                    + idempotencyKey + " in run " + runId);
        }
    }

    @Override
    public boolean supportsCommitIfPending() {
        return true;
    }

    /**
     * One conditional {@code UPDATE ... WHERE status <> 'COMMITTED'}: of
     * several nodes committing the same step, the others wait on the row lock
     * of the first and then find it committed. The payload is encrypted as
     * {@link #commit} encrypts it; a cipher failure propagates and leaves the
     * row untouched.
     */
    @Override
    public boolean commitIfPending(String runId, String idempotencyKey, String resultPayload) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        var encrypted = cipher.encrypt(resultPayload);
        try {
            return inTransaction(conn -> {
                try (var ps = conn.prepareStatement("UPDATE " + effects
                        + " SET status = ?, result_payload = ? "
                        + "WHERE run_id = ? AND idempotency_key = ? AND status <> ?")) {
                    ps.setString(1, EffectStatus.COMMITTED.name());
                    ps.setString(2, encrypted);
                    ps.setString(3, runId);
                    ps.setString(4, idempotencyKey);
                    ps.setString(5, EffectStatus.COMMITTED.name());
                    return ps.executeUpdate() == 1;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to commit effect for run " + runId, e);
        }
    }

    @Override
    public void markFailed(String runId, String idempotencyKey, String reason) {
        String encrypted;
        try {
            encrypted = cipher.encrypt(reason);
        } catch (RuntimeException e) {
            // The cipher failed to encrypt the reason: the row is left untouched
            // and the reason is never stored in clear instead. Never mask the
            // original failure with a journal error.
            logger.warn("Failed to encrypt the failure reason for run {} (key {}); effect not marked FAILED",
                    runId, idempotencyKey, e);
            return;
        }
        try {
            // Never demote a committed effect: a COMMITTED -> FAILED flip would
            // re-run the recorded side effect on resume.
            int updated = inTransaction(conn -> {
                try (var ps = conn.prepareStatement("UPDATE " + effects
                        + " SET status = ?, result_payload = ? "
                        + "WHERE run_id = ? AND idempotency_key = ? AND status <> ?")) {
                    ps.setString(1, EffectStatus.FAILED.name());
                    ps.setString(2, encrypted);
                    ps.setString(3, runId);
                    ps.setString(4, idempotencyKey);
                    ps.setString(5, EffectStatus.COMMITTED.name());
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                // Best-effort: never mask the original failure with a journal error.
                logger.trace("markFailed without appendPending for key {} in run {}", idempotencyKey, runId);
            }
        } catch (SQLException e) {
            // Same rationale: a journal error here must not replace the real cause.
            logger.warn("Failed to mark effect FAILED for run {} (key {})", runId, idempotencyKey, e);
        }
    }

    @Override
    public Optional<EffectRecord> lookupCommitted(String runId, String idempotencyKey) {
        try {
            return inTransaction(conn -> {
                try (var ps = conn.prepareStatement("SELECT * FROM " + effects
                        + " WHERE run_id = ? AND idempotency_key = ? AND status = 'COMMITTED'")) {
                    ps.setString(1, runId);
                    ps.setString(2, idempotencyKey);
                    try (var rs = ps.executeQuery()) {
                        return rs.next() ? Optional.of(fromRow(conn, rs)) : Optional.<EffectRecord>empty();
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to look up effect for run " + runId, e);
        }
    }

    @Override
    public List<EffectRecord> fold(String runId) {
        try {
            return inTransaction(conn -> {
                try (var ps = conn.prepareStatement("SELECT * FROM " + effects
                        + " WHERE run_id = ? ORDER BY seq ASC")) {
                    ps.setString(1, runId);
                    var out = new ArrayList<EffectRecord>();
                    try (var rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(fromRow(conn, rs));
                        }
                    }
                    return out;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to fold run " + runId, e);
        }
    }

    @Override
    public boolean listsPendingSteps() {
        return true;
    }

    @Override
    public PendingPage pendingSteps(EffectKind kind, int limit, PendingCursor after) {
        Objects.requireNonNull(kind, "kind");
        // The kind is bound: the partial index of the pending steps leads with it.
        return steps("e.kind = ?", kind, EffectStatus.PENDING, limit, after);
    }

    @Override
    public boolean listsCommittedSteps() {
        return true;
    }

    @Override
    public PendingPage committedSteps(EffectKind kind, int limit, PendingCursor after) {
        Objects.requireNonNull(kind, "kind");
        // The kind is written into the statement (an enum constant's name, never
        // input): only then can the planner prove the partial index of the
        // committed human-input steps applies, a bound parameter it cannot.
        return steps("e.kind = '" + kind.name() + "'", null, EffectStatus.COMMITTED, limit, after);
    }

    /**
     * The steps of {@code status} of runs not marked terminal, keyset-paged on
     * (run_id, seq), as {@link SqliteEffectJournal} pages them.
     */
    private PendingPage steps(String kindClause, EffectKind boundKind, EffectStatus status, int limit,
                              PendingCursor after) {
        EffectJournal.checkPendingLimit(limit);
        var sql = "SELECT e.* FROM " + effects + " e JOIN " + runMeta + " m ON m.run_id = e.run_id "
                + "WHERE " + kindClause + " AND e.status = '" + status.name() + "' AND m.status = ? "
                + (after == null ? "" : "AND (e.run_id > ? OR (e.run_id = ? AND e.seq > ?)) ")
                + "ORDER BY e.run_id ASC, e.seq ASC LIMIT ?";
        try {
            return inTransaction(conn -> {
                try (var ps = conn.prepareStatement(sql)) {
                    int i = 1;
                    if (boundKind != null) {
                        ps.setString(i++, boundKind.name());
                    }
                    ps.setString(i++, RUN_META_RUNNING);
                    if (after != null) {
                        ps.setString(i++, after.runId());
                        ps.setString(i++, after.runId());
                        ps.setLong(i++, after.seq());
                    }
                    ps.setInt(i, limit);
                    var out = new ArrayList<EffectRecord>();
                    try (var rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(fromRow(conn, rs));
                        }
                    }
                    return PendingPage.of(out, limit);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list " + status + " steps", e);
        }
    }

    /**
     * One {@code INSERT ... ON CONFLICT DO UPDATE ... WHERE}: the lease is
     * taken when it is free, expired or already {@code owner}'s, and the
     * statement reports whether it inserted or updated the row. See the
     * class Javadoc for why two nodes cannot both take it.
     */
    @Override
    public boolean claimLease(String runId, String owner, Duration ttl) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(ttl, "ttl");
        long now = clock.millis();
        long expires = now + ttl.toMillis();
        try {
            return inTransaction(conn -> {
                try (var ps = conn.prepareStatement("INSERT INTO " + runLease + " AS l (run_id, owner, expires_at) "
                        + "VALUES (?, ?, ?) ON CONFLICT (run_id) DO UPDATE "
                        + "SET owner = EXCLUDED.owner, expires_at = EXCLUDED.expires_at "
                        + "WHERE l.expires_at <= ? OR l.owner = ?")) {
                    ps.setString(1, runId);
                    ps.setString(2, owner);
                    ps.setLong(3, expires);
                    ps.setLong(4, now);
                    ps.setString(5, owner);
                    return ps.executeUpdate() == 1;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to claim lease for run " + runId, e);
        }
    }

    @Override
    public boolean renewsLeaseAtomically() {
        return true;
    }

    @Override
    public boolean renewLease(String runId, String owner, Duration ttl) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(ttl, "ttl");
        long expires = clock.millis() + ttl.toMillis();
        try {
            return inTransaction(conn -> {
                // Extends only the owner's own record: a claim by another owner
                // replaced it, a release or removal deleted it.
                try (var ps = conn.prepareStatement("UPDATE " + runLease
                        + " SET expires_at = ? WHERE run_id = ? AND owner = ?")) {
                    ps.setLong(1, expires);
                    ps.setString(2, runId);
                    ps.setString(3, owner);
                    return ps.executeUpdate() == 1;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to renew lease for run " + runId, e);
        }
    }

    @Override
    public void releaseLease(String runId, String owner) {
        try {
            inTransaction(conn -> {
                try (var ps = conn.prepareStatement("DELETE FROM " + runLease + " WHERE run_id = ? AND owner = ?")) {
                    ps.setString(1, runId);
                    ps.setString(2, owner);
                    return ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to release lease for run " + runId, e);
        }
    }

    @Override
    public void markTerminal(String runId, EffectStatus terminal) {
        if (terminal == EffectStatus.PENDING) {
            throw new IllegalArgumentException("terminal status must be COMMITTED or FAILED");
        }
        try {
            inTransaction(conn -> {
                try (var ps = conn.prepareStatement("UPDATE " + runMeta + " SET status = ? WHERE run_id = ?")) {
                    ps.setString(1, terminal.name());
                    ps.setString(2, runId);
                    return ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark run terminal " + runId, e);
        }
        evictOldestTerminalIfOverCapacity();
    }

    @Override
    public void removeRun(String runId) {
        try {
            inTransaction(conn -> {
                deleteRun(conn, runId);
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to remove run " + runId, e);
        }
    }

    @Override
    public boolean durable() {
        return true;
    }

    @Override
    public String name() {
        return "postgres";
    }

    @Override
    public int maxEffectsPerRun() {
        return maxEffectsPerRun;
    }

    /** Runtime truth: the payload column is encrypted only when a real cipher was installed. */
    public boolean encryptsAtRest() {
        return cipher != CheckpointCipher.NONE;
    }

    /** The prefix of this journal's table names, as created (lower case). */
    public String tablePrefix() {
        return prefix;
    }

    /** Visible for tests / admin: number of runs currently retained. */
    public int runCount() {
        try {
            return inTransaction(conn -> {
                try (var ps = conn.prepareStatement("SELECT COUNT(*) FROM " + runMeta);
                     var rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count runs", e);
        }
    }

    // --- helpers -----------------------------------------------------------------

    /** Deletes a run's effects, metadata and lease, under its run_meta row lock. */
    private void deleteRun(Connection conn, String runId) throws SQLException {
        try (var ps = conn.prepareStatement("SELECT run_id FROM " + runMeta + " WHERE run_id = ? FOR UPDATE")) {
            ps.setString(1, runId);
            try (var rs = ps.executeQuery()) {
                // Locked when present; a run with no metadata row is deleted all the same.
                rs.next();
            }
        }
        for (var table : List.of(effects, runMeta, runLease)) {
            try (var ps = conn.prepareStatement("DELETE FROM " + table + " WHERE run_id = ?")) {
                ps.setString(1, runId);
                ps.executeUpdate();
            }
        }
    }

    /**
     * Evicts the oldest terminal runs past {@code maxRuns}, each in a
     * transaction of its own, never a non-terminal run. Best-effort, as the
     * eviction is a bound and not part of the caller's write: a failure is
     * logged and the next write tries again.
     */
    private void evictOldestTerminalIfOverCapacity() {
        try {
            var victims = inTransaction(conn -> {
                int total;
                try (var ps = conn.prepareStatement("SELECT COUNT(*) FROM " + runMeta);
                     var rs = ps.executeQuery()) {
                    total = rs.next() ? rs.getInt(1) : 0;
                }
                var out = new ArrayList<String>();
                if (total <= maxRuns) {
                    return out;
                }
                try (var ps = conn.prepareStatement("SELECT run_id FROM " + runMeta
                        + " WHERE status IN ('COMMITTED', 'FAILED') ORDER BY created_at ASC, run_id ASC LIMIT ?")) {
                    ps.setInt(1, total - maxRuns);
                    try (var rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(rs.getString(1));
                        }
                    }
                }
                return out;
            });
            for (var runId : victims) {
                inTransaction(conn -> {
                    deleteRun(conn, runId);
                    return null;
                });
            }
        } catch (SQLException e) {
            logger.warn("Effect journal retention could not evict terminal runs ({}); the next write tries again",
                    e.toString(), e);
        }
    }

    private EffectRecord fromRow(Connection conn, ResultSet rs) throws SQLException {
        return new EffectRecord(
                rs.getString("run_id"),
                rs.getLong("seq"),
                EffectKind.valueOf(rs.getString("kind")),
                rs.getString("idempotency_key"),
                EffectStatus.valueOf(rs.getString("status")),
                rs.getString("request_digest"),
                decryptPayload(conn, rs.getString("result_payload")),
                Instant.parse(rs.getString("recorded_at")));
    }

    @FunctionalInterface
    private interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    /**
     * Runs {@code work} in a transaction of its own at {@code READ COMMITTED}
     * on a connection borrowed from the {@link DataSource}: committed when it
     * returns, rolled back when it throws. The connection's auto-commit mode
     * and isolation level are restored before it goes back to the pool.
     */
    private <T> T inTransaction(Work<T> work) throws SQLException {
        try (var conn = dataSource.getConnection()) {
            var autoCommit = conn.getAutoCommit();
            var isolation = conn.getTransactionIsolation();
            if (!autoCommit) {
                // A pool may hand the connection out mid-transaction: end it
                // before the isolation level changes.
                conn.rollback();
            }
            if (isolation != Connection.TRANSACTION_READ_COMMITTED) {
                conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            }
            conn.setAutoCommit(false);
            try {
                T result = work.run(conn);
                conn.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    conn.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            } finally {
                restore(conn, autoCommit, isolation);
            }
        }
    }

    private static void restore(Connection conn, boolean autoCommit, int isolation) {
        try {
            conn.setAutoCommit(autoCommit);
            if (isolation != Connection.TRANSACTION_READ_COMMITTED) {
                conn.setTransactionIsolation(isolation);
            }
        } catch (SQLException e) {
            // The work committed or rolled back already: report the connection's
            // state rather than fail an operation that completed.
            logger.warn("Could not restore a pooled connection's auto-commit/isolation after an effect "
                    + "journal transaction", e);
        }
    }
}
