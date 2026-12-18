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
import java.util.OptionalInt;

import io.quarkus.runtime.annotations.ConfigPhase;
import io.quarkus.runtime.annotations.ConfigRoot;
import io.smallrye.config.ConfigMapping;

/**
 * Atmosphere configuration read when the application starts, not when it is
 * built. {@link AtmosphereConfig} is {@code BUILD_AND_RUN_TIME_FIXED}, which
 * records its values in the built application; a secret does not belong
 * there, so it lives in this {@code RUN_TIME} root under the same
 * {@code quarkus.atmosphere} prefix and is supplied at launch (an environment
 * variable or a secret source). It also holds settings an operator changes
 * between launches of the same build, such as the bound on parked runs.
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
     * AI settings read at startup.
     *
     * @return the AI runtime sub-configuration block
     */
    Ai ai();

    /**
     * AI runtime settings, bound to {@code quarkus.atmosphere.ai.*} beside the
     * build-time keys of {@link AtmosphereConfig.Ai}.
     */
    interface Ai {

        /**
         * Settings of the questions a {@code HumanDesk} asks a human.
         *
         * @return the human-input sub-configuration block
         */
        Human human();

        /** Human-input runtime settings, bound to {@code quarkus.atmosphere.ai.human.*}. */
        interface Human {

            /**
             * How many durable runs the application holds parked on a human's
             * question at once (the {@code org.atmosphere.ai.human.maxParkedRuns}
             * init parameter). Unset: the default of {@code atmosphere-ai}, 256.
             * {@code 0} turns parking off for new questions, which then wait
             * live until their turn ends; a run that parked before still parks
             * again on its question. A run parks only with durable runs on over
             * the bundled SQLite journal, whose durable timers wake it.
             *
             * @return the bound, empty when unset
             */
            OptionalInt maxParkedRuns();
        }
    }

    /**
     * Durable agent-runs runtime settings, bound to
     * {@code quarkus.atmosphere.durable-runs.*} beside the build-time keys of
     * {@link AtmosphereConfig.DurableRuns}.
     */
    interface DurableRuns {

        /**
         * Base64-encoded 32-byte AES-256 key that encrypts the payloads of the
         * bundled SQLite and PostgreSQL effect journals at rest (AES-GCM; the result payload and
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
