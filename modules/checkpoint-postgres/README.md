# atmosphere-checkpoint-postgres

Two PostgreSQL stores:

- `PostgresCheckpointStore`, a JDBC-backed `CheckpointStore`. It targets
  PostgreSQL but is written against portable SQL, so the same code runs on
  Postgres and on H2's PostgreSQL-compatibility mode (which its tests use).
- `PostgresEffectJournal`, the durable-runs `EffectJournal` that several nodes
  share (see below). It is tested on PostgreSQL 16.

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
  which needs `org.xerial:sqlite-jdbc` on the classpath for runs to park. That
  file is the node's own: `durable-runs.path` must be on local disk and differ
  from every other node's. A mistyped `durable-runs.journal` (anything but
  `sqlite`, `postgres` or `memory`) fails startup. On Quarkus the journal's
  calls run on threads of their own, outside any JTA transaction of the
  request thread, and the deployment registers the journal for native
  reflection. A request thread that holds a connection enlisted in its
  transaction while the journal takes a second one needs two connections of
  the pool at once: size the pool for it.
- **Tables.** `<prefix>` (the history), `<prefix>_run_meta`,
  `<prefix>_run_lease`, `<prefix>_meta` (whether the payloads are encrypted, and
  a value encrypted under the key that checks it) and `<prefix>_node` (the
  presence of the nodes); the prefix is `effect_journal` by default, a simple
  identifier of at most 32 characters that is not a reserved word, not the
  schema-version table, and does not end in `_run`, `_meta`, `_lease` or `_node`
  (its tables would be another prefix's). The schema is created and versioned on
  construction through `SchemaMigrations` (component `<prefix>`), under a
  session-level advisory lock so nodes starting at once create it one after the
  other. The lock is taken with `pg_try_advisory_lock`, retried for at most 60
  seconds, after which the node fails to start rather than wait forever. A
  session-level lock needs one database session from lock to unlock, so a pooler
  in transaction mode (PgBouncer `pool_mode=transaction`) in front of the journal
  is not supported.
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
- **Nodes.** Each node announces itself in `<prefix>_node` with a time to live
  (the lease time), renews it while it runs and withdraws on a clean shutdown.
  A node's reconcile pass leaves a run parked by another node that is alive to
  that node (it neither drives nor holds it, nor counts it against
  `max-parked-runs`), and restores it once that node's presence expired or was
  withdrawn. Every other path that would drive a run asks the same (a timer
  fire, a resume refused because the run is parked), and a wake reads again,
  once it holds the run's lease, which node parked it: of two nodes restoring
  the same run at once, the second finds the first's park and lets go. The
  question of a parked run is pending only on the node that parked it, which
  records its answer and expires it at its deadline. Answers sent to an AI
  endpoint can arrive on any node when the cluster relay is enabled
  (`atmosphere.ai.approval.cluster-relay=true`) with a cluster broadcaster;
  otherwise route answers to the parking node (sticky sessions): another node
  answers the client with an error frame (`code` `UNKNOWN`) and records
  nothing. With the relay on, the receiving node is not told whether the
  holding node took the answer. Answers through an `AiPipeline` (A2A, AG-UI,
  agents, coordinators, in-process) are taken on their own node only. A node
  still holding a run that another live node parked since lets go of it; an
  answer reaching it there is not recorded there (it is relayed, or the
  client gets `UNKNOWN`), and the clients still following the run there see
  its replay end with an error naming the other node.
- **Clocks.** A lease and a node's presence expire by the clock of the node
  that wrote them (the journal's `Clock`, never the database's): the nodes need
  clocks that agree well within the lease time.
- **Retention.** Eviction past `maxRuns` is serialized across nodes by a
  transaction-level advisory lock and deletes a run only while it is terminal,
  so nodes evicting at once never remove a live run or more runs than are past
  the bound.
- **Encryption at rest.** As `SqliteEffectJournal`: the `result_payload` column
  is encrypted; opening a database marked encrypted with no cipher fails with
  `SqliteEffectJournal.CipherRequiredException`, and so does a payload write by
  a node with no cipher once another node marked the database. The first node
  with a key stores a constant encrypted under it (never the key) in
  `<prefix>_meta`; a node whose key does not decrypt it fails at construction
  with `PostgresEffectJournal.KeyMismatchException`, before it writes anything.
- **Ownership.** The journal borrows a connection per operation and never
  closes the `DataSource`. It owns nothing else and has no `close()`.
- **Transactions.** Each operation is a transaction of the journal's own,
  committed or rolled back before its connection goes back. The `DataSource`
  must hand out plain connections, not transaction-aware ones (a JTA-enlisting
  pool, a Spring `TransactionAwareDataSourceProxy`) whose transaction the
  journal would take over.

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
journal runs too), two nodes racing for a run's lease and step, appends,
retention and schema creation, encryption at rest and key checks, a run parked
by one node driven on by another once that node is gone, and a run parked by a
live node left to it. Those tests are skipped when Docker is unavailable, and
fail under `CI` instead.
