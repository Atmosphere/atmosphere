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

afterEach(() => {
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
