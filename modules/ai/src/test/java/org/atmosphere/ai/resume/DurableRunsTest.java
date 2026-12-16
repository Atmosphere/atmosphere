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
package org.atmosphere.ai.resume;

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.approval.ApprovalExpiry;
import org.atmosphere.ai.llm.ChatMessage;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The durable-run state belongs to one application: two applications in one
 * JVM each have their own spine and resumable endpoints, an application's
 * shutdown drops its own, and a run's scope travels with its session instead of
 * a JVM-wide map. These used to be process-wide statics: the second application
 * replaced the first's spine, the first to shut down disabled durable runs for
 * every other, and an admin re-drive could resolve another application's
 * endpoint by path.
 */
class DurableRunsTest {

    private static final String RUN_ID = "run-app";
    private static final String PATH = "/chat";
    private static final Duration TTL = Duration.ofMinutes(5);

    private AtmosphereFramework first;
    private AtmosphereFramework second;

    @BeforeEach
    void setUp() {
        first = new AtmosphereFramework();
        first.init();
        second = new AtmosphereFramework();
        second.init();
    }

    @AfterEach
    void tearDown() {
        if (!first.isDestroyed()) {
            first.destroy();
        }
        second.destroy();
        DurableRunSpineHolder.reset();
        DurableRunScopeHolder.clear();
        ResumableEndpointRegistry.clear();
    }

    private static DurableRuns runsOf(AtmosphereFramework framework) {
        return DurableRuns.of(framework.getAtmosphereConfig());
    }

    private static DurableRunSpine spine(EffectJournal journal) {
        return new DurableRunSpine(journal, new DurableRunConfig(true, TTL, true), "proc", null, (tick, period) -> () -> { });
    }

    @Test
    void eachApplicationHasItsOwnSpine() {
        var installed = spine(new InMemoryEffectJournal());
        runsOf(first).install(installed);

        assertSame(runsOf(first), runsOf(first), "one state per application");
        assertSame(installed, runsOf(first).spine());
        assertFalse(runsOf(second).spine().enabled(),
                "the other application keeps the process default, disabled");
        assertFalse(DurableRunSpineHolder.get().enabled(), "nothing was installed process-wide");
    }

    @Test
    void anApplicationWithNoSpineUsesTheProcessDefault() {
        var processDefault = spine(new InMemoryEffectJournal());
        DurableRunSpineHolder.install(processDefault);

        assertSame(processDefault, runsOf(first).spine(),
                "code with no application can still install a spine every application uses");
    }

    @Test
    void uninstallRemovesOnlyTheSpineItInstalled() {
        var mine = spine(new InMemoryEffectJournal());
        var theirs = spine(new InMemoryEffectJournal());
        runsOf(first).install(mine);
        runsOf(first).install(theirs);

        assertFalse(runsOf(first).uninstall(mine), "a spine installed in its place stays");
        assertSame(theirs, runsOf(first).spine());
        assertTrue(runsOf(first).uninstall(theirs));
        assertFalse(runsOf(first).spine().enabled());
    }

    @Test
    void shutdownDropsTheApplicationsState() {
        runsOf(first).install(spine(new InMemoryEffectJournal()));
        runsOf(first).registerEndpoint(PATH, new CapturingRuntime(), List::of);

        first.destroy();

        assertFalse(runsOf(first).spine().enabled(), "a destroyed application has no spine");
        assertTrue(runsOf(first).endpoint(PATH).isEmpty(), "nor endpoints");
        assertNull(first.getAtmosphereConfig().properties().get(DurableRuns.PROPERTY),
                "nothing is published on a destroyed application");
    }

    @Test
    void endpointsBelongToTheirApplication() {
        var runtime = new CapturingRuntime();
        runsOf(first).registerEndpoint(PATH, runtime, List::of);

        assertSame(runtime, runsOf(first).endpoint(PATH).orElseThrow().runtime());
        assertTrue(runsOf(second).endpoint(PATH).isEmpty(),
                "another application's endpoint at the same path is not this one's");
        assertTrue(ResumableEndpointRegistry.lookup(PATH).isEmpty(), "nothing was registered process-wide");

        runsOf(first).removeEndpoint(PATH, new CapturingRuntime());
        assertTrue(runsOf(first).endpoint(PATH).isPresent(),
                "a removal by another runtime leaves the endpoint registered");
        runsOf(first).removeEndpoint(PATH, runtime);
        assertTrue(runsOf(first).endpoint(PATH).isEmpty());
    }

