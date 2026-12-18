# atmosphere-checkpoint-postgres

Two PostgreSQL stores:

- `PostgresCheckpointStore`, a JDBC-backed `CheckpointStore`. It targets
  PostgreSQL but is written against portable SQL, so the same code runs on
  Postgres and on H2's PostgreSQL-compatibility mode (which its tests use).
- `PostgresEffectJournal`, the durable-runs `EffectJournal` that several nodes
  share (see below). It needs PostgreSQL 9.5 or later and is tested against a
  real PostgreSQL.

## Maven Coordinates

```xml
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-checkpoint-postgres</artifactId>
    <version>${atmosphere.version}</version>
</dependency>
```

The module pins **no JDBC driver** — the operator supplies the driver and the
pooling `DataSource`.

## Usage

```java
var store = new PostgresCheckpointStore(dataSource);            // table "checkpoints"
var store = new PostgresCheckpointStore(dataSource, "cp_prod"); // custom table
store.start();                                                  // creates/migrates the schema
```

- **Ownership**: the store never closes the `DataSource` — it did not create it.
  `stop()` releases only what the store registered (its listeners).
- **Bounded**: at most `DEFAULT_MAX_SNAPSHOTS` (10 000) retained snapshots,
  oldest pruned on save — the same policy as `InMemoryCheckpointStore` and
  `SqliteCheckpointStore`.
- **Encryption at rest**: pass an `AesGcmCheckpointCipher` to encrypt the
  `state_json` / `metadata_json` columns; the plaintext default logs a warning
  on `start()`.
- **Portable upsert**: `DELETE`-then-`INSERT` inside one transaction, not
  Postgres-only `ON CONFLICT`.

## `PostgresEffectJournal`: durable runs shared by several nodes

`SqliteEffectJournal` (in `atmosphere-checkpoint`) keeps a durable run's effect
history in one node's file, so a run that node released (parked on a
`HumanDesk` question) or left behind (it crashed) can be driven on by that node
only. `PostgresEffectJournal` keeps it in a database every node shares, with the
same contract and semantics: two-phase `appendPending`/`commit`, `markFailed`
that never demotes a committed step, `commitIfPending`, `lookupCommitted`,
`fold`, `pendingSteps`/`committedSteps` paging, the per-run effect cap,
terminal-only retention, the single-writer lease with `renewLease`, and
`CheckpointCipher` encryption of the payload column.

```java
var journal = new PostgresEffectJournal(dataSource);                       // plaintext, startup WARN
var journal = new PostgresEffectJournal(dataSource, 10_000, 2_000,
        AesGcmCheckpointCipher.fromBase64(System.getenv("RUNS_KEY")));     // encrypted payloads
var journal = new PostgresEffectJournal(dataSource, "runs_prod", 10_000, 2_000,
        Clock.systemUTC(), cipher);                                       // table prefix, clock
```

- **Hosts.** The Spring Boot starters and the Quarkus extensions build it with
  `atmosphere.durable-runs.journal=postgres` (`quarkus.atmosphere.durable-runs.journal=postgres`),
  over the application's `DataSource` bean (Spring Boot) or default datasource
  (Quarkus), with the cipher of `durable-runs.encryption-key` (or, on Spring
  Boot, a `CheckpointCipher` bean). With no module or datasource, or a journal
  that fails to open, startup fails: there is no fallback to another journal.
  The node's durable timers stay in a SQLite file at `<durable-runs.path>.timers`,
  which needs `org.xerial:sqlite-jdbc` on the classpath for runs to park.
- **Tables.** `<prefix>` (the history), `<prefix>_run_meta`,
  `<prefix>_run_lease` and `<prefix>_meta` (whether the payloads are encrypted);
  the prefix is `effect_journal` by default, a simple identifier of at most 32
  characters. The schema is created and versioned on construction through
  `SchemaMigrations` (component `<prefix>`), under a session-level advisory lock
  so nodes starting at once create it one after the other.
- **Concurrency.** Each operation is one transaction at `READ COMMITTED`, set
  for the transaction and restored after. `claimLease` is one
  `INSERT ... ON CONFLICT (run_id) DO UPDATE ... WHERE expires_at <= now OR owner = me`,
  won when it inserted or updated the row; `commitIfPending` is one
  `UPDATE ... WHERE status <> 'COMMITTED'`; `renewLease` and `releaseLease` are
  conditioned on the owner. PostgreSQL re-checks the condition of a row another
  transaction was changing once that transaction ends, so of two nodes the
  second finds the lease taken or the step committed. `appendPending` locks the
  run's `run_meta` row (`SELECT ... FOR UPDATE`), which serializes the appends of
  one run across nodes: `seq` stays gap-free and the cap holds.
- **Clocks.** A lease expires by the clock of the node that wrote it: the nodes
  need clocks that agree well within the lease time.
- **Encryption at rest.** As `SqliteEffectJournal`: the `result_payload` column
  is encrypted; opening a database marked encrypted with no cipher fails with
  `SqliteEffectJournal.CipherRequiredException`; a wrong key fails the read.
- **Ownership.** The journal borrows a connection per operation and never
  closes the `DataSource`. It owns nothing else and has no `close()`.

## Schema versioning

`start()` stamps the schema version through
`org.atmosphere.checkpoint.SchemaMigrations` (reused directly from
`atmosphere-checkpoint`). The version lives in a shared
`atmosphere_schema_version (component, version)` table keyed by the **table
name**, so several stores over different tables in one database version
independently.

- Fresh database → every step runs, final version stamped.
- Unstamped table that already exists → adopted as version 1, later steps run
  (this is how a pre-versioning deployment upgrades in place).
- Already current → no-op.
- Stamped **newer** than this build → `start()` refuses with an
  `IllegalStateException` naming the database, the found version, and the
  supported version, rather than mis-reading a newer schema.

The `checkpoints` schema is at **version 2**: step 1→2 adds the `state_type`
column (`ALTER TABLE … ADD COLUMN IF NOT EXISTS`). To add a migration, append
one idempotent step to the list in `start()` — never edit or reorder an
existing step — and update `PostgresCheckpointStoreSchemaVersionTest`.

See `modules/checkpoint/README.md` for the full convention.

## Requirements

Java 21+, a JSR-221 `DataSource`. `PostgresCheckpointStore` is tested against H2
in PostgreSQL mode. `PostgresEffectJournal` is tested against PostgreSQL 16 in a
Testcontainers container: the shared `EffectJournal` contract
(`AbstractEffectJournalContractTest` in `atmosphere-ai-test`, which the SQLite
journal runs too), two nodes racing for a run's lease and step, appends and
schema creation, encryption at rest, and a run parked by one node driven on by
another. Those tests are skipped when Docker is unavailable, and fail under `CI`
instead.
