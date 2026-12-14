import { defineConfig, devices } from '@playwright/test';

/** Cross-browser specs run on Firefox/WebKit when E2E_ALL_BROWSERS is set. */
const crossBrowserSpecs = /\/(chat|multi-client|sse-transport|long-polling-transport|transport-fallback|webtransport-fallback)\.spec\.ts/;

/**
 * Smoke / Deep CI split:
 *   - Tag critical tests with @smoke in their title (e.g. test('@smoke basic chat …'))
 *   - Set SMOKE_ONLY=true to run only @smoke tests (used for PR CI)
 *   - Full suite runs on push-to-main and nightly
 *
 * Flaky test exclusion:
 *   - Tag known-flaky tests with @flaky in their title
 *   - Set INCLUDE_FLAKY=false to exclude them from CI runs
 */
const grepFilter = process.env.SMOKE_ONLY === 'true' ? /@smoke/ : undefined;
const grepInvert = process.env.INCLUDE_FLAKY === 'false' ? /@flaky/ : undefined;

/**
 * Playwright configuration for Atmosphere E2E tests.
 *
 * Each sample application runs on a specific port. Tests that share port 8080
 * are configured as serial projects to avoid conflicts.
 *
 * Set E2E_ALL_BROWSERS=true to also run a subset of specs on Firefox and WebKit.
 */
