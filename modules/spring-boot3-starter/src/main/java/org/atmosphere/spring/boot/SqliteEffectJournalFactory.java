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

import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.checkpoint.AesGcmCheckpointCipher;
import org.atmosphere.checkpoint.CheckpointCipher;
import org.atmosphere.checkpoint.SqliteEffectJournal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanFactory;

import java.nio.file.Path;

/**
 * Isolated construction of the bundled {@link SqliteEffectJournal} for the
 * durable-execution spine. Kept in its own class so it is class-loaded only after
 * the autoconfig has confirmed the {@code atmosphere-checkpoint} module is on the
 * classpath — referencing it directly from the autoconfig would force a
 * {@code NoClassDefFoundError} when the optional dependency is absent.
 * Package-private: an implementation detail of
 * {@code AtmosphereAiAutoConfiguration}'s durable-run wiring.
 *
 * <p>The journal's payload column is encrypted with a user-supplied
 * {@link CheckpointCipher} bean when there is one (the primary one among
 * several; several without a primary fail startup), else with an
 * {@link AesGcmCheckpointCipher} built from
 * {@code atmosphere.durable-runs.encryption-key}, else not at all
 * ({@link CheckpointCipher#NONE}, which the journal reports with a startup
 * WARN). The cipher types stay in this class for the same optional-dependency
 * reason as the journal.</p>
 */
final class SqliteEffectJournalFactory {

    private static final Logger logger = LoggerFactory.getLogger(SqliteEffectJournalFactory.class);

    private SqliteEffectJournalFactory() {
    }

    /**
     * Resolves the journal's cipher: the application's {@link CheckpointCipher}
     * bean (with a WARN when the key is also set), else the key, else
     * {@link CheckpointCipher#NONE}. Returned as
     * {@code Object} so the autoconfig can call it outside its in-memory
     * fallback without naming a checkpoint type. More than one cipher bean
     * without a primary, or a cipher bean that fails to create, throws: the
     * journal never falls back to plaintext on its own.
     */
    static Object resolveCipher(String encryptionKey, BeanFactory beanFactory) {
        var userCipher = beanFactory != null
                ? beanFactory.getBeanProvider(CheckpointCipher.class).getIfAvailable()
                : null;
        var hasKey = encryptionKey != null && !encryptionKey.isBlank();
        if (userCipher != null) {
            if (hasKey) {
                // Never the key's value: only that it is set and unused.
                logger.warn("atmosphere.durable-runs.encryption-key is set but a CheckpointCipher bean "
                        + "takes precedence; the journal is encrypted with the bean's cipher and the "
                        + "key is unused");
            }
            return userCipher;
        }
        if (hasKey) {
            return AesGcmCheckpointCipher.fromBase64(encryptionKey);
        }
        return CheckpointCipher.NONE;
    }

    /**
     * Whether an open failure is the journal refusing an encrypted file with no
     * cipher installed: that must fail startup, never fall back to the
     * in-memory journal (which would silently drop the recorded runs).
     */
    static boolean isCipherRequired(RuntimeException failure) {
        return failure instanceof SqliteEffectJournal.CipherRequiredException;
    }

    /**
     * Opens the journal with a cipher {@link #resolveCipher} returned.
     */
    static EffectJournal create(String path, int maxRuns, int maxEffectsPerRun, Object cipher) {
        return new SqliteEffectJournal(Path.of(path), maxRuns, maxEffectsPerRun, (CheckpointCipher) cipher);
    }
}