    @Test
    void anAdminReDriveUsesItsApplicationsEndpointAndCarriesTheRunScope() {
        var journal = new InMemoryEffectJournal();
        recordSeed(journal);
        runsOf(first).install(spine(journal));
        var runtime = new CapturingRuntime();
        runsOf(first).registerEndpoint(PATH, runtime, List::of);

        var status = runsOf(first).resumer().resumeAsAdmin(RUN_ID, new RunSession());

        assertEquals(DurableRunResumer.Status.RESUMED, status);
        assertNotNull(runtime.scope, "the re-drive's session carries the run's scope");
        assertEquals(RUN_ID, runtime.scope.runId());
        assertTrue(runtime.scope.replayMode(), "a re-drive replays");
        assertFalse(runtime.scopeWasJvmWide, "the scope is not in the JVM-wide map");
        assertNull(DurableRunContext.of(runtime.session),
                "once the re-drive is over its session carries no scope, so nothing journals into it");
    }

    @Test
    void anAdminReDriveDoesNotFindAnotherApplicationsEndpoint() {
        var journal = new InMemoryEffectJournal();
        recordSeed(journal);
        runsOf(first).registerEndpoint(PATH, new CapturingRuntime(), List::of);
        runsOf(second).install(spine(journal));

        var status = runsOf(second).resumer().resumeAsAdmin(RUN_ID, new RunSession());

        assertEquals(DurableRunResumer.Status.NOT_FOUND, status,
                "the second application has no endpoint at the run's path");
        assertTrue(journal.claimLease(RUN_ID, "other", TTL), "the run is finalized, not left leased");
    }

    @Test
    void aRunsScopeCarriesItsApplicationsApprovalExpiry() {
        var expiry = new RecordingExpiry();
        var withExpiry = new DurableRunSpine(new InMemoryEffectJournal(),
                new DurableRunConfig(true, TTL, true), "proc", expiry, (tick, period) -> () -> { });

        var scope = withExpiry.beginDrive(RUN_ID, "alice", PATH).orElseThrow();

        assertSame(expiry, scope.approvalExpiry(), "the run arms its application's backstop");
        assertNull(spine(new InMemoryEffectJournal()).beginDrive("run-other", "alice", PATH)
                .orElseThrow().approvalExpiry(), "a spine without one arms none");
    }

    private static void recordSeed(EffectJournal journal) {
        var seed = new EffectRecord.RunSeed("m",
                List.of(ChatMessage.system("sys"), ChatMessage.user("hi")),
                "td", null, null, "alice", PATH);
        var key = EffectKeys.runInput(RUN_ID);
        journal.appendPending(RUN_ID, EffectKind.RUN_INPUT, key, "d");
        journal.commit(RUN_ID, key, RunSeeds.serialize(seed));
    }

    private static final class RecordingExpiry implements ApprovalExpiry {
        @Override
        public void arm(String runId, String effectKey, String toolName, Instant expiresAt) {
        }

        @Override
        public void cancel(String runId, String effectKey) {
        }
    }

    /** Records the scope its session carries when it drives a run. */
    private static final class CapturingRuntime implements AgentRuntime {
        private DurableRunContext scope;
        private boolean scopeWasJvmWide;
        private StreamingSession session;

        @Override
        public void execute(AgentExecutionContext context, StreamingSession session) {
            this.session = session;
            scope = DurableRunContext.of(session);
            scopeWasJvmWide = DurableRunScopeHolder.get(RUN_ID) != null;
            session.complete();
        }

        @Override
        public String name() {
            return "capturing";
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int priority() {
            return 0;
        }

        @Override
        public void configure(AiConfig.LlmSettings settings) {
        }
    }

    private static final class RunSession implements StreamingSession {
        private boolean completed;

        @Override
        public Optional<String> runId() {
            return Optional.of(RUN_ID);
        }

        @Override
        public String sessionId() {
            return "s";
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
            completed = true;
        }

        @Override
        public void complete(String summary) {
            completed = true;
        }

        @Override
        public void error(Throwable t) {
            completed = true;
        }

        @Override
        public boolean isClosed() {
            return completed;
        }

        @Override
        public void emit(AiEvent event) {
        }
    }
}
