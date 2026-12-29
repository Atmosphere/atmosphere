import { test, expect } from '@playwright/test';
import { startSample, SAMPLES, type SampleServer } from './fixtures/sample-server';
import { connectWebSocket } from './helpers/transport-helper';

/** The demo auth token configured in the spring-boot-ai-chat sample fixture. */
const AUTH_TOKEN = 'demo-token';

let server: SampleServer;

test.beforeAll(async () => {
  test.setTimeout(120_000);
  server = await startSample(SAMPLES['spring-boot-ai-chat']);
});

test.afterAll(async () => {
  await server?.stop();
});

/**
 * Inject an init-script that patches the browser WebSocket constructor to
 * append the Atmosphere auth token as a query parameter.  The admin
 * dashboard HTML connects to /atmosphere/admin/events without any auth
 * token, so the AuthInterceptor would reject the connection.
 */
async function injectAuthToken(page: import('@playwright/test').Page) {
  await page.addInitScript((token: string) => {
    const OrigWS = window.WebSocket;
    // Patch WebSocket to inject the auth token into admin event stream connections.
    // The admin dashboard HTML connects without auth, which the AuthInterceptor rejects.
    (window as any).WebSocket = function (url: string | URL, protocols?: string | string[]) {
      const urlStr = typeof url === 'string' ? url : url.toString();
      if (urlStr.includes('/atmosphere/admin/events')) {
        const sep = urlStr.includes('?') ? '&' : '?';
        return new OrigWS(urlStr + sep + 'X-Atmosphere-Auth=' + encodeURIComponent(token), protocols);
      }
      return new OrigWS(url, protocols);
    };
    (window as any).WebSocket.CONNECTING = OrigWS.CONNECTING;
    (window as any).WebSocket.OPEN = OrigWS.OPEN;
    (window as any).WebSocket.CLOSING = OrigWS.CLOSING;
    (window as any).WebSocket.CLOSED = OrigWS.CLOSED;
    (window as any).WebSocket.prototype = OrigWS.prototype;

    // Patch fetch so the admin dashboard's REST mutations
    // (/api/admin/broadcasters/broadcast etc.) carry the token —
    // guardWrite now resolves a Principal from X-Atmosphere-Auth and
    // rejects anonymous callers with 401.
    const origFetch = window.fetch.bind(window);
    (window as any).fetch = (input: RequestInfo | URL, init?: RequestInit) => {
      const urlStr = typeof input === 'string'
          ? input : input instanceof URL ? input.toString() : (input as Request).url;
      if (urlStr && urlStr.includes('/api/admin/')) {
        const merged: RequestInit = { ...(init ?? {}) };
        const headers = new Headers(merged.headers ?? {});
        if (!headers.has('X-Atmosphere-Auth')) {
          headers.set('X-Atmosphere-Auth', token);
        }
        merged.headers = headers;
        return origFetch(input, merged);
      }
      return origFetch(input, init);
    };
  }, AUTH_TOKEN);
}

