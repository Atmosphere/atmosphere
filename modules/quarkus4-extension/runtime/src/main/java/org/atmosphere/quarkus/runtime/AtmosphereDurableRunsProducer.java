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
package org.atmosphere.quarkus.runtime;

import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import org.atmosphere.ai.resume.DurableRunConfig;
import org.atmosphere.ai.resume.DurableRunSpine;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.ParkTimers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;

/**
 * Quarkus port of the Spring Boot starter's {@code DurableRunSpineInstaller}
 * (in {@code AtmosphereAiAutoConfiguration}). When {@code atmosphere-ai} is on
 * the classpath the deployment processor registers this bean. On startup, when
 * {@code quarkus.atmosphere.durable-runs.enabled=true} — or the agent-harness
 * preset implies it ({@code quarkus.atmosphere.ai.harness.enabled=true}
 * unless the operator opts out with
 * {@code quarkus.atmosphere.ai.harness.durable-runs=false}) — it resolves an
 * {@link EffectJournal} and installs the effect-journal-backed
 * {@link DurableRunSpine} on the application's {@link DurableRuns}, so committed LLM
 * rounds and tool calls replay deterministically after a crash.
 *
 * <p>The journal is resolved as: a user-supplied {@link EffectJournal} CDI bean,
 * else, with {@code quarkus.atmosphere.durable-runs.journal=postgres}, the
 * PostgreSQL journal of {@code atmosphere-checkpoint-postgres} over the
 * application's default {@code javax.sql.DataSource} bean, shared by every node
 * of the application (a missing module or datasource, or a journal that fails
 * to open, fails startup), else the bundled crash-durable SQLite store when the
 * optional {@code atmosphere-checkpoint} module is present, else the in-memory
 * journal with a NOT-crash-durable warning (Correctness Invariant #5).</p>
 *
 * <p>The bundled SQLite and PostgreSQL journals encrypt their payloads at rest with an
 * {@code AesGcmCheckpointCipher} built from
 * {@code quarkus.atmosphere.durable-runs.encryption-key}, a run-time key (see
 * {@link AtmosphereRuntimeConfig}); unset, the payloads are stored in clear and
 * the journal logs a startup WARN. A malformed key fails startup rather than
 * fall back to a plaintext or in-memory journal. Unlike the Spring starter, a
 * {@code CheckpointCipher} CDI bean is not looked up: the key is the only
 * way to configure the bundled journal's cipher here.</p>
 *
 * <p>Beside the bundled SQLite or PostgreSQL journal, the durable timers this
 * bean starts (in a SQLite store of this node at {@code <path>.timers})
 * also install the application's park timers ({@code DurableParkTimers}): a
 * {@code HumanDesk} question that outlives its turn parks its run, which its
 * answer or its deadline wakes, after a restart too. A user-supplied
 * {@link EffectJournal} bean or the in-memory journal parks nothing.
 * {@code quarkus.atmosphere.ai.human.max-parked-runs} (run time, see
 * {@link AtmosphereRuntimeConfig}) bounds the parked runs; {@code 0} turns
 * parking off for new questions.</p>
 *
 * <p>{@link #onShutdown(ShutdownEvent)} uninstalls the park timers, removes the
 * spine and closes a journal
 * this bean created (but never a user-supplied bean) so a Quarkus dev-mode live
 * reload does not leak the previous journal — symmetric to
 * {@code DisposableBean.destroy()} in the Spring configuration (Ownership,
 * Correctness Invariant #1).</p>
 */
@ApplicationScoped
public class AtmosphereDurableRunsProducer {

    private static final Logger logger =
            LoggerFactory.getLogger(AtmosphereDurableRunsProducer.class);

    /** The journal's refusal to open an encrypted file with no cipher. */
    private static final String CIPHER_REQUIRED_EXCEPTION =
            "org.atmosphere.checkpoint.SqliteEffectJournal$CipherRequiredException";

    /** The values of {@code quarkus.atmosphere.durable-runs.journal}, compared ignoring case. */
    static final java.util.Set<String> JOURNALS = java.util.Set.of("sqlite", "postgres", "memory");

    @Inject
    AtmosphereConfig config;

    // The journal encryption key: a secret, so read at run time, never
    // recorded at build time with the rest of the durable-runs keys.
    @Inject
    AtmosphereRuntimeConfig runtimeConfig;

    // Instance<> is always satisfiable, so an absent EffectJournal bean does not
    // make this producer's injection unresolvable; isResolvable() == exactly one.
    @Inject
    Instance<EffectJournal> journalInstance;

