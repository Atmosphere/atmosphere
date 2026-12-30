// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import Tape from './Tape.vue'
import Workspace from './Workspace.vue'

/** Answer each read by the first matching end of its path, and record its headers. */
function serve(replies: [string, unknown][]) {
  const calls: { path: string; headers: Record<string, string> }[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const path = url.split('?')[0]
    calls.push({ path, headers: (init?.headers ?? {}) as Record<string, string> })
    const reply = replies.find(([end]) => path.endsWith(end))
    return new Response(JSON.stringify(reply ? reply[1] : {}), {
      status: reply ? 200 : 404, headers: { 'Content-Type': 'application/json' },
    })
  }))
  return calls
}

/** A server that gates admin reads answered 401 inside a tab its own probe had opened. */
describe('tabs of the admin plane send the token with every read', () => {
  beforeEach(() => { localStorage.setItem('atmosphere-auth-token', 'tok') })
  afterEach(() => {
    vi.unstubAllGlobals()
    localStorage.clear()
  })

  function expectToken(calls: ReturnType<typeof serve>, ends: string[]) {
    for (const end of ends) {
      expect(calls.some(c => c.path.endsWith(end)), `${end} was read`).toBe(true)
    }
    for (const call of calls) {
      expect(call.headers, call.path).toMatchObject({ 'X-Atmosphere-Auth': 'tok' })
    }
  }

  it('Tape: the runs, the steps of one and its replay', async () => {
    const run = { runId: 'r1', status: 'COMPLETED', startedAt: '2026-01-01T00:00:00Z' }
    const calls = serve([['/runs', [run]], ['/steps', { steps: [] }],
      ['/replay', { present: false }]])
    const wrapper = mount(Tape, { props: { active: true } })
    await flushPromises()
    await wrapper.get('[data-testid="tape-row"]').trigger('click')
    await wrapper.get('[data-testid="tape-replay-btn"]').trigger('click')
    await flushPromises()
    wrapper.unmount()
    expectToken(calls, ['/runs', '/steps', '/replay'])
  })

  it('Workspace: the owners, the sessions, the plan, the files and a file', async () => {
    const calls = serve([['/workspace/owners', [{ owner: 'ceo' }]],
      ['/sessions', [{ sessionId: 's1' }]], ['/plan', { steps: [] }],
      ['/files', { entries: [{ path: 'notes.md', directory: false, size: 1 }] }],
      ['/files/content', { content: 'x' }]])
    const wrapper = mount(Workspace, { props: { active: true } })
    await flushPromises()
    const load = wrapper.findAll('button').find(b => b.text() === 'Load')
    await load?.trigger('click')
    await flushPromises()
    await wrapper.get('[data-testid="workspace-file"]').trigger('click')
    await flushPromises()
    wrapper.unmount()
    expectToken(calls, ['/workspace/owners', '/sessions', '/plan', '/files', '/files/content'])
  })
})