export default defineConfig({
  testDir: './e2e',
  timeout: 90_000,
  expect: { timeout: process.env.CI ? 15_000 : 10_000 },
  fullyParallel: false,
  retries: 1,
  grep: grepFilter,
  grepInvert: grepInvert,
  workers: 1,
  reporter: [['html', { open: 'never' }], ['list']],

  use: {
    headless: true,
    screenshot: 'only-on-failure',
    trace: 'on-first-retry',
  },

  projects: [
    {
      name: 'chat',
      testMatch: /\/chat\.spec\.ts/,
    },
    {
      name: 'spring-boot-chat',
      testMatch: /spring-boot-chat\.spec\.ts/,
    },
    {
      name: 'multi-client',
      testMatch: /multi-client\.spec\.ts/,
    },
    {
      name: 'embedded-jetty-chat',
      testMatch: /embedded-jetty-chat\.spec\.ts/,
    },
    {
      name: 'quarkus-chat',
      testMatch: /quarkus-chat\.spec\.ts/,
    },
    {
      name: 'ai-chat',
      testMatch: /spring-boot-ai-chat\.spec\.ts/,
    },
    {
      name: 'openai-endpoint',
      testMatch: /openai-endpoint\.spec\.ts/,
    },
    {
      name: 'quarkus-ai-chat',
      testMatch: /quarkus-ai-chat\.spec\.ts/,
    },
    {
      name: 'durable-sessions',
      testMatch: /durable-sessions\.spec\.ts/,
    },
    {
      name: 'mcp-server',
      testMatch: /mcp-server\.spec\.ts/,
    },
    {
      name: 'mcp-client',
      testMatch: /mcp-client\.spec\.ts/,
    },
    {
      name: 'grpc-browser',
      testMatch: /grpc-browser\.spec\.ts/,
    },
    {
      name: 'ai-filters',
      testMatch: /ai-filters\.spec\.ts/,
    },
    {
      name: 'ai-fanout',
      testMatch: /ai-fanout\.spec\.ts/,
    },
    {
      name: 'ai-cache',
      testMatch: /ai-cache\.spec\.ts/,
    },
    {
      name: 'ai-routing',
      testMatch: /ai-routing\.spec\.ts/,
    },
    {
      name: 'ai-budget',
      testMatch: /ai-budget\.spec\.ts/,
    },
    {
      name: 'ai-budget-circuit-breaker',
      testMatch: /ai-budget-circuit-breaker\.spec\.ts/,
    },
    {
      name: 'ai-confidence-elicitation',
      testMatch: /ai-confidence-elicitation\.spec\.ts/,
    },
    {
      name: 'ai-decision-model',
      testMatch: /ai-decision-model\.spec\.ts/,
    },
    {
      name: 'ai-intent-routing',
      testMatch: /ai-intent-routing\.spec\.ts/,
    },
    {
      name: 'ai-passivation',
      testMatch: /ai-passivation\.spec\.ts/,
    },
    {
      name: 'ai-cache-coalescing',
      testMatch: /ai-cache-coalescing\.spec\.ts/,
    },
    {
      name: 'ai-cost-routing',
      testMatch: /ai-cost-routing\.spec\.ts/,
    },
    {
      name: 'ai-combined-cost-cache',
      testMatch: /ai-combined-cost-cache\.spec\.ts/,
    },
    {
      name: 'ai-classroom',
      testMatch: /\/ai-classroom\.spec\.ts/,
    },
    {
      name: 'spring-boot-ai-classroom',
      testMatch: /spring-boot-ai-classroom\.spec\.ts/,
    },
    {
      name: 'ai-memory',
      testMatch: /ai-memory\.spec\.ts/,
    },
    {
      name: 'ai-tools',
      testMatch: /ai-tools\.spec\.ts/,
    },
    {
      name: 'rag-chat',
      testMatch: /rag-chat\.spec\.ts/,
    },
    {
      name: 'browser-agent',
      testMatch: /browser-agent\.spec\.ts/,
    },
    {
      name: 'a2a-agent',
      testMatch: /a2a-agent\.spec\.ts/,
    },
    {
      name: 'passivation-agent',
      testMatch: /passivation-agent\.spec\.ts/,
    },
    {
      name: 'agui-chat',
      testMatch: /agui-chat\.spec\.ts/,
    },
    {
      name: 'multi-agent-startup-team',
      testMatch: /multi-agent-startup-team\.spec\.ts/,
    },
    {
      name: 'dentist-agent',
      testMatch: /dentist-agent\.spec\.ts/,
    },
    {
      name: 'channels-chat',
      testMatch: /channels-chat\.spec\.ts/,
    },
    {
      name: 'rooms-api',
      testMatch: /rooms-api\.spec\.ts/,
    },
    {
      name: 'team-rooms',
      testMatch: /team-rooms\.spec\.ts/,
    },
    {
      name: 'ai-session-stats',
      testMatch: /ai-session-stats\.spec\.ts/,
    },
    {
      name: 'ai-error-recovery',
      testMatch: /ai-error-recovery\.spec\.ts/,
    },
    {
      name: 'ai-events',
      testMatch: /ai-events\.spec\.ts/,
    },
    {
      name: 'ai-identity',
      testMatch: /ai-identity\.spec\.ts/,
    },
    {
      name: 'ai-memory-strategies',
      testMatch: /ai-memory-strategies\.spec\.ts/,
    },
    {
      name: 'ai-chat-features',
      testMatch: /ai-chat-features\.spec\.ts/,
    },
    {
      name: 'unified-console',
      testMatch: /unified-console\.spec\.ts/,
    },
    {
      name: 'mcp-tools',
      testMatch: /mcp-tools\.spec\.ts/,
    },
    {
      name: 'chat-observability',
      testMatch: /chat-observability\.spec\.ts/,
    },
    {
      name: 'durable-session-token',
      testMatch: /durable-session-token\.spec\.ts/,
    },
    {
      name: 'room-typing-direct',
      testMatch: /room-typing-direct\.spec\.ts/,
    },
    // ── Wave 1-6 feature tests ──
    {
      name: 'ai-multimodal',
      testMatch: /ai-multimodal\.spec\.ts/,
    },
    {
      name: 'ai-cache-hint',
      testMatch: /ai-cache-hint\.spec\.ts/,
    },
    {
      name: 'ai-embedding',
      testMatch: /ai-embedding\.spec\.ts/,
    },
    {
      name: 'ai-gap-coverage',
      testMatch: /ai-gap-coverage\.spec\.ts/,
    },
    {
      name: 'ai-retry-policy',
      testMatch: /ai-retry-policy\.spec\.ts/,
    },
    {
      name: 'ai-tool-call-delta',
      testMatch: /ai-tool-call-delta\.spec\.ts/,
    },
    {
      name: 'ai-structured-output',
      testMatch: /ai-structured-output\.spec\.ts/,
    },
    {
      name: 'ai-jfr-observability',
      testMatch: /ai-jfr-observability\.spec\.ts/,
    },
    {
      name: 'ai-tool-permission',
      testMatch: /ai-tool-permission\.spec\.ts/,
    },
    {
      name: 'ai-coordinator-first-run',
      testMatch: /ai-coordinator-first-run\.spec\.ts/,
    },
    {
      name: 'ai-episodic-memory',
      testMatch: /ai-episodic-memory\.spec\.ts/,
    },
    {
      name: 'ai-lifecycle-listener',
      testMatch: /ai-lifecycle-listener\.spec\.ts/,
    },
    {
      name: 'ai-models',
      testMatch: /ai-models\.spec\.ts/,
    },
    {
      name: 'ai-hitl-real-flow',
      testMatch: /ai-hitl-real-flow\.spec\.ts/,
    },
    {
      name: 'ai-human-input',
      testMatch: /ai-human-input\.spec\.ts/,
    },
    // ── Real-LLM tier (Tier 1 Ollama / Tier 2 paid) ──
    {
      name: 'real-llm-chat',
      testMatch: /real-llm-chat\.spec\.ts/,
    },
    {
      name: 'real-llm-decision',
      testMatch: /real-llm-decision\.spec\.ts/,
    },
    // ── Transport tests ──
    {
      name: 'webtransport',
      // Anchored: unanchored it also matched ai-reattach-webtransport.spec.ts.
      testMatch: /\/webtransport\.spec\.ts/,
      use: {
        // WebTransport with self-signed certs requires serverCertificateHashes
        // which is only supported in real Chrome, not Playwright's bundled Chromium
        channel: 'chrome',
      },
    },
    {
      name: 'sse-transport',
      testMatch: /sse-transport\.spec\.ts/,
    },
    {
      name: 'long-polling-transport',
      testMatch: /long-polling-transport\.spec\.ts/,
    },
    {
      name: 'transport-fallback',
      // Anchored on the path separator: unanchored, this regex also matched
      // webtransport-fallback.spec.ts, which ran here by accident rather than
      // under a project of its own.
      testMatch: /\/transport-fallback\.spec\.ts/,
    },
    {
      name: 'webtransport-fallback',
      testMatch: /\/webtransport-fallback\.spec\.ts/,
    },
    {
      name: 'reconnection',
      testMatch: /reconnection\.spec\.ts/,
    },
    // ── Admin Control Plane ──
    {
      name: 'admin-dashboard',
      testMatch: /admin-dashboard\.spec\.ts/,
    },
    {
      name: 'admin-quarkus',
      testMatch: /admin-quarkus\.spec\.ts/,
    },
    {
      name: 'admin-coverage',
      testMatch: /admin-coverage\.spec\.ts/,
    },
    // ── P1: Coverage gaps ──
    {
      name: 'otel-chat',
      testMatch: /otel-chat\.spec\.ts/,
    },
    {
      name: 'xss-protection',
      testMatch: /xss-protection\.spec\.ts/,
    },
    {
      name: 'auth-rejection',
      testMatch: /auth-rejection\.spec\.ts/,
    },
    {
      name: 'auth-token',
      testMatch: /auth-token\.spec\.ts/,
    },
    {
      name: 'ai-streaming-dom',
      testMatch: /ai-streaming-dom\.spec\.ts/,
    },
    {
      name: 'offline-queue',
      testMatch: /offline-queue\.spec\.ts/,
    },
    {
      name: 'history-cache',
      testMatch: /history-cache\.spec\.ts/,
    },
    // ── Client resilience through the bundled Atmosphere Console ──
    // The Console that spring-boot-chat and spring-boot-ai-classroom serve:
    // its offline queue and the (queued) mark, the sinceId re-join replay,
    // and the presence chip, with the network cut for real through
    // helpers/network-switch.ts. These five specs sat in no project until
    // 2026-09-30, so they ran nowhere.
    {
      name: 'offline-queue-browser',
      testMatch: /\/offline-queue-browser\.spec\.ts/,
    },
    {
      name: 'history-sync',
      testMatch: /\/history-sync\.spec\.ts/,
    },
    {
      name: 'optimistic-updates',
      testMatch: /\/optimistic-updates\.spec\.ts/,
    },
    {
      name: 'presence-count',
      testMatch: /\/presence-count\.spec\.ts/,
    },
    {
      name: 'classroom-resilience',
      testMatch: /\/classroom-resilience\.spec\.ts/,
    },
    // ── P2: Deeper coverage ──
    {
      name: 'message-ordering',
      testMatch: /message-ordering\.spec\.ts/,
    },
    {
      name: 'large-payload',
      testMatch: /large-payload\.spec\.ts/,
    },
    {
      name: 'slow-consumer',
      testMatch: /slow-consumer\.spec\.ts/,
    },
    {
      name: 'connection-timeout',
      testMatch: /connection-timeout\.spec\.ts/,
    },
    {
      name: 'durable-session-identity',
      testMatch: /durable-session-identity\.spec\.ts/,
    },
    // ── SQE gist coverage ──
    {
      name: 'console-http-check',
      testMatch: /console-http-check\.spec\.ts/,
    },
    {
      name: 'a2a-discovery',
      testMatch: /a2a-discovery\.spec\.ts/,
    },
    {
      name: 'sample-matrix-smoke',
      testMatch: /sample-matrix-smoke\.spec\.ts/,
    },
    // ── P0: Gap analysis coverage ──
    // redis-clustering / kafka-clustering / wasync-client were browser-suite
    // no-op placeholders (test.skip). Their real coverage lives in the Java
    // integration-tests lane — RedisClusteringTest, KafkaClusteringTest (both
    // Testcontainers), and wasync ChatIntegrationTest/ClientTest — so the empty
    // Playwright specs were false confidence and were removed.
    {
      name: 'kotlin-dsl',
      testMatch: /kotlin-dsl\.spec\.ts/,
    },
    {
      name: 'cross-transport-interop',
      testMatch: /cross-transport-interop\.spec\.ts/,
    },
    // ── P1: Gap analysis coverage ──
    {
      name: 'mcp-bidirectional',
      testMatch: /mcp-bidirectional\.spec\.ts/,
    },
    {
      name: 'a2a-multi-hop',
      testMatch: /a2a-multi-hop\.spec\.ts/,
    },
    {
      name: 'coordinator-remote',
      testMatch: /coordinator-remote\.spec\.ts/,
    },
    {
      name: 'durable-session-restart',
      testMatch: /durable-session-restart\.spec\.ts/,
    },
    {
      name: 'agui-sse-lifecycle',
      testMatch: /agui-sse-lifecycle\.spec\.ts/,
    },
    {
      name: 'spring-boot3-parity',
      testMatch: /spring-boot3-parity\.spec\.ts/,
    },
    // ── P2: Gap analysis coverage ──
    {
      name: 'concurrent-protocol-access',
      testMatch: /concurrent-protocol-access\.spec\.ts/,
    },
    {
      name: 'coordinator-journal',
      testMatch: /coordinator-journal\.spec\.ts/,
    },
    {
      name: 'coordinator-activity',
      testMatch: /coordinator-activity\.spec\.ts/,
    },
    {
      name: 'auth-oauth-jwt',
      testMatch: /auth-oauth-jwt\.spec\.ts/,
    },
    {
      name: 'otel-span-correlation',
      testMatch: /otel-span-correlation\.spec\.ts/,
    },
    {
      name: 'channel-gateway',
      testMatch: /channel-gateway\.spec\.ts/,
    },
    {
      name: 'backpressure-bounded-queue',
      testMatch: /backpressure-bounded-queue\.spec\.ts/,
    },
    {
      name: 'webtransport-raw',
      testMatch: /webtransport-raw\.spec\.ts/,
    },
    {
      name: 'session-token-expiry',
      testMatch: /session-token-expiry\.spec\.ts/,
    },
    // ── HITL approval wire protocol (Phase 0) ──
    {
      name: 'ai-hitl-approval',
      testMatch: /ai-hitl-approval\.spec\.ts/,
    },
    // ── ExecutionHandle.cancel() wire-level regression matrix ──
    {
      name: 'ai-cancel',
      testMatch: /ai-cancel\.spec\.ts/,
    },
    // ── AI reattach grace across a page reload (WebSocket, SSE, long-polling) ──
    {
      name: 'ai-reattach-reload',
      testMatch: /\/ai-reattach-reload\.spec\.ts/,
    },
    // ── The Console reattaches to its in-flight answer across a page reload ──
    {
      name: 'ai-reattach-console',
      testMatch: /\/ai-reattach-console\.spec\.ts/,
    },
    // ── The same reload over WebTransport (Chrome: serverCertificateHashes) ──
    {
      name: 'ai-reattach-webtransport',
      testMatch: /\/ai-reattach-webtransport\.spec\.ts/,
      use: {
        channel: 'chrome',
      },
    },
    // ── CLI runtime (verifies `atmosphere run` launches working console) ──
    {
      name: 'cli-runtime',
      testMatch: /cli-runtime\.spec\.ts/,
    },
    // ── Durable HITL checkpoint agent (4.0.36 gap #1) ──
    {
      name: 'checkpoint-agent',
      testMatch: /checkpoint-agent\.spec\.ts/,
    },
    // ── Orchestration primitives ──
    {
      name: 'orchestration-primitives',
      testMatch: /orchestration-primitives\.spec\.ts/,
    },
    // ── Deep-agent harness primitives (task spawn, floors, runtime truth) ──
    {
      name: 'deep-agent-harness',
      testMatch: /deep-agent-harness\.spec\.ts/,
    },
    // ── Cross-tab isolation regression (commit 1fbb0958f0) ──
    // One project, one spec file, ~12 sample boots in sequence inside the spec.
    // Pins that two simultaneous Console tabs against any @AiEndpoint/@Agent
    // sample never share prompts. The spec sequences the sample lifecycles
    // itself (test.describe per sample with beforeAll/afterAll), so a single
    // matrix leg is enough — splitting across legs would re-pay the JVM
    // warm-up + Maven .m2 cache cost per leg with no parallelism benefit.
    {
      name: 'cross-tab-isolation',
      testMatch: /cross-tab-isolation\.spec\.ts/,
    },
    // ── Cross-browser (opt-in via E2E_ALL_BROWSERS=true) ──
    ...(process.env.E2E_ALL_BROWSERS ? [
      {
        name: 'firefox',
        testMatch: crossBrowserSpecs,
        use: { ...devices['Desktop Firefox'] },
      },
      {
        name: 'webkit',
        testMatch: crossBrowserSpecs,
        use: { ...devices['Desktop Safari'] },
      },
    ] : []),
  ],
});