    // The database of journal=postgres: the application's default datasource,
    // looked up only for that journal. Instance<> for the same reason as above.
    @Inject
    Instance<javax.sql.DataSource> dataSourceInstance;

    // Set when the bundled SQLite or PostgreSQL journal opened: the path the
    // durable timers' SQLite store is put beside (<path>.timers), for the
    // approval-expiry backstop (registre#26) and the park timers.
    private String timersBasePath;
    // Timer service + store the expiry wiring created; closed on shutdown
    // (Invariant #1).
    private java.util.List<AutoCloseable> expiryCloseables = java.util.List.of();
    // The park timers built over that timer service, before it started; null
    // unless the timers started beside the bundled SQLite or PostgreSQL journal.
    private volatile ParkTimers parkTimers;
    // The park timers installed on the application once the framework was up:
    // shutdown uninstalls them before the timer service closes.
    private volatile ParkTimers installedParkTimers;
    // Non-null only when this bean created the journal — so onShutdown() closes a
    // journal we own but never a user-supplied bean (Correctness Invariant #1).
    private volatile EffectJournal ownedJournal;
    private volatile boolean installed;
    // The spine this bean built, and the application it was installed on once
    // the framework was up: shutdown removes that spine only.
    private volatile DurableRunSpine spine;
    private volatile org.atmosphere.cpr.AtmosphereConfig installedOn;

    /**
     * Installs the durable-run spine on application startup when
     * {@code quarkus.atmosphere.durable-runs.enabled=true} or the agent-harness
     * preset implies it (see the class Javadoc).
     *
     * @param event the Quarkus startup event (unused, present so Arc fires the
     *              observer eagerly)
     */
    public void onStart(@Observes @Priority(120) StartupEvent event) {
        if (installed) {
            return;
        }
        var durable = config.durableRuns();
        // An explicit durable-runs.enabled always wins — false keeps the
        // spine out even when the harness implies it (the operator's opt-out
        // survives the preset, mirroring the Spring starter — Invariant #7).
        // Only while it stays unset does an explicitly enabled harness imply
        // the spine, with ai.harness.durable-runs=false as the
        // harness-scoped opt-out — see AtmosphereConfig.Ai.Harness. The
        // harness tri-state implies only on a literal true; unset and the
        // false kill switch imply nothing.
        var harness = config.ai().harness();
        var impliedByHarness = harness.enabled().orElse(false) && harness.durableRuns();
        var explicit = durable.enabled();
        if (explicit.isPresent() ? !explicit.get() : !impliedByHarness) {
            return;
        }
        if (explicit.isEmpty()) {
            logger.info("Durable agent runs implied by the agent-harness preset "
                    + "(opt out with quarkus.atmosphere.ai.harness.durable-runs=false "
                    + "or quarkus.atmosphere.durable-runs.enabled=false)");
        }
        EffectJournal journal;
        if (journalInstance.isResolvable()) {
            journal = journalInstance.get();
            if (encryptionKey() != null) {
                logger.warn("quarkus.atmosphere.durable-runs.encryption-key is set but the application "
                        + "supplies its own EffectJournal bean, which this key does not configure");
            }
        } else {
            journal = resolveBundledJournal();
            ownedJournal = journal;
        }
        var spineConfig = new DurableRunConfig(true, durable.leaseTtl(), durable.retainOnSuccess());
        var owner = "atmosphere-" + UUID.randomUUID();
        var expiry = timersBasePath != null ? startApprovalExpiry(timersBasePath, journal) : null;
        // The spine, and the approval expiry its runs arm, belong to this
        // application only (Invariant #1): installed on its framework once
        // the servlet has created it.
        var built = new DurableRunSpine(journal, spineConfig, owner, expiry);
        spine = built;
        installed = true;
        var timers = parkTimers;
        LazyAtmosphereConfigurator.whenFramework(framework -> {
            var application = framework.getAtmosphereConfig();
            var runs = DurableRuns.of(application);
            runs.install(built);
            installedOn = application;
            if (timers != null) {
                // Only beside the bundled SQLite or PostgreSQL journal, whose timers started.
                runs.installParkTimers(timers);
                installedParkTimers = timers;
                logger.info("Durable runs park on a human's question that outlives its turn "
                        + "(quarkus.atmosphere.ai.human.max-parked-runs bounds them, 0 turns parking off)");
            }
        });
        if (journal.durable()) {
            logger.info("Durable agent runs enabled (journal={}, crash-durable, retainOnSuccess={})",
                    journal.name(), durable.retainOnSuccess());
        } else {
            logger.warn("Durable agent runs enabled but journal '{}' is in-memory — NOT crash-durable. "
                    + "Add the atmosphere-checkpoint dependency (journal=sqlite) for crash survival "
                    + "(Correctness Invariant #5).", journal.name());
        }
    }

