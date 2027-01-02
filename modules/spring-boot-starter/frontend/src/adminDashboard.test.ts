// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest'
// The admin dashboard is a standalone page, not part of the Console SPA: one
// copy per host (Spring Boot 4, Spring Boot 3, Quarkus). Every copy runs here.
import sb4Dashboard from '../../src/main/resources/META-INF/resources/atmosphere/admin/index.html?raw'
import sb3Dashboard from '../../../spring-boot3-starter/src/main/resources/META-INF/resources/atmosphere/admin/index.html?raw'
import quarkusDashboard from '../../../quarkus-admin-extension/runtime/src/main/resources/META-INF/resources/admin/index.html?raw'
import sb4Evals from '../../src/main/resources/META-INF/resources/atmosphere/admin/evals.html?raw'
import sb3Evals from '../../../spring-boot3-starter/src/main/resources/META-INF/resources/atmosphere/admin/evals.html?raw'
import sb4Workflows from '../../src/main/resources/META-INF/resources/atmosphere/admin/workflow.html?raw'
import sb3Workflows from '../../../spring-boot3-starter/src/main/resources/META-INF/resources/atmosphere/admin/workflow.html?raw'

const WORKFLOW_PAGES: Array<[string, string]> = [
  ['spring-boot-starter', sb4Workflows],
  ['spring-boot3-starter', sb3Workflows],
]

const EVAL_PAGES: Array<[string, string]> = [
  ['spring-boot-starter', sb4Evals],
  ['spring-boot3-starter', sb3Evals],
]

const DASHBOARDS: Array<[string, string]> = [
  ['spring-boot-starter', sb4Dashboard],
  ['spring-boot3-starter', sb3Dashboard],
  ['quarkus-admin-extension', quarkusDashboard],
]

type Route = { status: number; body: unknown }
type RouteSource = Route | ((init?: RequestInit) => Route)

interface Dashboard {
  win: Window
  doc: Document
  sockets: FakeSocket[]
}

class FakeSocket {
  onopen: (() => void) | null = null
  onmessage: ((e: { data: string }) => void) | null = null
  onclose: (() => void) | null = null
  constructor(readonly url: string, registry: FakeSocket[]) {
    registry.push(this)
  }
  close() {}
}

/**
 * Boot one dashboard copy in its own iframe window, with fetch and WebSocket
 * replaced before the page script runs. `routes` maps an /api/admin path
 * prefix to a canned answer; anything else answers 200 [].
 */
function boot(html: string, routes: Record<string, RouteSource>): Dashboard {
  const iframe = document.createElement('iframe')
  document.body.appendChild(iframe)
  const win = iframe.contentWindow as Window & typeof globalThis
  const sockets: FakeSocket[] = []
  win.fetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input).replace('/api/admin', '')
    const match = Object.keys(routes).find((prefix) => path.startsWith(prefix))
    const source = match ? routes[match] : { status: 200, body: [] }
    const route = typeof source === 'function' ? source(init) : source
    return new Response(JSON.stringify(route.body), { status: route.status })
  }) as typeof fetch
  win.WebSocket = class extends FakeSocket {
    constructor(url: string) { super(url, sockets) }
  } as unknown as typeof WebSocket
  // The page's own timers, unless the test runs on fake ones.
  if (vi.isFakeTimers()) {
    Object.assign(win, { setTimeout, clearTimeout, setInterval, clearInterval })
  }
  win.document.open()
  win.document.write(html)
  win.document.close()
  return { win, doc: win.document, sockets }
}

async function settle() {
  for (let i = 0; i < 5; i++) await new Promise((r) => setTimeout(r, 0))
}

function openTab(d: Dashboard, tab: string) {
  ;(d.doc.querySelector(`.tab[data-tab="${tab}"]`) as HTMLElement).click()
}

/** A value that would build an element, and close an attribute, if it were read as markup. */
const TAGGED = `<b class="from-value">"it's" & bold</b>`

