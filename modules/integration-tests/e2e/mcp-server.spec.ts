import { test, expect } from '@playwright/test';
import { startSample, SAMPLES, type SampleServer } from './fixtures/sample-server';
import { connectWebSocket, waitFor } from './helpers/transport-helper';

let server: SampleServer;

test.beforeAll(async () => {
  server = await startSample(SAMPLES['spring-boot-mcp-server']);
});

test.afterAll(async () => {
  await server?.stop();
});

test.describe('MCP Server Chat', () => {
  test('WebSocket connects to chat endpoint', async () => {
    const client = await connectWebSocket(server.baseUrl, '/atmosphere/chat');
    expect(client.ws.readyState).toBe(1); // OPEN
    client.close();
  });

  // Regression: the chat @ManagedService was mis-mapped to /atmosphere/ai-chat
  // while the frontend connects to /atmosphere/chat, so messages 404'd and never
  // delivered. With the paths aligned, the broadcast round-trips.
  test('user can send and receive messages', async () => {
    const sender = await connectWebSocket(server.baseUrl, '/atmosphere/chat');
    const receiver = await connectWebSocket(server.baseUrl, '/atmosphere/chat');
    await new Promise(r => setTimeout(r, 500));

    const msg = JSON.stringify({ author: 'Alice', message: 'Hello from MCP!' });
    sender.ws.send(msg);

    await waitFor(
      () => receiver.messages.some(m => m.includes('Hello from MCP!')),
      10_000,
    );

    const received = receiver.messages.find(m => m.includes('Hello from MCP!'));
    expect(received).toBeDefined();

    sender.close();
    receiver.close();
  });

  test('message includes author', async () => {
    const sender = await connectWebSocket(server.baseUrl, '/atmosphere/chat');
    const receiver = await connectWebSocket(server.baseUrl, '/atmosphere/chat');
    await new Promise(r => setTimeout(r, 500));

    const msg = JSON.stringify({ author: 'Eve', message: 'MCP chat works!' });
    sender.ws.send(msg);

    await waitFor(
      () => receiver.messages.some(m => m.includes('Eve') && m.includes('MCP chat works!')),
      10_000,
    );

    sender.close();
    receiver.close();
  });

  test('multiple messages delivered in order', async () => {
    const sender = await connectWebSocket(server.baseUrl, '/atmosphere/chat');
    const receiver = await connectWebSocket(server.baseUrl, '/atmosphere/chat');
    await new Promise(r => setTimeout(r, 500));

    for (let i = 1; i <= 3; i++) {
      sender.ws.send(JSON.stringify({ author: 'Sender', message: `msg-${i}` }));
      await new Promise(r => setTimeout(r, 100));
    }

    await waitFor(
      () => receiver.messages.filter(m => m.includes('msg-')).length >= 3,
      10_000,
    );

    for (let i = 1; i <= 3; i++) {
      expect(receiver.messages.some(m => m.includes(`msg-${i}`))).toBe(true);
    }

    sender.close();
    receiver.close();
  });

  // Regression (F3): the console's static <meta> CSP carried frame-src 'self',
  // which blocked the MCP Apps sandbox from framing its distinct sibling origin
  // (localhost<->127.0.0.1) — the "Server Clock" app showed "This content is
  // blocked". The CSP is now a server response header on index.html with
  // frame-src widened to the sandbox origin, so the cross-origin sandbox loads
  // and the inner app renders. The sandbox proxy itself gets NO restrictive CSP
  // so its inline bootstrap script can run.
  test('MCP Apps sandbox iframe loads cross-origin', async ({ page }) => {
    const cspErrors: string[] = [];
    page.on('console', (m) => {
      if (/Content Security Policy|frame-src/i.test(m.text())) {
        cspErrors.push(m.text());
      }
    });

    await page.goto(server.baseUrl + '/atmosphere/console/');
    await page.getByTestId('tab-apps').click();
    await page.getByTestId('mcp-app-clock_app').click();

    const frame = page.locator('[data-testid="mcp-app-frame"]');
    await expect(frame).toBeVisible();
    // Cross-origin sibling → proxy double-iframe (not the same-origin srcdoc path).
    await expect(frame).toHaveAttribute('data-sandbox-mode', 'proxy');

    // Drill through the sandbox proxy into the inner app document and assert it
    // actually rendered — proof the cross-origin frame was NOT CSP-blocked.
    const inner = page
      .frameLocator('[data-testid="mcp-app-frame"]')
      .frameLocator('iframe');
    await expect(inner.getByTestId('mcp-app-label')).toHaveText('Atmosphere MCP App', {
      timeout: 10_000,
    });
    // The clock starts at "--:--:--" and its inline script ticks it to a real
    // time — proof the inner app's script ran (sandbox CSP not over-restricted).
    await expect(inner.getByTestId('mcp-clock')).not.toHaveText('--:--:--', {
      timeout: 10_000,
    });

    expect(cspErrors, `CSP errors logged: ${cspErrors.join(' | ')}`).toEqual([]);
  });

  // Regression: a link clicked inside a rendered MCP App navigated the app's
  // frame to an external page, and that page inherited the App Bridge. Both
  // the proxy and the console trusted a message by event.source alone, and the
  // frame's WindowProxy survives navigation, so the page's tools/call went out
  // to /atmosphere/mcp with the console's session and the result came back.
  // The external page posts from <head> and holds its load event open with a
  // request that never completes, so a bridge that only closes on the frame's
  // load event does not pass this test.
  for (const mode of ['proxy', 'direct'] as const) {
    test(`a page an MCP App navigates to gets no bridge (${mode})`, async ({ page }) => {
      const probe = `navigated-page-probe-${mode}`;
      const external = 'http://navigated-page.invalid';
      const forwarded: string[] = [];
      page.on('request', (req) => {
        if (req.url().includes('/atmosphere/mcp') && (req.postData() ?? '').includes(probe)) {
          forwarded.push(req.postData() ?? '');
        }
      });
      const externalLoads: string[] = [];
      await page.context().route(`${external}/**`, async (route) => {
        externalLoads.push(route.request().url());
        if (route.request().url().endsWith('/hold')) {
          return; // never answered: the page's load event never fires
        }
        await route.fulfill({
          contentType: 'text/html',
          body: `<!doctype html><html><head><script>
            window.reply = 'none';
            addEventListener('message', (e) => {
              if (e.data && e.data.id === 9001) { window.reply = JSON.stringify(e.data); }
            });
            parent.postMessage({ jsonrpc: '2.0', id: 9001, method: 'tools/call',
              params: { name: '${probe}', arguments: {} } }, '*');
          </script></head><body>external<img src="${external}/hold"></body></html>`,
        });
      });

      // localhost has a loopback sibling origin (127.0.0.1), so the console
      // loads the proxy from there; [::1] has none, so it loads the proxy from
      // its own origin under an opaque sandbox.
      const base = mode === 'proxy' ? server.baseUrl : server.baseUrl.replace('localhost', '[::1]');
      await page.goto(base + '/atmosphere/console/');
      await page.getByTestId('tab-apps').click();
      await page.getByTestId('mcp-app-clock_app').click();
      await expect(page.locator('[data-testid="mcp-app-frame"]'))
        .toHaveAttribute('data-sandbox-mode', mode);

      const app = page.frameLocator('[data-testid="mcp-app-frame"]').frameLocator('iframe');
      // The bridge works for the app itself: its clock ticks.
      await expect(app.getByTestId('mcp-clock')).not.toHaveText('--:--:--', { timeout: 10_000 });

      // An ordinary link in the app, clicked by the user.
      await app.locator('body').evaluate((body, href) => {
        const a = document.createElement('a');
        a.id = 'navigation-probe';
        a.href = href;
        a.textContent = 'Open documentation';
        body.appendChild(a);
      }, `${external}/page`);
      await app.locator('#navigation-probe').click();
      await page.waitForTimeout(2_000);

      expect(forwarded, 'tools/call from the navigated page reached /atmosphere/mcp').toEqual([]);
      for (const frame of page.frames()) {
        if (frame.url().startsWith(external)) {
          expect(await frame.evaluate(() => (window as unknown as { reply: string }).reply),
            'the navigated page received a bridge reply').toBe('none');
        }
      }
      expect(externalLoads, 'the app frame was allowed to navigate to an external page').toEqual([]);
    });
  }
});