    private EffectJournal resolveBundledJournal() {
        var durable = config.durableRuns();
        var maxRuns = durable.maxRuns();
        var maxEffects = durable.maxEffectsPerRun();
        var journalName = durable.journal();
        if (journalName == null || !JOURNALS.contains(journalName.toLowerCase(java.util.Locale.ROOT))) {
            // A mistyped backend must not run the application on the in-memory
            // journal, which survives nothing.
            throw new IllegalStateException("quarkus.atmosphere.durable-runs.journal=" + journalName
                    + " is not a journal backend: use sqlite, postgres or memory");
        }
        if ("postgres".equalsIgnoreCase(journalName)) {
            return resolvePostgresJournal(maxRuns, maxEffects);
        }
        var wantsSqlite = "sqlite".equalsIgnoreCase(durable.journal());
        var sqlitePresent = isClassPresent("org.atmosphere.checkpoint.SqliteEffectJournal");
        if (wantsSqlite && sqlitePresent) {
            var path = durable.path().replace(
                    "${java.io.tmpdir}", System.getProperty("java.io.tmpdir"));
            // A malformed key fails startup here, outside the fallback below:
            // it must never degrade to an in-memory or plaintext journal.
            var encryptionKey = encryptionKey();
            requireWellFormedEncryptionKey(encryptionKey);
            try {
                var journal = createSqliteJournal(path, maxRuns, maxEffects, encryptionKey);
                timersBasePath = path;
                return journal;
            } catch (RuntimeException e) {
                if (CIPHER_REQUIRED_EXCEPTION.equals(e.getClass().getName())) {
                    // The file holds encrypted payloads and no key is configured:
                    // falling back would drop its recorded runs. Compared by name
                    // so this class names no checkpoint type.
                    throw e;
                }
                logger.error("Failed to open the SQLite effect journal at {} — falling back to the "
                        + "in-memory journal (NOT crash-durable)", path, e);
                return new InMemoryEffectJournal(maxRuns, maxEffects);
            }
        }
        if (wantsSqlite) {
            logger.warn("quarkus.atmosphere.durable-runs.journal=sqlite but the atmosphere-checkpoint module "
                    + "is not on the classpath — using the in-memory journal (NOT crash-durable). Add the "
                    + "atmosphere-checkpoint dependency for crash survival.");
        }
        if (encryptionKey() != null) {
            logger.warn("quarkus.atmosphere.durable-runs.encryption-key is set but the journal is in-memory; "
                    + "the key applies to the bundled SQLite and PostgreSQL journals only");
        }
        return new InMemoryEffectJournal(maxRuns, maxEffects);
    }