test.describe('Admin REST API', () => {
  test('overview returns UP with agent and broadcaster counts', async ({ request }) => {
    const res = await request.get(`${server.baseUrl}/api/admin/overview`);
    expect(res.ok()).toBeTruthy();

    const overview = await res.json();
    expect(overview.status).toBe('UP');
    expect(overview.broadcasters).toBeGreaterThan(0);
    expect(overview.agentCount).toBeGreaterThanOrEqual(0);
    expect(overview.handlers).toBeGreaterThan(0);
    expect(overview.interceptors).toBeGreaterThan(0);
    expect(overview.aiRuntime).toBeDefined();
  });

  test('agents endpoint returns agent list', async ({ request }) => {
    const res = await request.get(`${server.baseUrl}/api/admin/agents`);
    expect(res.ok()).toBeTruthy();

    const agents = await res.json();
    expect(Array.isArray(agents)).toBeTruthy();
  });

  test('broadcasters endpoint lists active broadcasters', async ({ request }) => {
    const res = await request.get(`${server.baseUrl}/api/admin/broadcasters`);
    expect(res.ok()).toBeTruthy();

    const broadcasters = await res.json();
    expect(broadcasters.length).toBeGreaterThan(0);

    // Each broadcaster has the expected fields
    const first = broadcasters[0];
    expect(first.id).toBeDefined();
    expect(first.className).toBeDefined();
    expect(typeof first.resourceCount).toBe('number');
    expect(typeof first.isDestroyed).toBe('boolean');
  });

  test('resources endpoint returns connected resources', async ({ request }) => {
    const res = await request.get(`${server.baseUrl}/api/admin/resources`);
    expect(res.ok()).toBeTruthy();

    const resources = await res.json();
    expect(Array.isArray(resources)).toBeTruthy();
    // No guaranteed connections at this point, just verify shape
  });

  test('handlers endpoint lists all handlers', async ({ request }) => {
    const res = await request.get(`${server.baseUrl}/api/admin/handlers`);
    expect(res.ok()).toBeTruthy();

    const handlers = await res.json();
    expect(handlers.length).toBeGreaterThan(0);

    // Admin event handler should be registered
    const adminHandler = handlers.find((h: any) => h.path === '/atmosphere/admin/events');
    expect(adminHandler).toBeDefined();
    expect(adminHandler.className).toBe('AdminEventHandler');
  });

  test('interceptors endpoint lists interceptor chain', async ({ request }) => {
    const res = await request.get(`${server.baseUrl}/api/admin/interceptors`);
    expect(res.ok()).toBeTruthy();

    const interceptors = await res.json();
    expect(interceptors.length).toBeGreaterThan(0);
    expect(interceptors[0].className).toBeDefined();
  });

  test('runtimes endpoint lists available AI runtimes', async ({ request }) => {
    const res = await request.get(`${server.baseUrl}/api/admin/runtimes`);
    expect(res.ok()).toBeTruthy();

    const runtimes = await res.json();
    expect(runtimes.length).toBeGreaterThanOrEqual(1);

    const runtime = runtimes[0];
    expect(runtime.name).toBeDefined();
    expect(typeof runtime.priority).toBe('number');
    expect(typeof runtime.isAvailable).toBe('boolean');
    expect(Array.isArray(runtime.capabilities)).toBeTruthy();
  });

  test('runtimes/active returns the active runtime', async ({ request }) => {
    const res = await request.get(`${server.baseUrl}/api/admin/runtimes/active`);
    expect(res.ok()).toBeTruthy();

    const active = await res.json();
    expect(active.name).toBeDefined();
    expect(active.isAvailable).toBe(true);
  });

  test('journal endpoint returns empty list when no coordinations', async ({ request }) => {
    // The journal carries agent-to-agent coordination content, so it is
    // default-DENY — authenticate the read (Invariant #6).
    const res = await request.get(`${server.baseUrl}/api/admin/journal`,
      { headers: { 'X-Atmosphere-Auth': AUTH_TOKEN } });
    expect(res.ok()).toBeTruthy();

    const events = await res.json();
    expect(Array.isArray(events)).toBeTruthy();
  });

  test('tasks endpoint returns empty list when no A2A tasks', async ({ request }) => {
    // Task rows carry the messages agents exchanged, so the read is gated.
    const res = await request.get(`${server.baseUrl}/api/admin/tasks`,
      { headers: { 'X-Atmosphere-Auth': AUTH_TOKEN } });
    expect(res.ok()).toBeTruthy();

    const tasks = await res.json();
    expect(Array.isArray(tasks)).toBeTruthy();
  });

  test('audit endpoint returns empty list initially', async ({ request }) => {
    // The audit log carries broadcast/unicast message bodies + principals, so
    // it is default-DENY — authenticate the read (Invariant #6).
    const res = await request.get(`${server.baseUrl}/api/admin/audit`,
      { headers: { 'X-Atmosphere-Auth': AUTH_TOKEN } });
    expect(res.ok()).toBeTruthy();

    const entries = await res.json();
    expect(Array.isArray(entries)).toBeTruthy();
  });

  test('recorded-content reads are denied without auth (Invariant #6)', async ({ request }) => {
    // Regression: governance/decisions embeds prompt + response previews and
    // session ids; audit + journal carry message/coordination content. All
    // must reject anonymous callers by default even with the general read
    // gate off.
    for (const path of [
      '/api/admin/governance/decisions',
      '/api/admin/audit',
      '/api/admin/journal',
      '/api/admin/tasks',
      '/api/admin/evals/runs',
      '/api/admin/workflow',
      '/api/admin/workflow/wf-1',
      '/api/admin/workflow/approvals',
    ]) {
      const res = await request.get(`${server.baseUrl}${path}`);
      expect(res.status(),
        `anonymous recorded-content read must be 401: ${path}`).toBe(401);
    }
  });
});

