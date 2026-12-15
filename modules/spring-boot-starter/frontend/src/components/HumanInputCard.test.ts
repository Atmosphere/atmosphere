// @vitest-environment jsdom
import { describe, it, expect, vi, afterEach } from 'vitest'
import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import HumanInputCard from './HumanInputCard.vue'
import type { PendingHumanInput } from '../composables/useAtmosphereChat'

/**
 * The card of a question the server waits for a person to answer: it checks a
 * JSON answer as it is typed, brings back a refused answer to correct, clears
 * the server's refusal once the person edits it, counts down the time left,
 * and is announced to assistive technology.
 */

function question(overrides: Partial<PendingHumanInput> = {}): PendingHumanInput {
  return {
    requestId: 'hin_7f3a9c21d0e4b5a6',
    questionKey: 'plan',
    prompt: 'Where should we publish?',
    jsonSchema: { type: 'object' },
    answerType: 'object',
    context: {},
    expiresIn: 30,
    requestedAt: Date.now(),
    ...overrides,
  }
}

describe('HumanInputCard', () => {
  afterEach(() => { vi.useRealTimers() })

  it('disables Answer while a JSON answer does not parse, and emits it once it does', async () => {
    const card = mount(HumanInputCard, { props: { question: question() } })
    const answer = card.find('[data-testid="human-input-answer"]')
    expect(answer.attributes('disabled')).toBeDefined()

    await card.find('[data-testid="human-input-text"]').setValue('{channel: launch')
    expect(answer.attributes('disabled')).toBeDefined()
    expect(card.find('[data-testid="human-input-error"]').text()).toMatch(/^Not valid JSON/)

    await card.find('[data-testid="human-input-text"]').setValue('{"channel":"#launch"}')
    expect(answer.attributes('disabled')).toBeUndefined()
    await answer.trigger('click')
    expect(card.emitted('answer')).toEqual([['hin_7f3a9c21d0e4b5a6', '{"channel":"#launch"}']])
  })

  it('takes plain text when the schema names no type', async () => {
    const card = mount(HumanInputCard, { props: { question: question({ jsonSchema: null, answerType: '' }) } })
    await card.find('[data-testid="human-input-text"]').setValue('hello')
    expect(card.find('[data-testid="human-input-error"]').exists()).toBe(false)
    expect(card.find('[data-testid="human-input-answer"]').attributes('disabled')).toBeUndefined()
  })

  it('refills a refused answer and clears the refusal once the person edits it', async () => {
    const card = mount(HumanInputCard, {
      props: { question: question({ lastAnswer: '{"channel":42}', error: 'Human input answer refused' }) },
    })
    const text = card.find('[data-testid="human-input-text"]')
    expect((text.element as HTMLTextAreaElement).value).toBe('{"channel":42}')
    expect(card.find('[data-testid="human-input-error"]').text()).toBe('Human input answer refused')
    expect(text.attributes('aria-invalid')).toBe('true')

    await text.setValue('{"channel":"#launch"}')
    expect(card.find('[data-testid="human-input-error"]').exists()).toBe(false)
    expect(text.attributes('aria-invalid')).toBe('false')
  })

  it('emits a decline with the reason typed', async () => {
    const card = mount(HumanInputCard, { props: { question: question() } })
    await card.find('[data-testid="human-input-reason"]').setValue('not before Monday')
    await card.find('[data-testid="human-input-decline"]').trigger('click')
    expect(card.emitted('decline')).toEqual([['hin_7f3a9c21d0e4b5a6', 'not before Monday']])
  })

  it('counts down the time left from when the question arrived', async () => {
    vi.useFakeTimers()
    const card = mount(HumanInputCard, {
      props: { question: question({ expiresIn: 30, requestedAt: Date.now() - 10_000 }) },
    })
    expect(card.find('[data-testid="human-input-expiry"]').text()).toBe('20s to answer')
    vi.advanceTimersByTime(5_000)
    await nextTick()
    expect(card.find('[data-testid="human-input-expiry"]').text()).toBe('15s to answer')
    vi.advanceTimersByTime(20_000)
    await nextTick()
    expect(card.find('[data-testid="human-input-expiry"]').text()).toBe('Time is up')
    card.unmount()
  })

  it('counts down to a parked question\'s real deadline, not from when a replayed card arrived', async () => {
    vi.useFakeTimers()
    const card = mount(HumanInputCard, {
      props: { question: question({ expiresIn: 600, requestedAt: Date.now(), parked: true, expiresAt: Date.now() + 90_000 }) },
    })
    expect(card.find('[data-testid="human-input-expiry"]').text()).toBe('90s to answer')
    expect(card.find('[data-testid="human-input-parked"]').text()).toContain('waiting for your answer')
    card.unmount()
    const later = mount(HumanInputCard, {
      props: { question: question({ expiresIn: 0, parked: true, expiresAt: Date.now() + 3 * 3600_000 }) },
    })
    expect(later.find('[data-testid="human-input-expiry"]').text()).toBe('3h to answer')
    later.unmount()
  })

  it('labels the card and its answer box with the question and announces an error', async () => {
    const card = mount(HumanInputCard, { props: { question: question({ error: 'Human input answer refused' }) } })
    const promptId = card.find('[data-testid="human-input-prompt"]').attributes('id')
    expect(promptId).toBe('human-input-prompt-hin_7f3a9c21d0e4b5a6')
    expect(card.find('[data-testid="human-input-card"]').attributes('role')).toBe('group')
    expect(card.find('[data-testid="human-input-card"]').attributes('aria-labelledby')).toBe(promptId)
    const text = card.find('[data-testid="human-input-text"]')
    expect(text.attributes('aria-labelledby')).toBe(promptId)
    const error = card.find('[data-testid="human-input-error"]')
    expect(error.attributes('role')).toBe('alert')
    expect(text.attributes('aria-describedby')).toBe(error.attributes('id'))
  })
})
