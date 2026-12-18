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
package org.atmosphere.spring.boot;

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.resume.DurableRunScopeHolder;
import org.atmosphere.ai.resume.DurableRunSpineHolder;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.tool.ToolDefinition;
import org.atmosphere.ai.tool.ToolExecutionHelper;
import org.atmosphere.ai.tool.ToolExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring Boot 3 parity for the durable-run enablement wiring, pinning the full
 * on-disk chain <em>HTTP-run path → DurableRunSpine scope → EffectJournal memo →
 * SqliteEffectJournal persists on disk</em>: off by default, opt-in installs an
 * enabled spine, and with the bundled SQLite journal a tool call driven through
 * the shared seam lands as a committed effect in a real {@code .db} file.
 * Mirrors the SB4 starter's {@code DurableRunSpineAutoConfigurationTest}.
 */
class DurableRunSpineAutoConfigurationTest {

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AtmosphereAutoConfiguration.class,
                    AtmosphereAiAutoConfiguration.class))
            .withPropertyValues("atmosphere.ai.mode=fake", "atmosphere.ai.model=llama3.2");

    @BeforeEach
    @AfterEach
    void reset() {
        DurableRunSpineHolder.reset();
        DurableRunScopeHolder.clear();
    }

    /**
     * Two applications in one JVM each get their own spine, and closing one
     * leaves the other's in place. The spine used to be one per JVM: the
     * second installer replaced the first's, and the first context to close
     * disabled durable runs for every application still running.
     */
    @Test
    void eachApplicationHasItsOwnSpineAndClosingOneKeepsTheOther() {
        var durable = contextRunner.withPropertyValues(
                "atmosphere.durable-runs.enabled=true",
                "atmosphere.durable-runs.journal=memory");
        durable.run(first -> {
            var firstSpine = spineOf(first);
            durable.run(second -> {
                assertThat(spineOf(second).enabled()).isTrue();
                assertThat(spineOf(second))
                        .as("the second application builds its own spine")
                        .isNotSameAs(firstSpine);
                assertThat(spineOf(first)).as("the first keeps its own").isSameAs(firstSpine);
            });
            assertThat(spineOf(first))
                    .as("closing the second application leaves the first's spine in place")
                    .isSameAs(firstSpine);
            assertThat(firstSpine.enabled()).isTrue();
            assertThat(DurableRunSpineHolder.get().enabled())
                    .as("no application installs into the process default")
                    .isFalse();
        });
    }

    @Test
    void offByDefaultInstallsNoSpine() {
        contextRunner.run(context -> {
            assertThat(context)
                    .doesNotHaveBean(AtmosphereAiAutoConfiguration.DurableRunSpineInstaller.class);
            assertThat(spineOf(context).enabled())
                    .as("no opt-in means the default disabled spine")
                    .isFalse();
        });
    }

    @Test
    void enabledWithSqliteJournalPersistsAToolEffectOnDisk(@TempDir Path tmp) {
        var db = tmp.resolve("runs.db");
        contextRunner
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=sqlite",
                        "atmosphere.durable-runs.path=" + db)
                .run(context -> {
                    assertThat(context)
                            .hasSingleBean(AtmosphereAiAutoConfiguration.DurableRunSpineInstaller.class);
                    var spine = spineOf(context);
                    assertThat(spine.enabled()).isTrue();
                    assertThat(spine.journal().durable())
                            .as("the bundled SQLite journal is crash-durable")
                            .isTrue();

                    // Drive a tool call through the same cross-runtime seam a real
                    // run reaches, with the autoconfig-installed spine driving it.
                    var runId = "run-it";
                    var ctx = spine.beginDrive(runId, "alice", "/chat").orElseThrow();
                    assertThat(ctx.approvalExpiry())
                            .as("beside the SQLite journal, the application's runs arm its approval-expiry backstop")
                            .isNotNull();
                    var session = new RunSession(runId, ctx);
                    var executor = new CountingExecutor();
                    var echo = new ToolDefinition("echo", "echo", List.of(), "string", executor, null, 0);
                    var result = ToolExecutionHelper.executeWithApproval(
                            "echo", echo, Map.of("id", "v"), session, null, null, Map.of());

                    assertThat(result).isEqualTo("ok");
                    var key = EffectKeys.toolCall(runId, "echo", Map.of("id", "v"), 0);
                    assertThat(spine.journal().lookupCommitted(runId, key))
                            .as("the tool effect is committed to the journal")
                            .isPresent();
                    assertThat(Files.exists(db))
                            .as("the effect was persisted to a real on-disk SQLite file")
                            .isTrue();
                    assertThat(db.toFile().length())
                            .as("the database file holds data")
                            .isGreaterThan(0L);

                    spine.completeDrive(ctx, true);
                });
    }

    @Test
    void enabledWithMemoryJournalInstallsNonDurableSpine() {
        contextRunner
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=memory")
                .run(context -> {
                    var spine = spineOf(context);
                    assertThat(spine.enabled()).isTrue();
                    assertThat(spine.journal())
                            .as("the memory journal backs the spine")
                            .isInstanceOf(InMemoryEffectJournal.class);
                    assertThat(spine.journal().durable())
                            .as("the in-memory journal must not advertise crash-durability")
                            .isFalse();
                });
    }

    /**
     * Beside the bundled SQLite journal the starter installs the application's
     * park timers over the durable timers it started, so a run whose question
     * outlives its turn can park; closing the application uninstalls them and
     * stops their timer service.
     */
    @Test
    void besideTheSqliteJournalParkTimersAreInstalledAndStoppedOnClose(@TempDir Path tmp) {
        var installed = new java.util.concurrent.atomic.AtomicReference<org.atmosphere.ai.resume.ParkTimers>();
        var application = new java.util.concurrent.atomic.AtomicReference<org.atmosphere.ai.resume.DurableRuns>();
        contextRunner
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=sqlite",
                        "atmosphere.durable-runs.path=" + tmp.resolve("parks.db"))
                .run(context -> {
                    var runs = durableRunsOf(context);
                    assertThat(runs.parkTimers()).as("park timers installed beside the SQLite journal").isPresent();
                    var timers = runs.parkTimers().orElseThrow();
                    assertThat(timers.running()).as("their timer service started").isTrue();
                    assertThat(runs.parkingAvailable())
                            .as("the bundled journal and the running timers let a run park")
                            .isTrue();
                    installed.set(timers);
                    application.set(runs);
                    // The installer's shutdown, the framework still up: it
                    // uninstalls the timers itself, not the framework's teardown.
                    context.getBean(AtmosphereAiAutoConfiguration.DurableRunSpineInstaller.class).destroy();
                    assertThat(runs.parkTimers()).as("uninstalled by the installer's shutdown").isEmpty();
                    assertThat(runs.parkingAvailable()).as("nothing parks once they are gone").isFalse();
                });
        assertThat(application.get().parkTimers()).as("uninstalled when the application closed").isEmpty();
        assertThat(installed.get().running()).as("their timer service closed with the application").isFalse();
    }

    /** The in-memory journal and a journal bean of the application's own park nothing. */
    @Test
    void noParkTimersWithTheMemoryJournalOrAJournalBean(@TempDir Path tmp) {
        contextRunner
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=memory")
                .run(context -> {
                    assertThat(durableRunsOf(context).parkTimers()).isEmpty();
                    assertThat(durableRunsOf(context).parkingAvailable()).isFalse();
                });
        // A journal that could park (crash-durable, lists its steps): the
        // starter parks over the journal it opened itself only.
        try (var own = new org.atmosphere.checkpoint.SqliteEffectJournal(tmp.resolve("own.db"))) {
            contextRunner
                    .withBean(org.atmosphere.ai.resume.EffectJournal.class, () -> own)
                    .withPropertyValues("atmosphere.durable-runs.enabled=true")
                    .run(context -> {
                        assertThat(spineOf(context).journal()).isSameAs(own);
                        assertThat(durableRunsOf(context).parkTimers()).isEmpty();
                        assertThat(durableRunsOf(context).parkingAvailable()).isFalse();
                    });
        }
    }

    @Test
    void enabledWithUserEffectJournalBeanUsesIt() {
        var supplied = new InMemoryEffectJournal();
        contextRunner
                .withBean(org.atmosphere.ai.resume.EffectJournal.class, () -> supplied)
                .withPropertyValues("atmosphere.durable-runs.enabled=true")
                .run(context -> assertThat(spineOf(context).journal())
                        .as("a supplied EffectJournal bean wins over the bundled default")
                        .isSameAs(supplied));
    }

    @Test
    void encryptionKeyPropertyEncryptsTheSqliteJournalPayloads(@TempDir Path tmp) {
        var db = tmp.resolve("sealed.db");
        var key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        contextRunner
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=sqlite",
                        "atmosphere.durable-runs.path=" + db,
                        "atmosphere.durable-runs.encryption-key="
                                + java.util.Base64.getEncoder().encodeToString(key))
                .run(context -> {
                    var journal = spineOf(context).journal();
                    assertThat(journal).isInstanceOf(org.atmosphere.checkpoint.SqliteEffectJournal.class);
                    assertThat(((org.atmosphere.checkpoint.SqliteEffectJournal) journal).encryptsAtRest())
                            .as("the key property installs the AES-GCM cipher")
                            .isTrue();
                    journal.appendPending("run-sealed", org.atmosphere.ai.resume.EffectKind.TOOL_CALL,
                            "k", "digest");
                    journal.commit("run-sealed", "k", "secret-tool-result");
                    assertThat(storedPayload(db, "run-sealed", "k"))
                            .startsWith(org.atmosphere.checkpoint.AesGcmCheckpointCipher.PREFIX)
                            .doesNotContain("secret-tool-result");
                    assertThat(journal.lookupCommitted("run-sealed", "k").orElseThrow().resultPayload())
                            .isEqualTo("secret-tool-result");
                });
    }

    @Test
    void withoutAKeyTheSqliteJournalStoresPayloadsInClear(@TempDir Path tmp) {
        contextRunner
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=sqlite",
                        "atmosphere.durable-runs.path=" + tmp.resolve("plain.db"))
                .run(context -> assertThat(((org.atmosphere.checkpoint.SqliteEffectJournal)
                        spineOf(context).journal()).encryptsAtRest())
                        .as("no key and no cipher bean: the journal reports it is not encrypted")
                        .isFalse());
    }

    @Test
    void aCheckpointCipherBeanEncryptsTheSqliteJournal(@TempDir Path tmp) {
        var db = tmp.resolve("bean.db");
        var key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        var cipher = new org.atmosphere.checkpoint.AesGcmCheckpointCipher(key);
        contextRunner
                .withBean(org.atmosphere.checkpoint.CheckpointCipher.class, () -> cipher)
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=sqlite",
                        "atmosphere.durable-runs.path=" + db)
                .run(context -> {
                    var journal = spineOf(context).journal();
                    journal.appendPending("run-bean", org.atmosphere.ai.resume.EffectKind.TOOL_CALL, "k", "d");
                    journal.commit("run-bean", "k", "bean-sealed");
                    var stored = storedPayload(db, "run-bean", "k");
                    assertThat(stored).doesNotContain("bean-sealed");
                    assertThat(cipher.decrypt(stored))
                            .as("the payload was encrypted with the application's cipher bean")
                            .isEqualTo("bean-sealed");
                });
    }

    @Test
    void twoCheckpointCipherBeansWithoutAPrimaryFailStartup(@TempDir Path tmp) {
        var key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        contextRunner
                .withBean("firstCipher", org.atmosphere.checkpoint.CheckpointCipher.class,
                        () -> new org.atmosphere.checkpoint.AesGcmCheckpointCipher(key))
                .withBean("secondCipher", org.atmosphere.checkpoint.CheckpointCipher.class,
                        () -> new org.atmosphere.checkpoint.AesGcmCheckpointCipher(key))
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=sqlite",
                        "atmosphere.durable-runs.path=" + tmp.resolve("ambiguous.db"))
                .run(context -> assertThat(context.getStartupFailure())
                        .as("an ambiguous cipher must not fall through to the key or to plaintext")
                        .isNotNull());
    }

    @Test
    void aMalformedEncryptionKeyFailsStartupWithoutEchoingIt(@TempDir Path tmp) {
        var malformed = "dG9vLXNob3J0LWtleQ==";
        contextRunner
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=sqlite",
                        "atmosphere.durable-runs.path=" + tmp.resolve("bad.db"),
                        "atmosphere.durable-runs.encryption-key=" + malformed)
                .run(context -> {
                    assertThat(context.getStartupFailure())
                            .as("a malformed key must not degrade to a plaintext or in-memory journal")
                            .isNotNull();
                    var messages = new StringBuilder();
                    for (Throwable t = context.getStartupFailure(); t != null; t = t.getCause()) {
                        messages.append(t.getMessage()).append('\n');
                    }
                    assertThat(messages.toString())
                            .contains("atmosphere.durable-runs.encryption-key")
                            .doesNotContain(malformed);
                });
    }

    @Test
    void aPostgresJournalWithNoDataSourceFailsStartupRatherThanFallingBack() {
        contextRunner
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=postgres")
                .run(context -> {
                    assertThat(context.getStartupFailure())
                            .as("a node with no shared database must not run on a journal of its own")
                            .isNotNull();
                    assertThat(failureMessages(context.getStartupFailure())).contains("has no DataSource bean");
                });
    }

    @Test
    void aPostgresJournalWhoseDatabaseCannotBeReachedFailsStartupRatherThanFallingBack(@TempDir Path tmp) {
        javax.sql.DataSource unreachable = (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{javax.sql.DataSource.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "toString" -> "unreachable DataSource";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new java.sql.SQLException("database unreachable");
                });
        contextRunner
                .withBean(javax.sql.DataSource.class, () -> unreachable)
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=postgres",
                        "atmosphere.durable-runs.path=" + tmp.resolve("node.db"))
                .run(context -> {
                    assertThat(context.getStartupFailure())
                            .as("an unreachable shared journal must not fall back to an in-memory one")
                            .isNotNull();
                    assertThat(failureMessages(context.getStartupFailure()))
                            .contains("PostgreSQL effect journal")
                            .contains("database unreachable");
                });
    }

    @Test
    void aMistypedJournalFailsStartupRatherThanRunningInMemory(@TempDir Path tmp) {
        contextRunner
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=postgresql",
                        "atmosphere.durable-runs.path=" + tmp.resolve("node.db"))
                .run(context -> {
                    assertThat(context.getStartupFailure())
                            .as("a backend name the starter does not know must not fall back to the in-memory "
                                    + "journal, which survives nothing")
                            .isNotNull();
                    assertThat(failureMessages(context.getStartupFailure()))
                            .contains("atmosphere.durable-runs.journal=postgresql")
                            .contains("sqlite, postgres or memory");
                });
    }

    @Test
    void theJournalNameIsReadIgnoringCase() {
        contextRunner
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=MEMORY")
                .run(context -> {
                    assertThat(context.getStartupFailure()).isNull();
                    assertThat(context.getBean(AtmosphereAiAutoConfiguration.DurableRunSpineInstaller.class)
                            .resolvedJournal().durable()).isFalse();
                });
    }

    private static String failureMessages(Throwable failure) {
        var messages = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            messages.append(t.getMessage()).append('\n');
        }
        return messages.toString();
    }

    @Test
    void anEncryptedJournalFileWithoutAKeyFailsStartupRatherThanFallingBack(@TempDir Path tmp) {
        var db = tmp.resolve("was-sealed.db");
        var key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        try (var sealed = new org.atmosphere.checkpoint.SqliteEffectJournal(db, 10, 10,
                new org.atmosphere.checkpoint.AesGcmCheckpointCipher(key))) {
            sealed.appendPending("run-sealed", org.atmosphere.ai.resume.EffectKind.TOOL_CALL, "k", "d");
            sealed.commit("run-sealed", "k", "secret");
        }
        contextRunner
                .withPropertyValues(
                        "atmosphere.durable-runs.enabled=true",
                        "atmosphere.durable-runs.journal=sqlite",
                        "atmosphere.durable-runs.path=" + db)
                .run(context -> {
                    assertThat(context.getStartupFailure())
                            .as("an encrypted journal opened with no key must not degrade to the "
                                    + "in-memory journal, which would drop its recorded runs")
                            .isNotNull();
                    var causes = new java.util.ArrayList<Class<?>>();
                    for (Throwable t = context.getStartupFailure(); t != null; t = t.getCause()) {
                        causes.add(t.getClass());
                    }
                    assertThat(causes).contains(
                            org.atmosphere.checkpoint.SqliteEffectJournal.CipherRequiredException.class);
                });
    }

    private static String storedPayload(Path db, String runId, String key) throws java.sql.SQLException {
        try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             var ps = conn.prepareStatement("SELECT result_payload FROM effect_journal "
                     + "WHERE run_id = ? AND idempotency_key = ?")) {
            ps.setString(1, runId);
            ps.setString(2, key);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).as("the row is on disk").isTrue();
                return rs.getString(1);
            }
        }
    }

    private static final class CountingExecutor implements ToolExecutor {
        @Override
        public Object execute(Map<String, Object> arguments) {
            return "ok";
        }
    }

    /** A run's session, carrying its durable scope as the endpoint handler's does. */
    private record RunSession(String id, org.atmosphere.ai.resume.DurableRunContext scope)
            implements StreamingSession {
        @Override
        public java.util.Map<Class<?>, Object> injectables() {
            return java.util.Map.of(org.atmosphere.ai.resume.DurableRunContext.class, scope);
        }

        @Override
        public Optional<String> runId() {
            return Optional.of(id);
        }

        @Override
        public void emit(AiEvent event) {
        }

        @Override
        public String sessionId() {
            return "session";
        }

        @Override
        public void send(String text) {
        }

        @Override
        public void sendMetadata(String key, Object value) {
        }

        @Override
        public void progress(String message) {
        }

        @Override
        public void complete() {
        }

        @Override
        public void complete(String summary) {
        }

        @Override
        public void error(Throwable t) {
        }

        @Override
        public boolean isClosed() {
            return false;
        }
    }

    /** The spine of the application {@code context} serves. */
    private static org.atmosphere.ai.resume.DurableRuns durableRunsOf(
            org.springframework.context.ApplicationContext context) {
        return org.atmosphere.ai.resume.DurableRuns.of(
                context.getBean(org.atmosphere.cpr.AtmosphereFramework.class).getAtmosphereConfig());
    }

    private static org.atmosphere.ai.resume.DurableRunSpine spineOf(
            org.springframework.context.ApplicationContext context) {
        return org.atmosphere.ai.resume.DurableRuns.of(
                context.getBean(org.atmosphere.cpr.AtmosphereFramework.class).getAtmosphereConfig()).spine();
    }
}
