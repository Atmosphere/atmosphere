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

import java.util.Optional;

import io.quarkus.runtime.annotations.ConfigPhase;
import io.quarkus.runtime.annotations.ConfigRoot;
import io.smallrye.config.ConfigMapping;

/**
 * Atmosphere configuration read when the application starts, not when it is
 * built. {@link AtmosphereConfig} is {@code BUILD_AND_RUN_TIME_FIXED}, which
 * records its values in the built application; a secret does not belong
 * there, so it lives in this {@code RUN_TIME} root under the same
 * {@code quarkus.atmosphere} prefix and is supplied at launch (an environment
 * variable or a secret source).
 */
@ConfigMapping(prefix = "quarkus.atmosphere")
@ConfigRoot(phase = ConfigPhase.RUN_TIME)
public interface AtmosphereRuntimeConfig {

    /**
     * Durable agent-runs settings read at startup.
     *
     * @return the durable-runs runtime sub-configuration block
     */
    DurableRuns durableRuns();

    /**
     * Durable agent-runs runtime settings, bound to
     * {@code quarkus.atmosphere.durable-runs.*} beside the build-time keys of
     * {@link AtmosphereConfig.DurableRuns}.
     */
    interface DurableRuns {

        /**
         * Base64-encoded 32-byte AES-256 key that encrypts the payloads of the
         * bundled SQLite effect journal at rest (AES-GCM; the result payload and
         * failure reason column only, not run ids, idempotency keys, request
         * digests or leases). Unset (the default): payloads are stored in clear
         * and the journal logs a startup WARN. A malformed key fails startup.
         * Rows written in clear before the key was set still read. Ignored by an
         * application-supplied {@code EffectJournal} bean and the in-memory
         * journal.
         *
         * @return the base64 key, empty when unset
         */
        Optional<String> encryptionKey();
    }
}
