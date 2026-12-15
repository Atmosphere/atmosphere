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

import org.atmosphere.ai.approval.ApprovalExpiry;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.ParkTimers;
import org.atmosphere.checkpoint.DurableApprovalExpiry;
import org.atmosphere.checkpoint.DurableParkTimers;
import org.atmosphere.checkpoint.DurableTimerService;
import org.atmosphere.checkpoint.SqliteDurableTimerStore;

import java.nio.file.Path;

/**
 * Isolated construction of the durable timers beside the bundled SQLite effect
 * journal: one {@code DurableTimerService} over the SQLite timer store feeding
 * the approval-expiry backstop ({@code DurableApprovalExpiry}, registre#26) and
 * the park timers of runs parked on a human's question
 * ({@code DurableParkTimers}). Kept in its own class so it is
 * class-loaded only after the autoconfig has confirmed the optional
 * {@code atmosphere-checkpoint} module is on the classpath — same rationale
 * as {@link SqliteEffectJournalFactory}. Package-private: an implementation
 * detail of {@code AtmosphereAiAutoConfiguration}'s durable-run wiring.
 */
final class DurableApprovalExpiryFactory {

    private DurableApprovalExpiryFactory() {
    }

    /**
     * Handle owning the store and service this factory created — closed by
     * the spine installer on shutdown (Correctness Invariant #1).
     */
    record Handle(DurableTimerService service, SqliteDurableTimerStore store,
                  ApprovalExpiry expiry, ParkTimers parkTimers) implements AutoCloseable {
        @Override
        public void close() {
            service.close();
            store.close();
        }
    }

    /**
     * Builds and starts the timers; the caller hands {@link Handle#expiry()}
     * to its application's spine, installs {@link Handle#parkTimers()} on its
     * application's durable runs, uninstalls them and closes the returned handle
     * on shutdown. The park timers route their fires before the service starts,
     * so a timer armed before a restart is not fired with no handler.
     *
     * @param journalPath the effect journal's database path; the timer store
     *                    lives beside it as {@code <journalPath>.timers}
     */
    static Handle start(String journalPath, EffectJournal journal) {
        var store = new SqliteDurableTimerStore(Path.of(journalPath + ".timers"));
        DurableTimerService service = null;
        try {
            service = new DurableTimerService(store);
            var expiry = new DurableApprovalExpiry(service, journal);
            var parkTimers = new DurableParkTimers(service);
            service.start();
            return new Handle(service, store, expiry, parkTimers);
        } catch (RuntimeException e) {
            // Nothing is handed back: what was built here is closed here.
            if (service != null) {
                service.close();
            }
            store.close();
            throw e;
        }
    }
}
