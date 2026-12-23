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

import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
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
import java.util.concurrent.locks.ReentrantLock;

/**
 * Crash-durable {@link EffectJournal} backed by an embedded SQLite database — the
 * default deterministic-replay backend. Deliberately a <em>separate</em> store
 * from {@link SqliteCheckpointStore} (its own db file and tables): the checkpoint
 * store's global oldest-first prune would delete mid-history, it has no monotonic
 * sequence column, and its {@code INSERT OR REPLACE} upsert has no compare-and-set
 * lease — none of which an effect history can tolerate.
 *
 * <h2>Schema</h2>
 *
 * <ul>
 *   <li>{@code effect_journal} — the append-only history; {@code PRIMARY KEY
 *       (run_id, seq)} with a monotonic per-run {@code seq} as the fold order and
 *       {@code UNIQUE(run_id, idempotency_key)} for the two-phase memo.</li>
 *   <li>{@code run_meta} — per-run status + creation time; retention evicts only
 *       <em>terminal</em> runs, oldest first, never an in-flight run.</li>
 *   <li>{@code run_lease} — the single-writer lease, claimed via an atomic
 *       conditional UPSERT so a rolling redeploy cannot double-drive a run.</li>
 * </ul>
 *
 * <h2>Encryption at rest</h2>
 *
 * A {@link CheckpointCipher} installed at construction (for example an
 * {@link AesGcmCheckpointCipher}) encrypts the {@code result_payload} column —
 * the committed effect payloads (prompt and run seeds, LLM rounds, tool
 * results, model turns, memory-write markers, agent-call results) and the
 * reason {@link #markFailed} records — on write, and decrypts it on every read.
 * The other columns stay in clear: run ids, sequence numbers, effect kinds,
 * statuses, timestamps, idempotency keys and request digests (both SHA-256
 * hashes of the effect inputs), and the {@code run_meta} (run status, creation
 * time) and {@code run_lease} (owner, expiry) tables.
 * A row written without a cipher still reads once one is installed (the
 * cipher passes a value without its envelope prefix through), but it is not
 * re-encrypted; a legacy plaintext value that itself starts with the
 * {@link AesGcmCheckpointCipher#PREFIX envelope prefix} cannot be told apart
 * from ciphertext and fails its read. A value that does not decrypt (wrong
 * key, tampered data) fails the read with an {@link IllegalStateException}; it
 * is never returned as a payload. Opening with a cipher records that in the
 * file ({@code effect_journal_meta}); opening such a file again with no cipher
 * fails at construction with a {@link CipherRequiredException} rather than
 * replay ciphertext, and so does a read, by a journal with no cipher, of a
 * value with the envelope prefix once another process sharing the file has
 * marked it. With no cipher and no such record, every stored value reads back
 * unchanged. The default,
 * {@link CheckpointCipher#NONE}, stores payloads in clear and logs a startup
 * WARN; {@link #encryptsAtRest()} reports the posture.
 *
 * <h2>Ownership (Correctness Invariant #1)</h2>
 *
 * The journal opens and owns its own {@link Connection}; {@link #close()} closes
 * it. It never touches a connection it did not create.
 *
 * <h2>Backpressure (Correctness Invariant #3)</h2>
 *
 * {@link #appendPending} rejects past {@link #maxEffectsPerRun()} (failing the
 * run, never dropping recorded effects); run retention is bounded by
 * {@code maxRuns} over terminal runs only.
 *
 * @since 4.0
 */