test.describe('Admin Write Operations', () => {
  // Admin write endpoints now enforce authentication — every mutating
  // POST / DELETE must carry the demo token so the AuthInterceptor
  // resolves a Principal before guardWrite consults the ControlAuthorizer.
  const AUTH_HEADER = { 'X-Atmosphere-Auth': AUTH_TOKEN };

  test('broadcast sends a message and appears in audit log', async ({ request }) => {
    const broadcastRes = await request.post(`${server.baseUrl}/api/admin/broadcasters/broadcast`, {
      headers: AUTH_HEADER,
      data: {
        broadcasterId: '/atmosphere/ai-chat',
        message: 'e2e test broadcast',
      },
    });
    expect(broadcastRes.ok()).toBeTruthy();

    const body = await broadcastRes.json();
    expect(body.status).toBe('broadcast sent');

    // Verify audit log recorded the action
    const auditRes = await request.get(`${server.baseUrl}/api/admin/audit`, { headers: AUTH_HEADER });
    const entries = await auditRes.json();
    const broadcastEntry = entries.find(
      (e: any) => e.action === 'broadcast' && e.target === '/atmosphere/ai-chat',
    );
    expect(broadcastEntry).toBeDefined();
    expect(broadcastEntry.success).toBe(true);
    expect(broadcastEntry.message).toBe('e2e test broadcast');
  });

  test('broadcast to unknown broadcaster returns 404', async ({ request }) => {
    const res = await request.post(`${server.baseUrl}/api/admin/broadcasters/broadcast`, {
      headers: AUTH_HEADER,
      data: {
        broadcasterId: '/nonexistent/path',
        message: 'should fail',
      },
    });
    expect(res.status()).toBe(404);
  });

  test('disconnect unknown resource returns 404', async ({ request }) => {
    const res = await request.delete(
      `${server.baseUrl}/api/admin/resources/nonexistent-uuid`,
      { headers: AUTH_HEADER },
    );
    expect(res.status()).toBe(404);
  });

  test('cancel unknown task returns 404', async ({ request }) => {
    const res = await request.post(
      `${server.baseUrl}/api/admin/tasks/nonexistent-task-id/cancel`,
      { headers: AUTH_HEADER },
    );
    expect(res.status()).toBe(404);
  });

  test('anonymous write (no auth) returns 401', async ({ request }) => {
    // Regression for the P0 "admin HTTP write is unauthenticated" finding —
    // removing the header must get a 401, proving guardWrite actually fires.
    const res = await request.post(`${server.baseUrl}/api/admin/broadcasters/broadcast`, {
      data: { broadcasterId: '/atmosphere/ai-chat', message: 'anon' },
    });
    expect(res.status()).toBe(401);
  });
});

