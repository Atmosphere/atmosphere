// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import Observability from './Observability.vue'

/**
 * The Observability tab is offered for the actuator health plane alone. On a
 * host whose console info says `hasMetrics: false` (no metricsPath) the tab
 * still told the user "No atmosphere.* meters have recorded anything yet.
 * Send a message, then check back." — but no message can ever populate a
 * meters panel the server does not expose.
 */

function stubFetch(routes: Record<string, unknown>) {
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url in routes) return new Response(JSON.stringify(routes[url]), { status: 200 })
    return new Response('', { status: 404 })
  }))
}

describe('Observability without a metrics plane', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('shows Health and says the meters are not exposed instead of asking for traffic', async () => {
    stubFetch({ '/actuator/health': { status: 'UP' } })
    const wrapper = mount(Observability, {
      props: { active: true, healthPath: '/actuator/health' },
    })
    await flushPromises()

    expect(wrapper.get('[data-testid="health-status"]').text()).toContain('UP')
    expect(wrapper.find('[data-testid="metrics-empty"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('Send a message')
    expect(wrapper.get('[data-testid="metrics-not-exposed"]').text())
      .toContain('does not expose a metrics endpoint')
    wrapper.unmount()
  })

  it('keeps the send-a-message hint when the metrics plane exists but is still empty', async () => {
    stubFetch({
      '/actuator/health': { status: 'UP' },
      '/actuator/metrics': { names: [] },
    })
    const wrapper = mount(Observability, {
      props: {
        active: true, healthPath: '/actuator/health',
        metricsPath: '/actuator/metrics', metricsFormat: 'actuator',
      },
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="metrics-not-exposed"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="metrics-empty"]').text()).toContain('Send a message')
    wrapper.unmount()
  })
})

/**
 * Micrometer publishes a Timer's client-side percentiles as one gauge per phi
 * under `<name>.percentile`, tagged `phi`. Actuator merges every series a query
 * matches, summing VALUE, so the untagged `<name>.percentile` is p50 + p90 +
 * p95 + p99 — a "percentile" larger than the timer's own max. Each percentile
 * must be read under its own phi tag, and labelled like the Prometheus format's
 * `quantile` label (p50 / p90 / p95 / p99).
 */
describe('Observability percentiles on the actuator format', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  const base = '/actuator/metrics'
  const timer = 'atmosphere.ai.prompt.duration'
  const companion = `${timer}.percentile`
  const phiUrl = (phi: string, extra = '') =>
    `${base}/${companion}?${extra}tag=${encodeURIComponent(`phi:${phi}`)}`
  const gauge = (value: number, tags: Array<{ tag: string; values: string[] }>) => ({
    name: companion,
    measurements: [{ statistic: 'VALUE', value }],
    availableTags: tags,
  })
  const oneModel = [
    { tag: 'model', values: ['demo'] },
    { tag: 'provider', values: ['ollama'] },
  ]
  const phis = { '0.5': 0.82, '0.9': 1.42, '0.95': 1.54, '0.99': 1.57 }

  function routes(perPhiTags: Array<{ tag: string; values: string[] }>) {
    const r: Record<string, unknown> = {
      [base]: { names: [timer, companion] },
      [`${base}/${timer}`]: {
        name: timer,
        measurements: [
          { statistic: 'COUNT', value: 4 },
          { statistic: 'TOTAL_TIME', value: 4 },
          { statistic: 'MAX', value: 1.59 },
        ],
        availableTags: oneModel,
      },
      // What actuator answers untagged: the four phi gauges summed.
      [`${base}/${companion}`]: gauge(6.17,
        [...oneModel, { tag: 'phi', values: Object.keys(phis) }]),
    }
    for (const [phi, value] of Object.entries(phis)) {
      r[phiUrl(phi)] = gauge(value, perPhiTags)
    }
    return r
  }

  async function mountActuator(r: Record<string, unknown>) {
    stubFetch(r)
    const wrapper = mount(Observability, {
      props: { active: true, metricsPath: base, metricsFormat: 'actuator' },
    })
    await flushPromises()
    return wrapper
  }

  it('shows each phi under its own pNN column, never the summed gauge', async () => {
    const wrapper = await mountActuator(routes(oneModel))
    const panel = wrapper.get(`[data-testid="meter-${timer}"]`)
    const headers = panel.findAll('th').map(th => th.text())
    expect(headers).toEqual(['series', 'mean', 'max', 'total', 'samples',
      'p50', 'p90', 'p95', 'p99'])
    expect(headers).not.toContain('percentile')

    const cells = panel.findAll('tbody td').map(td => td.text())
    expect(cells.slice(5)).toEqual(['820 ms', '1.42 s', '1.54 s', '1.57 s'])
    expect(cells).toContain('1.59 s')
    expect(cells).not.toContain('6.17 s')
    wrapper.unmount()
  })

  it('never shows a percentile estimate above the max it was drawn from', async () => {
    // Micrometer's histogram estimate can land a bucket above the largest
    // sample: rag-chat reported p90/p95/p99 = 3.288 s against MAX = 3.259 s.
    const r = routes(oneModel)
    r[phiUrl('0.99')] = gauge(1.62, oneModel)
    const wrapper = await mountActuator(r)
    const panel = wrapper.get(`[data-testid="meter-${timer}"]`)
    const cells = panel.findAll('tbody td').map(td => td.text())
    expect(cells.slice(5)).toEqual(['820 ms', '1.42 s', '1.54 s', '1.59 s'])
    expect(cells).not.toContain('1.62 s')
    wrapper.unmount()
  })

  it('omits a percentile that actuator merged across several models', async () => {
    // Two models behind one row: actuator would sum their p95 gauges, and a
    // sum of percentiles is not a percentile of anything.
    const wrapper = await mountActuator(routes([
      { tag: 'model', values: ['a', 'b'] },
      { tag: 'provider', values: ['ollama'] },
    ]))
    const panel = wrapper.get(`[data-testid="meter-${timer}"]`)
    const headers = panel.findAll('th').map(th => th.text())
    expect(headers).toEqual(['series', 'mean', 'max', 'total', 'samples'])
    expect(panel.text()).not.toContain('6.17 s')
    wrapper.unmount()
  })

  it('reads a split meter\'s percentiles per row, under the row\'s own tag', async () => {
    const tool = 'atmosphere.ai.tool.duration'
    const toolCompanion = `${tool}.percentile`
    const toolTimer = (max: number, tags: Array<{ tag: string; values: string[] }>) => ({
      name: tool,
      measurements: [
        { statistic: 'COUNT', value: 2 },
        { statistic: 'TOTAL_TIME', value: 1 },
        { statistic: 'MAX', value: max },
      ],
      availableTags: tags,
    })
    const r: Record<string, unknown> = {
      [base]: { names: [tool, toolCompanion] },
      [`${base}/${tool}`]: toolTimer(0.9, [{ tag: 'tool', values: ['search', 'weather'] }]),
      [`${base}/${tool}?tag=${encodeURIComponent('tool:search')}`]: toolTimer(0.9, oneModel),
      [`${base}/${tool}?tag=${encodeURIComponent('tool:weather')}`]: toolTimer(0.3, oneModel),
      [`${base}/${toolCompanion}`]: gauge(9, [{ tag: 'phi', values: ['0.95'] }]),
    }
    const rowUrl = (t: string) => `${base}/${toolCompanion}?tag=${encodeURIComponent(`tool:${t}`)}`
      + `&tag=${encodeURIComponent('phi:0.95')}`
    r[rowUrl('search')] = gauge(0.8, oneModel)
    r[rowUrl('weather')] = gauge(0.25, oneModel)

    const wrapper = await mountActuator(r)
    const panel = wrapper.get(`[data-testid="meter-${tool}"]`)
    expect(panel.findAll('th').map(th => th.text()).at(-1)).toBe('p95')
    const rows = panel.findAll('[data-testid="series-row"]')
      .map(row => row.findAll('td').map(td => td.text()))
    expect(rows.map(cells => [cells[0], cells.at(-1)])).toEqual([
      ['search', '800 ms'],
      ['weather', '250 ms'],
    ])
    wrapper.unmount()
  })
})