/** The elements the page built out of a TAGGED value: none, when values are text. */
function elementsFromValues(d: Dashboard): number {
  return d.doc.querySelectorAll('.from-value').length
}

/** The badges of an element, as [text, class] pairs. */
function badges(d: Dashboard, id: string): Array<[string | null, string]> {
  return Array.from(d.doc.querySelectorAll(`#${id} .badge-sm`)).map((el) => [el.textContent, el.className])
}

/** The text of each cell of an element's table, row by row. */
function cells(d: Dashboard, id: string): Array<Array<string | null>> {
  return Array.from(d.doc.querySelectorAll(`#${id} tbody tr`))
    .map((tr) => Array.from(tr.querySelectorAll('td')).map((td) => td.textContent))
}

afterEach(() => {
  vi.useRealTimers()
  document.body.innerHTML = ''
})

describe.each(DASHBOARDS)('admin dashboard (%s)', (_host, html) => {
  /**
   * The journal and audit reads sit behind the default-deny content-read
   * gate. `api()` turned the 401 into null and the tab rendered its empty
   * state, so an operator could not tell "unauthorized" from "nothing
   * recorded".
   */
  it('shows an unauthorized journal and audit read as access denied, not as empty', async () => {
    const d = boot(html, {
      '/journal': { status: 401, body: { error: 'Unauthorized' } },
      '/audit': { status: 401, body: { error: 'Unauthorized' } },
    })
    await settle()

    openTab(d, 'journal')
    await settle()
    const journal = d.doc.getElementById('journal-list')!.textContent ?? ''
    expect(journal).not.toContain('No journal events')
    expect(journal).toContain('Access denied')
    expect(journal).toContain('content-read-auth-required')

    openTab(d, 'control')
    await settle()
    const audit = d.doc.getElementById('audit-list')!.textContent ?? ''
    expect(audit).not.toContain('No audit entries')
    expect(audit).toContain('Access denied')
  })

  it('reports another failed read with its status and keeps the empty state for a real empty list', async () => {
    const d = boot(html, {
      '/journal': { status: 500, body: { error: 'boom' } },
      '/audit': { status: 200, body: [] },
    })
    await settle()

    openTab(d, 'journal')
    await settle()
    const journal = d.doc.getElementById('journal-list')!.textContent ?? ''
    expect(journal).toContain('HTTP 500')
    expect(journal).not.toContain('No journal events')

    openTab(d, 'control')
    await settle()
    expect(d.doc.getElementById('audit-list')!.textContent).toContain('No audit entries')
  })

  /**
   * The first loadDashboard() runs before the dashboard's own admin-events
   * socket is open, so the CONNECTIONS tile read 0 until the 15 s refresh
   * while /overview already counted that socket.
   */
  it('refreshes the CONNECTIONS tile once its own event socket is open', async () => {
    let connections = 0
    const d = boot(html, {
      '/overview': () => ({ status: 200, body: { status: 'UP', connections, broadcasters: 1, agentCount: 0 } }),
    })
    await settle()
    expect(connectionsTile(d)).toBe('0')

    // The server registers the dashboard's socket, then it opens.
    connections = 1
    d.sockets[0].onopen?.()
    await settle()
    expect(connectionsTile(d)).toBe('1')
  })

  /**
   * Every live event triggered the three-request overview/broadcasters/
   * resources refresh: one streamed AI turn produced 59 requests in about
   * 40 s. A burst of events now coalesces into one trailing refresh that
   * still shows the state after the last event.
   */
  it('coalesces a burst of live events into one refresh that reflects the last event', async () => {
    let connections = 1
    let overviewReads = 0
    const d = boot(html, {
      '/overview': () => {
        overviewReads++
        return { status: 200, body: { status: 'UP', connections, broadcasters: 1, agentCount: 0 } }
      },
    })
    await settle()
    d.sockets[0].onopen?.()
    await settle()
    const before = overviewReads

    for (let i = 0; i < 20; i++) {
      connections = 2
      d.sockets[0].onmessage?.({ data: JSON.stringify({ type: 'MessageBroadcast', broadcasterId: '/chat', resourceCount: 2 }) })
    }
    await settle()
    // The feed is live: every event is listed at once.
    expect(d.doc.getElementById('event-feed')!.children.length).toBe(20)
    expect(overviewReads - before).toBeLessThanOrEqual(1)

    await new Promise((r) => setTimeout(r, 1200))
    await settle()
    expect(overviewReads - before).toBe(1)
    expect(connectionsTile(d)).toBe('2')
  })

  /** Clients choose these ids: a broadcaster path, a tracking id. */
  it('shows the values of the dashboard tab as text', async () => {
    const d = boot(html, {
      '/overview': { status: 200, body: { status: TAGGED, connections: 3, broadcasters: 1, agentCount: 0, aiRuntime: TAGGED } },
      '/broadcasters': { status: 200, body: [{ id: TAGGED, className: TAGGED, resourceCount: 0 }] },
      // The page shows the first 12 characters of a tracking id.
      '/resources': { status: 200, body: [{ uuid: '<b>id</b><i>-0123', transport: TAGGED, broadcaster: TAGGED }] },
    })
    await settle()

    expect(elementsFromValues(d)).toBe(0)
    expect(d.doc.querySelector('#resources-list b')).toBeNull()
    expect(cells(d, 'broadcasters-list')).toEqual([[TAGGED, TAGGED, '0']])
    expect(cells(d, 'resources-list')).toEqual([['<b>id</b><i>...', TAGGED, TAGGED]])
    expect(badges(d, 'resources-list')).toEqual([[TAGGED, 'badge-sm badge-blue']])
    const tiles = Array.from(d.doc.querySelectorAll('#stats-grid .value')).map((el) => el.textContent)
    expect(tiles).toEqual([TAGGED, '3', '1', '0', '0', '0', TAGGED])
  })

  it('shows the values of the agents tab as text, and its badges as badges', async () => {
    const d = boot(html, {
      '/agents': {
        status: 200,
        body: [{ name: TAGGED, version: TAGGED, path: TAGGED, headless: true, protocols: ['a2a', TAGGED] }],
      },
      '/runtimes': { status: 200, body: [{ name: TAGGED, priority: 0, isAvailable: true, capabilities: ['TOOLS', TAGGED] }] },
      '/mcp/tools': { status: 200, body: [{ name: TAGGED, description: TAGGED, params: [] }] },
    })
    await settle()
    openTab(d, 'agents')
    await settle()

    expect(elementsFromValues(d)).toBe(0)
    expect(cells(d, 'agents-list')).toEqual([[TAGGED, TAGGED, TAGGED, 'headless', `a2a ${TAGGED}`]])
    expect(badges(d, 'agents-list')).toEqual([
      ['headless', 'badge-sm badge-yellow'],
      ['a2a', 'badge-sm badge-blue'],
      [TAGGED, 'badge-sm badge-blue'],
    ])
    expect(cells(d, 'runtimes-list')).toEqual([[TAGGED, '0', 'yes', `TOOLS ${TAGGED}`]])
    expect(badges(d, 'runtimes-list')).toEqual([
      ['yes', 'badge-sm badge-green'],
      ['TOOLS', 'badge-sm badge-blue'],
      [TAGGED, 'badge-sm badge-blue'],
    ])
    expect(cells(d, 'mcp-tools-list')).toEqual([[TAGGED, TAGGED, '0']])
  })

  it('shows the journal and audit values as text, an absent one as an empty cell', async () => {
    const d = boot(html, {
      '/journal': {
        status: 200,
        body: [{ type: `AgentFailed ${TAGGED}`, coordinationId: '<b>12345', agentName: TAGGED, skill: TAGGED, duration: 1.5, timestamp: null }],
      },
      '/audit': {
        status: 200,
        body: [{ timestamp: '2026-01-01T10:00:00Z', action: TAGGED, target: TAGGED, principal: null, success: false }],
      },
    })
    await settle()

    openTab(d, 'journal')
    await settle()
    expect(cells(d, 'journal-list')).toEqual([[`AgentFailed ${TAGGED}`, '<b>12345', TAGGED, TAGGED, '1.5', '']])
    expect(badges(d, 'journal-list')).toEqual([[`AgentFailed ${TAGGED}`, 'badge-sm badge-red']])

    openTab(d, 'control')
    await settle()
    const time = new Date('2026-01-01T10:00:00Z').toLocaleTimeString()
    expect(cells(d, 'audit-list')).toEqual([[time, TAGGED, TAGGED, '', 'no']])
    expect(badges(d, 'audit-list')).toEqual([[TAGGED, 'badge-sm badge-blue'], ['no', 'badge-sm badge-red']])
    expect(elementsFromValues(d)).toBe(0)
  })

  it('shows the meters as text, and their badges as badges', async () => {
    const d = boot(html, {
      '/metrics/all': { status: 200, body: [{ name: TAGGED, type: TAGGED, value: 0 }] },
      '/metrics': { status: 200, body: { backpressure: { drops: 2 }, broadcastLatency: { count: 1, meanMs: TAGGED } } },
    })
    await settle()
    openTab(d, 'observability')
    await settle()

    expect(elementsFromValues(d)).toBe(0)
    expect(cells(d, 'metrics-all')).toEqual([[TAGGED, TAGGED, '0']])
    expect(cells(d, 'metrics-latency')[1]).toEqual(['Mean (ms)', TAGGED])
    expect(badges(d, 'metrics-backpressure')).toEqual([['2', 'badge-sm badge-red'], ['0', 'badge-sm badge-green']])
  })

  it('says that a figure is not measured, where it used to show a zero', async () => {
    const d = boot(html, {
      '/metrics': { status: 200, body: { connections: { active: 3 } } },
    })
    await settle()
    openTab(d, 'observability')
    await settle()

    for (const id of ['metrics-cache', 'metrics-backpressure']) {
      expect(d.doc.getElementById(id)!.textContent).toContain('Not measured in this application')
    }
    expect(cells(d, 'metrics-connections').map(row => row[0])).not.toContain('Active Rooms')
  })

  // Quarkus's page has no Flow tab.
  it.runIf(html.includes('data-tab="flow"'))('shows the flow edges and nodes as text', async () => {
    const d = boot(html, {
      '/flow': {
        status: 200,
        body: {
          nodes: [{ id: TAGGED, label: TAGGED }],
          edges: [{ from: TAGGED, to: TAGGED, dispatches: 1, successes: 1, failures: 0, averageDurationMs: 4 }],
        },
      },
    })
    await settle()
    openTab(d, 'flow')
    await settle()

    expect(elementsFromValues(d)).toBe(0)
    expect(cells(d, 'flow-edges')).toEqual([[TAGGED, TAGGED, '1', '1', '0', '4']])
  })

  const CUT = '<b>id</b><i>-0123'
  it.each([
    [{ type: 'ResourceConnected', uuid: CUT, transport: TAGGED, broadcaster: TAGGED }, `<b>id</b><i>... via ${TAGGED} on ${TAGGED}`],
    [{ type: 'ResourceDisconnected', uuid: CUT, reason: TAGGED }, `<b>id</b><i>... (${TAGGED})`],
    [{ type: 'BroadcasterCreated', id: TAGGED }, TAGGED],
    [{ type: 'BroadcasterDestroyed', id: TAGGED }, TAGGED],
    [{ type: 'MessageBroadcast', broadcasterId: TAGGED, resourceCount: 2 }, `${TAGGED} to 2 resources`],
    [{ type: 'TaskStateChanged', taskId: CUT, oldState: TAGGED, newState: TAGGED }, `<b>id</b><i>... ${TAGGED} -> ${TAGGED}`],
    [{ type: 'AgentDispatched', agentName: TAGGED, skill: TAGGED }, `${TAGGED} / ${TAGGED}`],
    [{ type: 'AgentCompleted', agentName: TAGGED, duration: 1.5 }, `${TAGGED} in 1.5`],
    [{ type: 'ControlActionExecuted', action: TAGGED, target: TAGGED }, `${TAGGED} on ${TAGGED}`],
    // A kind the page has no wording for is shown whole.
    [{ type: TAGGED, agentName: TAGGED }, JSON.stringify({ type: TAGGED, agentName: TAGGED })],
  ])('shows the event %o as text', async (event, text) => {
    const d = boot(html, {})
    await settle()
    d.sockets[0].onopen?.()
    d.sockets[0].onmessage?.({ data: JSON.stringify(event) })
    await settle()

    const item = d.doc.querySelector('#event-feed .event-item')!
    expect(Array.from(item.children).map((el) => el.tagName)).toEqual(['SPAN', 'SPAN', 'SPAN'])
    expect(item.querySelectorAll('*').length).toBe(3)
    expect(item.children[1].textContent).toBe(event.type)
    expect(item.children[2].textContent).toBe(text)
  })

  const indicator = (d: Dashboard) => d.doc.getElementById('status-indicator')!.textContent
  const feed = (d: Dashboard) => d.doc.getElementById('event-feed')!.textContent
  const OVERVIEW = { status: 200, body: { status: 'UP', connections: 1, broadcasters: 1, agentCount: 0 } }

  /**
   * A refused stream looks to the browser like a server that is down: the page
   * said "reconnecting..." and asked again every 3 s, for ever. The server
   * refuses a WebSocket after its upgrade, so it opens before it closes; a proxy
   * may refuse the upgrade itself.
   */
  it.each([
    [401, true], [403, true], [401, false], [403, false],
  ])('says a refused event stream is one, and connects once the reads are served (%i, opened first: %s)', async (status, opens) => {
    vi.useFakeTimers()
    let overview: Route = { status, body: { error: 'Refused' } }
    const d = boot(html, { '/overview': () => overview })
    await vi.advanceTimersByTimeAsync(0)
    expect(d.sockets).toHaveLength(1)

    if (opens) d.sockets[0].onopen?.()
    d.sockets[0].onclose?.()
    await vi.advanceTimersByTimeAsync(0)
    expect(indicator(d)).toBe(`Event stream: access denied (HTTP ${status})`)
    expect(feed(d)).toContain(`Access denied (HTTP ${status})`)
    expect(feed(d)).toContain('needs an authenticated caller')
    // Another setting, which would not open the stream.
    expect(feed(d)).not.toContain('content-read-auth-required')

    await vi.advanceTimersByTimeAsync(60_000)
    expect(d.sockets).toHaveLength(1)

    overview = OVERVIEW
    await vi.advanceTimersByTimeAsync(15_000)
    expect(d.sockets).toHaveLength(2)
    d.sockets[1].onopen?.()
    await vi.advanceTimersByTimeAsync(0)
    expect(indicator(d)).toBe('Event stream: connected')
    expect(feed(d)).toBe('')
    await vi.advanceTimersByTimeAsync(60_000)
    expect(d.sockets).toHaveLength(2)
  })

  /** On Spring Boot a TokenValidator bean guards the connections, whatever the reads answer. */
  it('says so when only the stream is refused, and connects once it is served', async () => {
    vi.useFakeTimers()
    let stream: Route = { status: 401, body: {} }
    const d = boot(html, { '/overview': OVERVIEW, '/atmosphere/admin/events': () => stream })
    await vi.advanceTimersByTimeAsync(0)
    d.sockets[0].onopen?.()
    d.sockets[0].onclose?.()
    await vi.advanceTimersByTimeAsync(0)
    expect(indicator(d)).toBe('Event stream: access denied (HTTP 401)')
    await vi.advanceTimersByTimeAsync(60_000)
    expect(d.sockets).toHaveLength(1)
    expect(indicator(d)).toBe('Event stream: access denied (HTTP 401)')

    stream = { status: 200, body: {} }
    await vi.advanceTimersByTimeAsync(15_000)
    expect(d.sockets).toHaveLength(2)
  })

  it('keeps the events it received when a later connection is refused', async () => {
    vi.useFakeTimers()
    let overview: Route = OVERVIEW
    const d = boot(html, { '/overview': () => overview })
    await vi.advanceTimersByTimeAsync(0)
    d.sockets[0].onopen?.()
    d.sockets[0].onmessage?.({ data: JSON.stringify({ type: 'BroadcasterCreated', id: '/chat' }) })

    d.sockets[0].onclose?.()
    await vi.advanceTimersByTimeAsync(3000)
    expect(d.sockets).toHaveLength(2)
    overview = { status: 401, body: { error: 'Refused' } }
    d.sockets[1].onopen?.()
    d.sockets[1].onclose?.()
    await vi.advanceTimersByTimeAsync(60_000)
    expect(d.sockets).toHaveLength(2)
    expect(indicator(d)).toContain('access denied (HTTP 401)')
    expect(feed(d)).toContain('/chat')
  })

  it.each<[string, boolean, RouteSource]>([
    ['a stream that had opened', true, OVERVIEW],
    ['a stream that never opened, the reads being served', false, OVERVIEW],
    ['a server in error', false, { status: 503, body: {} }],
    ['a server that does not answer', false, () => { throw new TypeError('Failed to fetch') }],
  ])('reconnects after 3 s: %s', async (_case, opened, answer) => {
    vi.useFakeTimers()
    let overview: RouteSource = OVERVIEW
    const d = boot(html, { '/overview': (init) => typeof overview === 'function' ? overview(init) : overview })
    await vi.advanceTimersByTimeAsync(0)
    if (opened) d.sockets[0].onopen?.()
    await vi.advanceTimersByTimeAsync(0)

    overview = answer
    d.sockets[0].onclose?.()
    await vi.advanceTimersByTimeAsync(2900)
    expect(indicator(d)).toBe('Event stream: disconnected (reconnecting...)')
    expect(d.sockets).toHaveLength(1)
    await vi.advanceTimersByTimeAsync(100)
    expect(d.sockets).toHaveLength(2)
  })
})