test.describe('Admin Dashboard UI', () => {
  test('dashboard loads with status UP and correct counters', async ({ page }) => {
    await page.goto(`${server.baseUrl}/atmosphere/admin/`);

    // Header
    await expect(page.getByText('Atmosphere Admin')).toBeVisible({ timeout: 10_000 });
    await expect(page.getByText('Control Plane')).toBeVisible();

    // Status should be UP
    await expect(page.getByText('UP')).toBeVisible({ timeout: 10_000 });

    // Broadcasters section should have content
    await expect(page.getByText('Broadcasters').first()).toBeVisible();

    // The channel of the admin events should always exist
    await expect(page.getByText('/__atmosphere/admin/events')).toBeVisible({ timeout: 10_000 });
  });

  test('event stream connects and lists the events it receives', async ({ page, request }) => {
    await injectAuthToken(page);
    await page.goto(`${server.baseUrl}/atmosphere/admin/`);
    // A refused stream opens before it is closed, so "connected" alone would not
    // tell the two apart: an event listed in the feed does.
    await expect(async () => {
      const res = await request.post(`${server.baseUrl}/api/admin/broadcasters/broadcast`, {
        headers: { 'X-Atmosphere-Auth': AUTH_TOKEN },
        data: { broadcasterId: '/atmosphere/ai-chat', message: 'dashboard feed test' },
      });
      expect(res.ok()).toBeTruthy();
      await expect(page.locator('#event-feed .event-item', { hasText: 'MessageBroadcast' }).first())
        .toBeVisible({ timeout: 2_000 });
    }).toPass({ timeout: 20_000 });
    await expect(page.locator('#status-indicator')).toHaveText('Event stream: connected');
  });

  test('event stream refused without a token says so and does not reconnect', async ({ page }) => {
    let sockets = 0;
    page.on('websocket', (ws) => {
      if (ws.url().includes('/atmosphere/admin/events')) sockets++;
    });
    await page.goto(`${server.baseUrl}/atmosphere/admin/`);
    const indicator = page.locator('#status-indicator');
    await expect(indicator).toHaveText('Event stream: access denied (HTTP 401)', { timeout: 15_000 });
    // The page reconnects 3 s after a connection it lost: past that, a refused one stays closed.
    await page.waitForTimeout(5_000);
    await expect(indicator).toHaveText('Event stream: access denied (HTTP 401)');
    expect(sockets).toBe(1);
    await expect(page.locator('#event-feed .event-item')).toHaveCount(0);
  });

  // The former quarantine reason was a strict-mode collision on the literal
  // 'built-in', which appears in both the stats grid and the agents tab. The
  // fix is to scope every assertion to #tab-agents instead of the page, which
  // is what this test now does — no skip needed.
  test('agents tab shows AI runtimes and MCP tools sections', async ({ page }) => {
    await injectAuthToken(page);
    await page.goto(`${server.baseUrl}/atmosphere/admin/`);
    // Use the tab selector to avoid ambiguity with "Registered Agents" card header
    await page.locator('.tab', { hasText: 'Agents' }).click();

    const agentsTab = page.locator('#tab-agents');

    // Should show agents section
    await expect(agentsTab.getByText('Registered Agents')).toBeVisible({ timeout: 10_000 });

    // AI Runtimes section — scope to the tab content to avoid stats-grid collision
    await expect(agentsTab.getByText('AI Runtimes')).toBeVisible();
    await expect(agentsTab.getByText('built-in').first()).toBeVisible({ timeout: 5_000 });

    // MCP Tools section — exact match: the substring also hits the card's own
    // "No MCP tools" empty state, which is a strict-mode violation.
    await expect(agentsTab.getByText('MCP Tools', { exact: true })).toBeVisible();
  });

  test('journal tab has filter controls and query button', async ({ page }) => {
    await page.goto(`${server.baseUrl}/atmosphere/admin/`);
    await page.getByText('Journal').click();

    await expect(page.getByText('Coordination Events')).toBeVisible({ timeout: 10_000 });
    await expect(page.getByPlaceholder('Filter by coordination ID...')).toBeVisible();
    await expect(page.getByPlaceholder('Filter by agent...')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Query' })).toBeVisible();
  });

  test('control tab has broadcast, disconnect, and cancel forms', async ({ page }) => {
    await page.goto(`${server.baseUrl}/atmosphere/admin/`);
    await page.getByText('Control', { exact: true }).click();

    // Broadcast section
    await expect(page.getByText('Broadcast Message')).toBeVisible({ timeout: 10_000 });
    await expect(page.getByPlaceholder('e.g. /atmosphere/agent/myagent')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Send Broadcast' })).toBeVisible();

    // Disconnect section
    await expect(page.getByText('Disconnect Resource')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Disconnect' })).toBeVisible();

    // Cancel section
    await expect(page.getByText('Cancel A2A Task')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Cancel Task' })).toBeVisible();

    // Audit log section
    await expect(page.getByText('Audit Log')).toBeVisible();
  });

  test('broadcast from UI shows Sent confirmation and updates audit log', async ({ page }) => {
    await injectAuthToken(page);
    await page.goto(`${server.baseUrl}/atmosphere/admin/`);
    await page.getByText('Control', { exact: true }).click();

    // Fill in broadcast form
    await page.getByPlaceholder('e.g. /atmosphere/agent/myagent').fill('/atmosphere/ai-chat');
    await page.getByPlaceholder('Message to broadcast').fill('UI broadcast test');
    await page.getByRole('button', { name: 'Send Broadcast' }).click();

    // Wait for "Sent" confirmation
    await expect(page.locator('#ctrl-broadcast-result')).toContainText('Sent', { timeout: 5_000 });

    // Refresh audit log — target the refresh link inside the Audit Log card
    // (the Dashboard tab's Live Events card also has a "clear" link)
    await page.locator('#tab-control .refresh-btn').click();
    await expect(page.getByText('broadcast').last()).toBeVisible({ timeout: 5_000 });
  });
});

test.describe('Admin Event Stream', () => {
  test('WebSocket event stream delivers broadcast events', async ({ request }) => {
    // Connect to the event stream with auth token
    const conn = await connectWebSocket(server.baseUrl, '/atmosphere/admin/events', {
      headers: { 'X-Atmosphere-Auth': AUTH_TOKEN },
    });

    // Wait for connection to stabilize
    await new Promise(r => setTimeout(r, 2000));

    // Trigger a broadcast — carries the demo-token so guardWrite admits it.
    await request.post(`${server.baseUrl}/api/admin/broadcasters/broadcast`, {
      headers: { 'X-Atmosphere-Auth': AUTH_TOKEN },
      data: {
        broadcasterId: '/atmosphere/ai-chat',
        message: 'event stream test',
      },
    });

    // Wait for the event to arrive
    await new Promise(r => setTimeout(r, 3000));

    conn.close();

    // Should have received at least one MessageBroadcast event
    // The messages array is populated by the connectWebSocket helper
    const broadcastEvents = conn.messages.filter(m => m.includes('MessageBroadcast'));
    expect(broadcastEvents.length).toBeGreaterThanOrEqual(1);

    const event = JSON.parse(broadcastEvents[0]);
    expect(event.type).toBe('MessageBroadcast');
    expect(event.broadcasterId).toBe('/atmosphere/ai-chat');
  });
});
