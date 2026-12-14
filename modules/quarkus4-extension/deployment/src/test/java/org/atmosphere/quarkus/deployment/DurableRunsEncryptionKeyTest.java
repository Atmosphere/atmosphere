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
package org.atmosphere.quarkus.deployment;

import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.checkpoint.AesGcmCheckpointCipher;
import org.atmosphere.checkpoint.SqliteEffectJournal;
import org.atmosphere.quarkus.runtime.AtmosphereDurableRunsProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins that {@code quarkus.atmosphere.durable-runs.encryption-key} makes the
 * bundled SQLite effect journal encrypt its payloads at rest: the journal the
 * producer built reports {@code encryptsAtRest()}, and a committed payload is
 * not in the bytes of the {@code .db} file while the journal reads it back in
 * clear.
 *
 * <p>The key is set through {@code overrideConfigKey}, which supplies it at
 * build and at run time alike, so this test does not tell the two phases
 * apart; that the key is a run-time key rests on {@code AtmosphereRuntimeConfig}
 * being a {@code RUN_TIME} root.</p>
 */
public class DurableRunsEncryptionKeyTest {

    // Deterministic, as in DurableRunsBuildStepTest: the class is initialized in
    // two classloaders, so the path and the key must not be random.
    private static final String DB_PATH = Path.of(System.getProperty("java.io.tmpdir"),
            "atmosphere-durable-runs-quarkus-encrypted-test.db").toString();
    // A fixed test key: base64 of the 32 bytes 0x00..0x1f.
    private static final String TEST_KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";

    static {
        new File(DB_PATH).deleteOnExit();
    }

    @RegisterExtension
    static final QuarkusExtensionTest unitTest = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(DurableRunsEncryptionKeyTest.class))
            .overrideConfigKey("quarkus.atmosphere.packages",
                    "org.atmosphere.quarkus.deployment")
            .overrideConfigKey("quarkus.http.test-port", "0")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.enabled", "true")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.journal", "sqlite")
            .overrideConfigKey("quarkus.atmosphere.durable-runs.path", DB_PATH)
            .overrideConfigKey("quarkus.atmosphere.durable-runs.encryption-key", TEST_KEY);

    @Inject
    AtmosphereDurableRunsProducer producer;

    @Test
    public void encryptionKeyMakesTheSqliteJournalEncryptPayloads() throws Exception {
        assertTrue(producer.installed(), "the producer installed the durable-run spine");
        var framework = org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator.getFramework();
        var spine = framework != null
                ? org.atmosphere.ai.resume.DurableRuns.of(framework.getAtmosphereConfig()).spine()
                : org.atmosphere.ai.resume.DurableRunSpineHolder.get();
        var journal = assertInstanceOf(SqliteEffectJournal.class, spine.journal(),
                "journal=sqlite with atmosphere-checkpoint present resolves the bundled SQLite journal");
        assertTrue(journal.encryptsAtRest(), "the key property installs the AES-GCM cipher");

        journal.appendPending("run-sealed", EffectKind.TOOL_CALL, "k", "digest");
        journal.commit("run-sealed", "k", "secret-tool-result");

        // The journal autocommits in SQLite's default rollback-journal mode, so
        // the committed row is in the main file: read its raw bytes.
        var onDisk = new String(Files.readAllBytes(Path.of(DB_PATH)), StandardCharsets.ISO_8859_1);
        assertTrue(onDisk.contains(AesGcmCheckpointCipher.PREFIX), "the file holds the cipher envelope");
        assertFalse(onDisk.contains("secret-tool-result"), "the plaintext is not in the file");
        assertEquals("secret-tool-result",
                journal.lookupCommitted("run-sealed", "k").orElseThrow().resultPayload());
        journal.removeRun("run-sealed");
    }
}