describe.each(EVAL_PAGES)('eval dashboard (%s)', (_host, html) => {
  /**
   * The Spring Boot 3 starter ships the page without the /evals routes, and
   * its read gate answers 401 for the runs before the request is routed: the
   * page asked the operator to authenticate for a route that does not exist.
   */
  it('says the eval API is not served when it has no route, not to authenticate', async () => {
    const d = boot(html, {
      '/evals/baselines': { status: 404, body: { error: 'Not Found' } },
      '/evals/runs': { status: 401, body: { error: 'Unauthorized' } },
    })
    await settle()

    expect(d.doc.getElementById('status')!.textContent).toContain('does not serve the eval API')
    expect(d.doc.querySelector('#runs-table')!.textContent).not.toContain('authenticate')
    expect(d.doc.getElementById('record-runs')!.hidden).toBe(true)
  })

  /**
   * With atmosphere.admin.http-read-auth-required=true the gate answers every
   * admin read before it is routed, on a host without the eval API too.
   */
  it.each([401, 403])('says the eval API may not be served when every admin read is refused (%i)', async (status) => {
    const d = boot(html, {
      '/evals/baselines': { status, body: { error: 'Refused' } },
      '/evals/runs': { status, body: { error: 'Refused' } },
    })
    await settle()

    const message = d.doc.getElementById('status')!.textContent
    expect(message).toContain('may not serve')
    expect(message).toContain('Spring Boot 3 starter has none')
    expect(d.doc.querySelector('#baseline-table')!.textContent).toContain(`Access denied (HTTP ${status})`)
    expect(d.doc.querySelector('#runs-table')!.textContent).toContain(`Access denied (HTTP ${status})`)
    // That flag would not open them: the general gate refused.
    expect(d.doc.querySelector('#runs-table')!.textContent).not.toContain('content-read-auth-required')
  })

  it('still reports a refused read of the runs beside the open baselines', async () => {
    const d = boot(html, {
      '/evals/baselines': {
        status: 200,
        body: [{ baseline: 'smoke', total: 2, passed: 1, passRate: 0.5, lastVerdict: true, lastRunAt: null }],
      },
      '/evals/runs': { status: 401, body: { error: 'Unauthorized' } },
    })
    await settle()

    expect(d.doc.querySelector('#baseline-table')!.textContent).toContain('smoke')
    expect(d.doc.querySelector('#runs-table')!.textContent).toContain('Access denied (HTTP 401)')
    expect(d.doc.getElementById('record-runs')!.hidden).toBe(false)
  })

  it('shows the recorded values as text', async () => {
    const run = { timestamp: TAGGED, baseline: TAGGED, passed: true, judgeModel: TAGGED, agentVersion: TAGGED }
    const d = boot(html, {
      '/evals/baselines': {
        status: 200,
        body: [{ baseline: TAGGED, total: TAGGED, passed: TAGGED, passRate: 0.5, lastVerdict: true, lastRunAt: TAGGED }],
      },
      '/evals/runs': { status: 200, body: [run] },
    })
    await settle()

    expect(elementsFromValues(d)).toBe(0)
    const [baseline] = cells(d, 'baseline-table')
    expect([baseline[0], baseline[1], baseline[4]]).toEqual([TAGGED, TAGGED, TAGGED])
    expect(baseline[2]).toContain(`50% (${TAGGED}/${TAGGED})`)
    expect(cells(d, 'runs-table')[0].slice(0, 5)).toEqual([TAGGED, TAGGED, 'PASS', TAGGED, TAGGED])
    expect(d.doc.querySelector('#runs-table pre')!.textContent).toBe(JSON.stringify(run, null, 2))
  })
})