public final class SqliteEffectJournal implements EffectJournal, AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(SqliteEffectJournal.class);

    /** Default cap on retained runs (terminal runs evicted oldest-first past this). */
    public static final int DEFAULT_MAX_RUNS = 10_000;

    /** Default hard per-run effect cap, matching {@code durable-runs.max-effects-per-run}. */
    public static final int DEFAULT_MAX_EFFECTS_PER_RUN = 2_000;

    private static final String RUN_META_RUNNING = "RUNNING";

    /** Marker row recording that the file's payloads are encrypted. */
    private static final String PAYLOAD_CIPHER_KEY = "payload_cipher";
    private static final String PAYLOAD_CIPHER_ENCRYPTED = "encrypted";

    private final Connection connection;
    private final int maxRuns;
    private final int maxEffectsPerRun;
    private final Clock clock;
    private final CheckpointCipher cipher;

    private final ReentrantLock lock = new ReentrantLock();

    /**
     * Thrown when the journal file holds encrypted payloads but no cipher is
     * installed: at construction, or on a read when another process installed
     * a cipher on the same file after this one opened it. A host must let it
     * fail startup rather than fall back to another journal, since falling
     * back would silently drop the recorded runs. The other journals of the
     * checkpoint modules that encrypt with a {@link CheckpointCipher} (the
     * PostgreSQL one) throw it in the same cases, so a host recognises the
     * refusal by one type.
     */
    public static final class CipherRequiredException extends IllegalStateException {
        /**
         * @param message why the journal refused, never a key or a payload
         */
        public CipherRequiredException(String message) {
            super(message);
        }
    }

    /** Open at the given file with default bounds and the system clock. */
    public SqliteEffectJournal(Path dbPath) {
        this(dbPath, DEFAULT_MAX_RUNS, DEFAULT_MAX_EFFECTS_PER_RUN, Clock.systemUTC());
    }

    /**
     * Open at the given file with default bounds, the system clock and an
     * encryption-at-rest {@link CheckpointCipher} applied to the payload column.
     */
    public SqliteEffectJournal(Path dbPath, CheckpointCipher cipher) {
        this(dbPath, DEFAULT_MAX_RUNS, DEFAULT_MAX_EFFECTS_PER_RUN, Clock.systemUTC(), cipher);
    }

    /** Open at the given file with explicit bounds and the system clock. */
    public SqliteEffectJournal(Path dbPath, int maxRuns, int maxEffectsPerRun) {
        this(dbPath, maxRuns, maxEffectsPerRun, Clock.systemUTC());
    }

    /**
     * Open at the given file with explicit bounds, the system clock and an
     * encryption-at-rest {@link CheckpointCipher} applied to the payload column
     * — see {@link AesGcmCheckpointCipher}. Pass {@link CheckpointCipher#NONE}
     * for the plaintext default.
     */
    public SqliteEffectJournal(Path dbPath, int maxRuns, int maxEffectsPerRun, CheckpointCipher cipher) {
        this(dbPath, maxRuns, maxEffectsPerRun, Clock.systemUTC(), cipher);
    }

    /** Test/diagnostic constructor with an injectable clock for lease-expiry control. */
    public SqliteEffectJournal(Path dbPath, int maxRuns, int maxEffectsPerRun, Clock clock) {
        this(dbPath, maxRuns, maxEffectsPerRun, clock, CheckpointCipher.NONE);
    }

    /**
     * Test/diagnostic constructor with an injectable clock and an
     * encryption-at-rest {@link CheckpointCipher} ({@code null} means
     * {@link CheckpointCipher#NONE}).
     */
    public SqliteEffectJournal(Path dbPath, int maxRuns, int maxEffectsPerRun, Clock clock,
                               CheckpointCipher cipher) {
        if (maxRuns <= 0) {
            throw new IllegalArgumentException("maxRuns must be > 0, got " + maxRuns);
        }
        if (maxEffectsPerRun <= 0) {
            throw new IllegalArgumentException("maxEffectsPerRun must be > 0, got " + maxEffectsPerRun);
        }
        this.maxRuns = maxRuns;
        this.maxEffectsPerRun = maxEffectsPerRun;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.cipher = cipher != null ? cipher : CheckpointCipher.NONE;
        var jdbcUrl = toJdbcUrl(dbPath);
        try {
            this.connection = DriverManager.getConnection(jdbcUrl);
            try {
                connection.setAutoCommit(true);
                createSchema();
            } catch (SQLException | RuntimeException e) {
                // The journal never escapes the failed constructor, so close
                // the connection it created (Correctness Invariant #2) —
                // including on a schema-version refusal, which propagates as-is.
                try {
                    connection.close();
                } catch (SQLException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to open SQLite effect journal: " + dbPath, e);
        }
        if (this.cipher == CheckpointCipher.NONE) {
            logger.warn("SqliteEffectJournal persists effect payloads as PLAINTEXT at rest in {} — "
                    + "prompt and run seeds, LLM rounds, tool results and raw model output (taken "
                    + "before guardrails and output filters) land unmasked in that file, readable by "
                    + "anything with filesystem access. Fix: new SqliteEffectJournal(path, maxRuns, "
                    + "maxEffectsPerRun, new AesGcmCheckpointCipher(key)). The posture is also readable "
                    + "at runtime via SqliteEffectJournal.encryptsAtRest(), so it can be asserted "
                    + "rather than trusted to this log line.", jdbcUrl);
        }
    }

    private static String toJdbcUrl(Path dbPath) {
        var abs = dbPath.toAbsolutePath();
        var parent = abs.getParent();
        if (parent != null) {
            try {
                java.nio.file.Files.createDirectories(parent);
            } catch (java.io.IOException e) {
                throw new IllegalStateException("Cannot create directory: " + parent, e);
            }
        }
        return "jdbc:sqlite:" + abs;
    }

    private void createSchema() throws SQLException {
        SchemaMigrations.migrate(connection, "effect_journal", List.of(conn -> {
            try (var stmt = conn.createStatement()) {
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS effect_journal (
                        run_id TEXT NOT NULL,
                        seq INTEGER NOT NULL,
                        kind TEXT NOT NULL,
                        idempotency_key TEXT NOT NULL,
                        status TEXT NOT NULL,
                        request_digest TEXT,
                        result_payload TEXT,
                        recorded_at TEXT NOT NULL,
                        PRIMARY KEY (run_id, seq),
                        UNIQUE (run_id, idempotency_key)
                    )""");
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS run_meta (
                        run_id TEXT PRIMARY KEY,
                        status TEXT NOT NULL,
                        created_at INTEGER NOT NULL
                    )""");
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS run_lease (
                        run_id TEXT PRIMARY KEY,
                        owner TEXT NOT NULL,
                        expires_at INTEGER NOT NULL
                    )""");
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_run_meta_status_created "
                        + "ON run_meta(status, created_at)");
            }
        }));
        createPendingIndex();
        checkPayloadCipherMarker();
    }

    /**
     * Partial indexes over the pending steps and the committed human-input
     * steps, which {@link #pendingSteps} and {@link #committedSteps} page
     * through without scanning the history. Additive and outside the
     * versioned schema, like the cipher marker table, so a build that
     * predates it still opens the file.
     */
    private void createPendingIndex() throws SQLException {
        try (var stmt = connection.createStatement()) {
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_effect_journal_pending "
                    + "ON effect_journal(kind, run_id, seq) WHERE status = 'PENDING'");
            // The committed human-input steps, which committedSteps pages through
            // to find the runs whose question ended but that were never
            // driven on. Narrowed to that kind: committed steps of every kind are
            // most of the history.
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_effect_journal_committed_human_input "
                    + "ON effect_journal(run_id, seq) WHERE status = 'COMMITTED' AND kind = '"
                    + EffectKind.HUMAN_INPUT.name() + "'");
        }
    }

    /**
     * Records in the file that its payloads are encrypted, and refuses to open
     * an encrypted file with no cipher. The posture lives in the file rather
     * than being guessed from a value's prefix: with no cipher the payload
     * column holds uncontrolled text (tool results, model output), which may
     * itself start with the cipher's envelope prefix and must read back as is.
     * The marker table is additive and outside the versioned schema, so a
     * build that predates it still opens the file.
     */
    private void checkPayloadCipherMarker() throws SQLException {
        try (var stmt = connection.createStatement()) {
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS effect_journal_meta (
                    meta_key TEXT PRIMARY KEY,
                    meta_value TEXT NOT NULL
                )""");
        }
        if (cipher != CheckpointCipher.NONE) {
            try (var ps = connection.prepareStatement("INSERT OR IGNORE INTO effect_journal_meta "
                    + "(meta_key, meta_value) VALUES (?, ?)")) {
                ps.setString(1, PAYLOAD_CIPHER_KEY);
                ps.setString(2, PAYLOAD_CIPHER_ENCRYPTED);
                ps.executeUpdate();
            }
            return;
        }
        try (var ps = connection.prepareStatement(
                "SELECT meta_value FROM effect_journal_meta WHERE meta_key = ?")) {
            ps.setString(1, PAYLOAD_CIPHER_KEY);
            try (var rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw new CipherRequiredException("SQLite effect journal was opened with a cipher "
                            + "before and holds encrypted payloads, but no cipher is installed: "
                            + "refusing to open it rather than replay ciphertext as payloads. Open it "
                            + "with the key it was written with.");
                }
            }
        }
    }

    /**
     * Decrypts a stored payload. With no cipher, a value that starts with the
     * envelope prefix is data unless the file was marked encrypted after this
     * journal opened it (another process sharing the file installed a cipher):
     * then it fails the read rather than replay ciphertext as a payload.
     */
    private String decryptPayload(String stored) throws SQLException {
        if (cipher == CheckpointCipher.NONE && stored != null
                && stored.startsWith(AesGcmCheckpointCipher.PREFIX) && markedEncrypted()) {
            throw new CipherRequiredException("Effect journal payload is encrypted but no cipher is "
                    + "installed: open the journal with the key it was written with");
        }
        return cipher.decrypt(stored);
    }

    private boolean markedEncrypted() throws SQLException {
        try (var ps = connection.prepareStatement(
                "SELECT 1 FROM effect_journal_meta WHERE meta_key = ?")) {
            ps.setString(1, PAYLOAD_CIPHER_KEY);
            try (var rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    @Override
    public long appendPending(String runId, EffectKind kind,
                              String idempotencyKey, String requestDigest) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        lock.lock();
        try {
            boolean newRun = ensureRunMeta(runId);

            // Idempotent re-append: an existing key returns its recorded seq.
            var existing = seqForKey(runId, idempotencyKey);
            if (existing >= 0) {
                return existing;
            }
            if (effectCount(runId) >= maxEffectsPerRun) {
                throw new RejectedExecutionException("Effect cap exceeded for run " + runId
                        + " (maxEffectsPerRun=" + maxEffectsPerRun + "); failing the run rather "
                        + "than dropping recorded effects");
            }
            long seq = nextSeq(runId);
            try (var ps = connection.prepareStatement("INSERT INTO effect_journal "
                    + "(run_id, seq, kind, idempotency_key, status, request_digest, "
                    + "result_payload, recorded_at) VALUES (?, ?, ?, ?, 'PENDING', ?, NULL, ?)")) {
                ps.setString(1, runId);
                ps.setLong(2, seq);
                ps.setString(3, kind.name());
                ps.setString(4, idempotencyKey);
                ps.setString(5, requestDigest);
                ps.setString(6, clock.instant().toString());
                ps.executeUpdate();
            }
            if (newRun) {
                evictOldestTerminalIfOverCapacity();
            }
            return seq;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to append effect for run " + runId, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void commit(String runId, String idempotencyKey, String resultPayload) {
        lock.lock();
        try {
            int updated = updateStatus(runId, idempotencyKey, EffectStatus.COMMITTED, resultPayload);
            if (updated == 0) {
                throw new IllegalStateException("commit without appendPending for key "
                        + idempotencyKey + " in run " + runId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to commit effect for run " + runId, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean supportsCommitIfPending() {
        return true;
    }

    /**
     * One conditional {@code UPDATE ... WHERE status <> 'COMMITTED'}, so the
     * check and the commit are atomic for every process sharing the file, not
     * only under this instance's lock. The payload is encrypted as
     * {@link #commit} encrypts it; a cipher failure propagates and leaves the
     * row untouched.
     */
    @Override
    public boolean commitIfPending(String runId, String idempotencyKey, String resultPayload) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        lock.lock();
        try (var ps = connection.prepareStatement("UPDATE effect_journal "
                + "SET status = ?, result_payload = ? "
                + "WHERE run_id = ? AND idempotency_key = ? AND status <> ?")) {
            ps.setString(1, EffectStatus.COMMITTED.name());
            ps.setString(2, cipher.encrypt(resultPayload));
            ps.setString(3, runId);
            ps.setString(4, idempotencyKey);
            ps.setString(5, EffectStatus.COMMITTED.name());
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to commit effect for run " + runId, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void markFailed(String runId, String idempotencyKey, String reason) {
        lock.lock();
        try {
            // Never demote a committed effect: a COMMITTED→FAILED flip would
            // re-run the recorded side effect on resume. Guards the
            // expiry-timer-vs-decision race (Correctness Invariant #2).
            int updated;
            try (var ps = connection.prepareStatement("UPDATE effect_journal "
                    + "SET status = ?, result_payload = ? "
                    + "WHERE run_id = ? AND idempotency_key = ? AND status != ?")) {
                ps.setString(1, EffectStatus.FAILED.name());
                ps.setString(2, cipher.encrypt(reason));
                ps.setString(3, runId);
                ps.setString(4, idempotencyKey);
                ps.setString(5, EffectStatus.COMMITTED.name());
                updated = ps.executeUpdate();
            }
            if (updated == 0) {
                // Best-effort: never mask the original failure with a journal error.
                logger.trace("markFailed without appendPending for key {} in run {}",
                        idempotencyKey, runId);
            }
        } catch (SQLException e) {
            // Same rationale: a journal error here must not replace the real cause.
            logger.warn("Failed to mark effect FAILED for run {} (key {})", runId, idempotencyKey, e);
        } catch (RuntimeException e) {
            // The cipher failed to encrypt the reason (encrypt runs before the
            // update, so the row is untouched): same rationale, and the reason
            // is never stored in clear instead.
            logger.warn("Failed to encrypt the failure reason for run {} (key {}); effect not marked FAILED",
                    runId, idempotencyKey, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<EffectRecord> lookupCommitted(String runId, String idempotencyKey) {
        lock.lock();
        try (var ps = connection.prepareStatement("SELECT * FROM effect_journal "
                + "WHERE run_id = ? AND idempotency_key = ? AND status = 'COMMITTED'")) {
            ps.setString(1, runId);
            ps.setString(2, idempotencyKey);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(fromRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to look up effect for run " + runId, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<EffectRecord> fold(String runId) {
        lock.lock();
        try (var ps = connection.prepareStatement(
                "SELECT * FROM effect_journal WHERE run_id = ? ORDER BY seq ASC")) {
            ps.setString(1, runId);
            var out = new ArrayList<EffectRecord>();
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(fromRow(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to fold run " + runId, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean listsPendingSteps() {
        return true;
    }

    @Override
    public PendingPage pendingSteps(EffectKind kind, int limit, PendingCursor after) {
        Objects.requireNonNull(kind, "kind");
        // The kind is bound: the partial index covers every pending step.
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
        // input): only then does SQLite use the partial index of the committed
        // human-input steps for that kind. Any other kind is read without it.
        return steps("e.kind = '" + kind.name() + "'", null, EffectStatus.COMMITTED, limit, after);
    }

    /**
     * The steps of {@code status} of runs not marked terminal, the kind
     * matched by {@code kindClause}, bound to {@code boundKind} when it holds
     * a parameter. Keyset paging on (run_id, seq), the order the partial
     * indexes keep; a run marked terminal (run_meta status other than
     * RUNNING) is left out.
     */
    private PendingPage steps(String kindClause, EffectKind boundKind, EffectStatus status, int limit,
                              PendingCursor after) {
        EffectJournal.checkPendingLimit(limit);
        var sql = "SELECT e.* FROM effect_journal e JOIN run_meta m ON m.run_id = e.run_id "
                + "WHERE " + kindClause + " AND e.status = '" + status.name() + "' AND m.status = ? "
                + (after == null ? "" : "AND (e.run_id > ? OR (e.run_id = ? AND e.seq > ?)) ")
                + "ORDER BY e.run_id ASC, e.seq ASC LIMIT ?";
        lock.lock();
        try (var ps = connection.prepareStatement(sql)) {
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
                    out.add(fromRow(rs));
                }
            }
            return PendingPage.of(out, limit);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list " + status + " steps", e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean claimLease(String runId, String owner, Duration ttl) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(ttl, "ttl");
        lock.lock();
        try {
            long now = clock.millis();
            long expires = now + ttl.toMillis();
            // Atomic conditional UPSERT: take the lease only if it is unheld,
            // expired, or already ours. The DO UPDATE WHERE clause is the
            // compare-and-set the CheckpointStore upsert cannot express.
            try (var ps = connection.prepareStatement("INSERT INTO run_lease "
                    + "(run_id, owner, expires_at) VALUES (?, ?, ?) "
                    + "ON CONFLICT(run_id) DO UPDATE SET owner = ?, expires_at = ? "
                    + "WHERE expires_at <= ? OR owner = ?")) {
                ps.setString(1, runId);
                ps.setString(2, owner);
                ps.setLong(3, expires);
                ps.setString(4, owner);
                ps.setLong(5, expires);
                ps.setLong(6, now);
                ps.setString(7, owner);
                ps.executeUpdate();
            }
            // Whoever now owns the row won; read it back to report truthfully.
            try (var ps = connection.prepareStatement(
                    "SELECT owner FROM run_lease WHERE run_id = ?")) {
                ps.setString(1, runId);
                try (var rs = ps.executeQuery()) {
                    return rs.next() && owner.equals(rs.getString("owner"));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to claim lease for run " + runId, e);
        } finally {
            lock.unlock();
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
        lock.lock();
        try (var ps = connection.prepareStatement(
                "UPDATE run_lease SET expires_at = ? WHERE run_id = ? AND owner = ?")) {
            // Extends only the owner's own record: a claim by another owner
            // replaced it, a release or removal deleted it.
            ps.setLong(1, clock.millis() + ttl.toMillis());
            ps.setString(2, runId);
            ps.setString(3, owner);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to renew lease for run " + runId, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void releaseLease(String runId, String owner) {
        lock.lock();
        try (var ps = connection.prepareStatement(
                "DELETE FROM run_lease WHERE run_id = ? AND owner = ?")) {
            ps.setString(1, runId);
            ps.setString(2, owner);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to release lease for run " + runId, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void markTerminal(String runId, EffectStatus terminal) {
        if (terminal == EffectStatus.PENDING) {
            throw new IllegalArgumentException("terminal status must be COMMITTED or FAILED");
        }
        lock.lock();
        try {
            try (var ps = connection.prepareStatement(
                    "UPDATE run_meta SET status = ? WHERE run_id = ?")) {
                ps.setString(1, terminal.name());
                ps.setString(2, runId);
                ps.executeUpdate();
            }
            evictOldestTerminalIfOverCapacity();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark run terminal " + runId, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void removeRun(String runId) {
        lock.lock();
        try {
            deleteRun(runId);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to remove run " + runId, e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean durable() {
        return true;
    }

    @Override
    public String name() {
        return "sqlite";
    }

    @Override
    public int maxEffectsPerRun() {
        return maxEffectsPerRun;
    }

    /**
     * Runtime truth: the payload column is encrypted only when a real cipher
     * was installed. Reported rather than logged-and-forgotten, so an info
     * surface or a test can show the actual posture instead of trusting a
     * startup line.
     */
    public boolean encryptsAtRest() {
        return cipher != CheckpointCipher.NONE;
    }

    /** Visible for tests / admin: number of runs currently retained. */
    public int runCount() {
        lock.lock();
        try (var ps = connection.prepareStatement("SELECT COUNT(*) FROM run_meta");
             var rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count runs", e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            connection.close();
        } catch (SQLException e) {
            logger.warn("Error closing SQLite effect journal connection", e);
        } finally {
            lock.unlock();
        }
    }

    // --- helpers (all called under the lock) ---------------------------------

    private boolean ensureRunMeta(String runId) throws SQLException {
        try (var ps = connection.prepareStatement("INSERT OR IGNORE INTO run_meta "
                + "(run_id, status, created_at) VALUES (?, ?, ?)")) {
            ps.setString(1, runId);
            ps.setString(2, RUN_META_RUNNING);
            ps.setLong(3, clock.millis());
            return ps.executeUpdate() > 0;
        }
    }

    private long seqForKey(String runId, String idempotencyKey) throws SQLException {
        try (var ps = connection.prepareStatement(
                "SELECT seq FROM effect_journal WHERE run_id = ? AND idempotency_key = ?")) {
            ps.setString(1, runId);
            ps.setString(2, idempotencyKey);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("seq") : -1L;
            }
        }
    }

    private int effectCount(String runId) throws SQLException {
        try (var ps = connection.prepareStatement(
                "SELECT COUNT(*) FROM effect_journal WHERE run_id = ?")) {
            ps.setString(1, runId);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private long nextSeq(String runId) throws SQLException {
        try (var ps = connection.prepareStatement(
                "SELECT COALESCE(MAX(seq), -1) + 1 FROM effect_journal WHERE run_id = ?")) {
            ps.setString(1, runId);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private int updateStatus(String runId, String idempotencyKey,
                             EffectStatus status, String payload) throws SQLException {
        try (var ps = connection.prepareStatement("UPDATE effect_journal "
                + "SET status = ?, result_payload = ? WHERE run_id = ? AND idempotency_key = ?")) {
            ps.setString(1, status.name());
            ps.setString(2, cipher.encrypt(payload));
            ps.setString(3, runId);
            ps.setString(4, idempotencyKey);
            return ps.executeUpdate();
        }
    }

    private void deleteRun(String runId) throws SQLException {
        try (var ps = connection.prepareStatement(
                "DELETE FROM effect_journal WHERE run_id = ?")) {
            ps.setString(1, runId);
            ps.executeUpdate();
        }
        try (var ps = connection.prepareStatement("DELETE FROM run_meta WHERE run_id = ?")) {
            ps.setString(1, runId);
            ps.executeUpdate();
        }
        try (var ps = connection.prepareStatement("DELETE FROM run_lease WHERE run_id = ?")) {
            ps.setString(1, runId);
            ps.executeUpdate();
        }
    }

    private void evictOldestTerminalIfOverCapacity() throws SQLException {
        int total;
        try (var ps = connection.prepareStatement("SELECT COUNT(*) FROM run_meta");
             var rs = ps.executeQuery()) {
            total = rs.next() ? rs.getInt(1) : 0;
        }
        if (total <= maxRuns) {
            return;
        }
        // Evict only TERMINAL runs, oldest first — a non-terminal (in-flight)
        // run's history is never evicted, so a resume anchor cannot be lost.
        var victims = new ArrayList<String>();
        try (var ps = connection.prepareStatement("SELECT run_id FROM run_meta "
                + "WHERE status IN ('COMMITTED', 'FAILED') ORDER BY created_at ASC LIMIT ?")) {
            ps.setInt(1, total - maxRuns);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    victims.add(rs.getString("run_id"));
                }
            }
        }
        for (var runId : victims) {
            deleteRun(runId);
        }
    }

    private EffectRecord fromRow(ResultSet rs) throws SQLException {
        return new EffectRecord(
                rs.getString("run_id"),
                rs.getLong("seq"),
                EffectKind.valueOf(rs.getString("kind")),
                rs.getString("idempotency_key"),
                EffectStatus.valueOf(rs.getString("status")),
                rs.getString("request_digest"),
                decryptPayload(rs.getString("result_payload")),
                Instant.parse(rs.getString("recorded_at")));
    }
}