    /**
     * The PostgreSQL journal over the application's default datasource,
     * encrypted with the configured key as the SQLite journal is. Never falls
     * back: a node of a cluster quietly keeping its runs in memory, or in a
     * file of its own, would break the runs the other nodes share, so a
     * missing module or datasource, or a journal that fails to open, fails
     * startup. The journal does not own the datasource and never closes it;
     * the durable timers of this node live beside
     * {@code quarkus.atmosphere.durable-runs.path}.
     */
    private EffectJournal resolvePostgresJournal(int maxRuns, int maxEffects) {
        if (!isClassPresent("org.atmosphere.checkpoint.postgres.PostgresEffectJournal")) {
            throw new IllegalStateException("quarkus.atmosphere.durable-runs.journal=postgres but the "
                    + "atmosphere-checkpoint-postgres module is not on the classpath: add it, with a JDBC driver "
                    + "and a datasource, or choose journal=sqlite");
        }
        if (!dataSourceInstance.isResolvable()) {
            throw new IllegalStateException("quarkus.atmosphere.durable-runs.journal=postgres but the "
                    + "application has no default datasource: configure one (quarkus.datasource.*) for the "
                    + "database the nodes share");
        }
        var encryptionKey = encryptionKey();
        requireWellFormedEncryptionKey(encryptionKey);
        // Every journal call runs on a thread of its own: Agroal enlists a
        // connection in the JTA transaction of the thread using it, on every
        // statement, so a journal write from a request thread inside a
        // @Transactional method would commit or roll back with the
        // application's transaction instead of the moment the effect happened.
        var journal = new org.atmosphere.ai.resume.DetachedEffectJournal(
                createPostgresJournal(dataSourceInstance.get(), maxRuns, maxEffects, encryptionKey));
        // The node's durable timers are a SQLite store: register its JDBC driver
        // as createSqliteJournal does, since Quarkus' runtime classloader does
        // not ServiceLoader-discover it. Without it the timers fail to start,
        // with a WARN, and no run parks.
        try {
            initClass("org.sqlite.JDBC",
                    loadClass("org.atmosphere.checkpoint.SqliteDurableTimerStore").getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            logger.warn("The SQLite JDBC driver of the durable timers is not available ({}); with "
                    + "journal=postgres no run parks on a human's question until org.xerial:sqlite-jdbc is "
                    + "on the classpath", e.toString());
        }
        timersBasePath = config.durableRuns().path().replace(
                "${java.io.tmpdir}", System.getProperty("java.io.tmpdir"));
        return journal;
    }

    /**
     * Constructs {@code org.atmosphere.checkpoint.postgres.PostgresEffectJournal}
     * through reflection, for the GraalVM link-at-build-time reasons given on
     * {@link #createSqliteJournal}: every optional class name reaches
     * {@link #loadClass} as a parameter. In a native image the deployment
     * processor registers for reflection what this reaches when
     * {@code atmosphere-checkpoint-postgres} is on the classpath: the journal's
     * constructors, {@code CheckpointCipher}, {@code AesGcmCheckpointCipher}
     * and the durable timers' classes and SQLite driver. Any failure
     * propagates: there is no fallback.
     */
    private static EffectJournal createPostgresJournal(javax.sql.DataSource dataSource, int maxRuns, int maxEffects,
                                                       String encryptionKey) {
        try {
            var journalClass = loadClass("org.atmosphere.checkpoint.postgres.PostgresEffectJournal");
            var cipherInterface = loadClass("org.atmosphere.checkpoint.CheckpointCipher");
            Object cipher = null;
            if (encryptionKey != null) {
                cipher = loadClass("org.atmosphere.checkpoint.AesGcmCheckpointCipher")
                        .getMethod("fromBase64", String.class).invoke(null, encryptionKey);
            }
            var constructor = journalClass.getConstructor(
                    javax.sql.DataSource.class, int.class, int.class, cipherInterface);
            // A null cipher is the journal's plaintext default, with its startup WARN.
            return (EffectJournal) constructor.newInstance(dataSource, maxRuns, maxEffects, cipher);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Failed to open the PostgreSQL effect journal", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "PostgresEffectJournal unavailable despite atmosphere-checkpoint-postgres on the classpath", e);
        }
    }

    /** The configured journal key, or {@code null} when unset or blank. */
    private String encryptionKey() {
        return runtimeConfig.durableRuns().encryptionKey()
                .filter(key -> !key.isBlank())
                .map(String::trim)
                .orElse(null);
    }

    /**
     * Rejects a key that is not base64 of 32 bytes. The message never carries
     * the value.
     */
    private static void requireWellFormedEncryptionKey(String encryptionKey) {
        if (encryptionKey == null) {
            return;
        }
        byte[] decoded;
        try {
            decoded = java.util.Base64.getDecoder().decode(encryptionKey);
        } catch (IllegalArgumentException e) {
            // The decoder's message quotes the offending character of the key,
            // so it is not attached as the cause.
            throw new IllegalStateException(
                    "quarkus.atmosphere.durable-runs.encryption-key is not valid base64");
        }
        if (decoded.length != 32) {
            throw new IllegalStateException("quarkus.atmosphere.durable-runs.encryption-key must decode to "
                    + "32 bytes (an AES-256 key); it decodes to " + decoded.length);
        }
    }

    /**
     * Constructs the bundled crash-durable SQLite effect journal
     * ({@code org.atmosphere.checkpoint.SqliteEffectJournal}) entirely through
     * reflection, so no reachable bytecode here holds a compile-time reference to
     * that optional type.
     *
     * <p>GraalVM native-image links every reachable class at build time (the global
     * {@code --link-at-build-time}) and will hard-fail on a {@code new
     * SqliteEffectJournal(...)} — or any other resolved reference — whenever the
     * checkpoint module is absent (e.g. the quarkus-chat sample). A direct call into
     * a helper class does not help: GraalVM's reflection plug-in folds a constant
     * {@code getDeclaredMethod("create")} and registers that method as an analysis
     * root, which then parses its {@code new SqliteEffectJournal}. The only robust
     * shape is to pass every potentially-absent class name to {@link #loadClass} /
     * {@link #initClass} as a <em>parameter</em> (not a constant) — the same
     * indirection the {@link #isClassPresent(String)} guard above relies on — and to
     * instantiate via {@code getConstructor().newInstance()} on the runtime-loaded
     * {@link Class}. Reached only after the {@code sqlitePresent} guard, so on a
     * standard JVM this is a plain reflective construction.</p>
     *
     * <p>In a native image that <em>does</em> bundle checkpoint, the application must
     * register {@code SqliteEffectJournal} (constructor) and {@code org.sqlite.JDBC}
     * for reflection; absent that the call falls back to the in-memory journal,
     * logged by the caller. The durable timers beside it ({@link #startApprovalExpiry})
     * need the constructors of {@code SqliteDurableTimerStore},
     * {@code DurableTimerService}, {@code DurableApprovalExpiry} and
     * {@code DurableParkTimers} and the {@code start} method of
     * {@code DurableTimerService} registered too; absent that no timer starts and
     * no run parks, logged as a WARN. With an encryption key it must also register
     * {@code org.atmosphere.checkpoint.AesGcmCheckpointCipher} (its
     * {@code fromBase64} method) and {@code org.atmosphere.checkpoint.CheckpointCipher};
     * without a key the journal is built through the constructor it always was.</p>
     */
    private static EffectJournal createSqliteJournal(String path, int maxRuns, int maxEffects,
                                                     String encryptionKey) {
        try {
            var journalClass = loadClass("org.atmosphere.checkpoint.SqliteEffectJournal");
            // Quarkus' isolated runtime classloader does not ServiceLoader-discover
            // the SQLite JDBC driver; initialise it via the journal's own classloader
            // (which carries the transitive sqlite-jdbc) so DriverManager finds it.
            initClass("org.sqlite.JDBC", journalClass.getClassLoader());
            if (encryptionKey == null) {
                var constructor = journalClass.getConstructor(java.nio.file.Path.class, int.class, int.class);
                return (EffectJournal) constructor.newInstance(java.nio.file.Path.of(path), maxRuns, maxEffects);
            }
            var cipherInterface = loadClass("org.atmosphere.checkpoint.CheckpointCipher");
            var cipherClass = loadClass("org.atmosphere.checkpoint.AesGcmCheckpointCipher");
            var cipher = cipherClass.getMethod("fromBase64", String.class).invoke(null, encryptionKey);
            var constructor = journalClass.getConstructor(
                    java.nio.file.Path.class, int.class, int.class, cipherInterface);
            return (EffectJournal) constructor.newInstance(
                    java.nio.file.Path.of(path), maxRuns, maxEffects, cipher);
        } catch (java.lang.reflect.InvocationTargetException e) {
            // Surface the journal's own failure (e.g. unwritable path) so the
            // caller's RuntimeException handler falls back to the in-memory journal,
            // or rethrows the journal's refusal of an encrypted file with no key.
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Failed to open the bundled SQLite effect journal", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "SqliteEffectJournal unavailable despite atmosphere-checkpoint on the classpath", e);
        }
    }

    /**
     * Arms the restart-surviving approval-expiry backstop (registre#26):
     * durable timers beside the crash-durable journal auto-fail approvals
     * whose deadline passed while the process was down. The same timer
     * service backs the application's park timers ({@code DurableParkTimers},
     * kept in {@link #parkTimers}), built before the service starts so a
     * timer armed before a restart is not fired with no handler. Constructed
     * entirely through reflection for the same GraalVM link-at-build-time
     * reasons as {@link #createSqliteJournal} — every optional class name
     * reaches {@link #loadClass} as a parameter. A failure closes what was
     * built and degrades to the live await-deadline-only behaviour, with no run
     * parking, and a WARN, never a startup failure.
     */
    private org.atmosphere.ai.approval.ApprovalExpiry startApprovalExpiry(String journalPath, EffectJournal journal) {
        var built = new java.util.ArrayList<AutoCloseable>();
        try {
            var storeClass = loadClass("org.atmosphere.checkpoint.SqliteDurableTimerStore");
            var store = storeClass.getConstructor(java.nio.file.Path.class)
                    .newInstance(java.nio.file.Path.of(journalPath + ".timers"));
            built.add((AutoCloseable) store);
            var storeInterface = loadClass("org.atmosphere.checkpoint.DurableTimerStore");
            var serviceClass = loadClass("org.atmosphere.checkpoint.DurableTimerService");
            var service = serviceClass.getConstructor(storeInterface).newInstance(store);
            // Closed before the store it polls.
            built.addFirst((AutoCloseable) service);
            var expiryClass = loadClass("org.atmosphere.checkpoint.DurableApprovalExpiry");
            var expiry = (org.atmosphere.ai.approval.ApprovalExpiry) expiryClass
                    .getConstructor(serviceClass, EffectJournal.class)
                    .newInstance(service, journal);
            var timers = buildParkTimers(serviceClass, service);
            serviceClass.getMethod("start").invoke(service);
            expiryCloseables = java.util.List.copyOf(built);
            parkTimers = timers;
            logger.info("Durable approval-expiry backstop armed (timers={}.timers)", journalPath);
            return expiry;
        } catch (ReflectiveOperationException | RuntimeException e) {
            logger.warn("Durable timers could not start ({}); approvals expire only via the live await "
                    + "deadline and no run parks on a human's question", e.toString());
            for (var closeable : built) {
                try {
                    closeable.close();
                } catch (Exception closeFailure) {
                    logger.debug("Error closing the durable timers after a failed start", closeFailure);
                }
            }
            return null;
        }
    }

    /**
     * The park timers over {@code service}, built before it starts; {@code null},
     * with a WARN, when they cannot be: the approval-expiry backstop over the
     * same service still starts, and no run parks.
     */
    private static ParkTimers buildParkTimers(Class<?> serviceClass, Object service) {
        try {
            var parkTimersClass = loadClass("org.atmosphere.checkpoint.DurableParkTimers");
            return (ParkTimers) parkTimersClass.getConstructor(serviceClass).newInstance(service);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            logger.warn("Park timers could not be built ({}); no run parks on a human's question",
                    e.toString());
            return null;
        }
    }

    // name reaches Class.forName as a parameter (not a compile-time constant at the
    // call site) with initialize=false, so GraalVM cannot constant-fold the lookup
    // and link the loaded class at native build time — same pattern as isClassPresent.
    private static Class<?> loadClass(String name) throws ClassNotFoundException {
        return Class.forName(name, false, AtmosphereDurableRunsProducer.class.getClassLoader());
    }

    // As loadClass, but runs the class initializer (here: registers the JDBC driver).
    // The name is still a parameter so the native build does not link it eagerly.
    private static void initClass(String name, ClassLoader loader) throws ClassNotFoundException {
        Class.forName(name, true, loader);
    }

    /**
     * Removes the spine from its application on shutdown and closes a journal this
     * bean created, keeping dev-mode live reload from leaking the previous journal.
     *
     * @param event the Quarkus shutdown event (unused, present so Arc fires the
     *              observer)
     */
    public void onShutdown(@Observes ShutdownEvent event) {
        // The datasource of journal=postgres is still open here: Quarkus runs
        // its shutdown tasks last-registered first, so the ShutdownEvent
        // observers run before the ArC container shuts down and destroys the
        // Agroal datasource bean (an AutoCloseable synthetic bean).
        if (!installed) {
            return;
        }
        var application = installedOn;
        var timers = installedParkTimers;
        if (application != null && timers != null) {
            // Before the spine and the timer service go: no fire is routed to
            // this application from now on, and nothing parks.
            DurableRuns.of(application).uninstallParkTimers(timers);
        }
        installedParkTimers = null;
        parkTimers = null;
        if (application != null && spine != null) {
            DurableRuns.of(application).uninstall(spine);
        }
        if (spine != null) {
            // A drive still blocked stops renewing its lease before the journal closes.
            spine.close();
        }
        installedOn = null;
        spine = null;
        installed = false;
        for (var closeable : expiryCloseables) {
            try {
                closeable.close();
            } catch (Exception e) {
                logger.debug("Error closing the approval-expiry backstop on shutdown", e);
            }
        }
        expiryCloseables = java.util.List.of();
        if (ownedJournal instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                logger.debug("Error closing the durable-run effect journal on shutdown", e);
            }
        }
        ownedJournal = null;
    }

    /**
     * Accessor used by tests to confirm the spine was installed during startup.
     *
     * @return {@code true} once {@link #onStart(StartupEvent)} has installed the spine
     */
    public boolean installed() {
        return installed;
    }

    private static boolean isClassPresent(String name) {
        try {
            Class.forName(name, false, AtmosphereDurableRunsProducer.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException ex) {
            return false;
        }
    }
}