describe.each(WORKFLOW_PAGES)('workflow page (%s)', (_host, html) => {
  const list = (d: Dashboard) => d.doc.getElementById('workflow-list')!.textContent
  const status = (d: Dashboard) => d.doc.getElementById('status')!.textContent
  const createButton = (d: Dashboard) => d.doc.getElementById('new-workflow') as HTMLButtonElement

  /**
   * Workflow definitions are default-deny: the list kept saying "Loading" and
   * the page reported a failed GET, which says neither what was refused nor
   * how to open it.
   */
  it.each([401, 403])('says a refused read of the definitions is one, and what opens it (%i)', async (code) => {
    const d = boot(html, {
      '/workflow/plans': { status: 503, body: { error: 'Workflow engine not wired' } },
      '/workflow': { status: code, body: { error: 'Refused' } },
    })
    await settle()

    expect(list(d)).toContain(`Access denied (HTTP ${code})`)
    expect(list(d)).toContain('content-read-auth-required=false')
    expect(list(d)).not.toContain('Loading')
    expect(status(d)).toBe('')
    expect(createButton(d).disabled).toBe(false)
  })

  /** The flag above would open nothing when the general gate refuses every read. */
  it.each([401, 403])('says every admin read was refused, on a host that may serve none (%i)', async (code) => {
    const d = boot(html, { '/workflow': { status: code, body: { error: 'Refused' } } })
    await settle()

    expect(list(d)).toBe(`Access denied (HTTP ${code})`)
    expect(status(d)).toContain('may not serve')
    expect(status(d)).toContain('Spring Boot 3 starter has none')
  })

  /** The Spring Boot 3 starter ships the page, not the routes, and refuses the read before routing it. */
  it('says the workflow API is not served when it has no route, not to authenticate', async () => {
    const d = boot(html, {
      '/workflow/plans': { status: 404, body: { error: 'Not Found' } },
      '/workflow': { status: 401, body: { error: 'Unauthorized' } },
    })
    await settle()

    expect(list(d)).toBe('Not available')
    expect(status(d)).toContain('does not serve the workflow API')
    expect(status(d)).not.toContain('uthenticate')
    expect(createButton(d).disabled).toBe(true)
  })

  it('shows the values of a definition as text', async () => {
    const d = boot(html, {
      '/workflow/plans': { status: 200, body: [] },
      '/workflow': { status: 200, body: [{ id: TAGGED, name: TAGGED, description: TAGGED, nodes: [], edges: [], version: 1 }] },
    })
    await settle()
    expect(list(d)).toBe(`${TAGGED} (v1)`)

    ;(d.doc.querySelector('#workflow-list li') as HTMLElement).click()
    expect(d.doc.getElementById('editor-title')!.textContent).toBe(`Editing ${TAGGED} (v1)`)
    expect((d.doc.getElementById('wf-id') as HTMLInputElement).value).toBe(TAGGED)
    expect(elementsFromValues(d)).toBe(0)
  })

  it('takes a list it had loaded off the page when a later read is refused', async () => {
    let refused = false
    const d = boot(html, {
      '/workflow/plans': { status: 200, body: [] },
      '/workflow': () => refused
        ? { status: 401, body: { error: 'Unauthorized' } }
        : { status: 200, body: [{ id: 'wf-1', name: 'Escalation', nodes: [], edges: [], version: 1 }] },
    })
    await settle()
    expect(list(d)).toContain('Escalation (v1)')

    refused = true
    await (d.win as unknown as { refresh: () => Promise<void> }).refresh()
    expect(list(d)).not.toContain('Escalation')
    expect(list(d)).toContain('Access denied (HTTP 401)')
  })

  /**
   * The answer to a save names the workflow and its version, not its graph: the
   * editor showed {} for the workflow just saved, and saving again emptied it.
   */
  it.each([200, 401])('keeps the graph in the editor after a save, for the next one (list: %i)', async (code) => {
    const nodes = [
      { id: 'triage', type: 'agent', label: 'Triage', config: { agent: 'triage' } },
      { id: 'reply', type: 'agent', label: 'Reply', config: { agent: 'reply' } },
    ]
    const edges = [{ from: 'triage', to: 'reply' }]
    const posted: Array<Record<string, unknown>> = []
    const d = boot(html, {
      '/workflow/plans': { status: 200, body: [] },
      '/workflow': (init) => {
        if (init?.method !== 'POST') return { status: code, body: code === 200 ? posted.slice(-1) : { error: 'Refused' } }
        const manifest = JSON.parse(String(init.body))
        posted.push(manifest)
        const { id, name, version, updatedAt } = manifest
        return { status: 200, body: { id, name, version, updatedAt } }
      },
    })
    await settle()
    const field = (id: string) => d.doc.getElementById(id) as HTMLInputElement
    const save = async () => {
      field('save-btn').click()
      await settle()
    }

    createButton(d).click()
    field('wf-id').value = 'support'
    field('wf-name').value = 'Support'
    field('wf-description').value = 'Triage, then reply'
    field('wf-manifest').value = JSON.stringify({ nodes, edges })
    await save()
    expect(JSON.parse(field('wf-manifest').value)).toEqual({ nodes, edges })
    expect(field('wf-description').value).toBe('Triage, then reply')

    await save()
    expect(posted).toHaveLength(2)
    expect(posted[1]).toMatchObject({ version: 2, nodes, edges, description: 'Triage, then reply' })
    expect(posted[1].createdAt).toBe(posted[0].createdAt)
  })
})

function connectionsTile(d: Dashboard): string | undefined {
  const tile = Array.from(d.doc.querySelectorAll('#stats-grid .stat'))
    .find((el) => el.querySelector('.label')?.textContent === 'Connections')
  return tile?.querySelector('.value')?.textContent ?? undefined
}
