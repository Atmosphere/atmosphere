<script setup lang="ts">
import { ref, computed, watch, onMounted, onUnmounted } from 'vue'
import type { PendingHumanInput } from '../composables/useAtmosphereChat'

const props = defineProps<{
  question: PendingHumanInput
}>()

const emit = defineEmits<{
  (e: 'answer', requestId: string, text: string): void
  (e: 'decline', requestId: string, reason: string): void
}>()

// Cards are keyed by request id. A refused answer brings its card back with
// what was sent, to correct.
const text = ref(props.question.lastAnswer ?? '')
const reason = ref('')
// What the last answer was refused for; cleared once the person edits it.
const serverError = ref(props.question.error ?? '')
watch(() => props.question.error, (error) => { serverError.value = error ?? '' })
watch(text, () => { serverError.value = '' })
// A JSON answer is checked as it is typed; a string answer, or one whose
// schema names no type, is sent as typed when it is not JSON.
const expectsJson = computed(() => props.question.answerType !== '' && props.question.answerType !== 'string')
const parseError = computed(() => {
  if (!expectsJson.value || !text.value.trim()) return ''
  try {
    JSON.parse(text.value)
    return ''
  } catch (e) {
    return `Not valid JSON: ${(e as Error).message}`
  }
})
const shownError = computed(() => props.question.unanswerable || parseError.value || serverError.value || '')
const contextEntries = computed(() => Object.entries(props.question.context))
const schemaText = computed(() => props.question.jsonSchema && props.question.answerType !== 'string'
  ? JSON.stringify(props.question.jsonSchema, null, 2) : '')
const placeholder = computed(() => props.question.answerType === 'string'
  ? 'Your answer'
  : expectsJson.value ? 'Your answer, as JSON' : 'Your answer (JSON, or plain text)')

// The time left to answer, counted down from when the question arrived.
const now = ref(Date.now())
let ticker: ReturnType<typeof setInterval> | undefined
onMounted(() => {
  ticker = setInterval(() => { now.value = Date.now() }, 1000)
})
onUnmounted(() => {
  if (ticker) clearInterval(ticker)
})
// A parked question's deadline comes from its park frame: a card replayed
// after a reload carries the expiresIn it was first asked with.
const deadline = computed(() => props.question.expiresAt !== undefined
  ? props.question.expiresAt
  : props.question.expiresIn > 0 ? props.question.requestedAt + props.question.expiresIn * 1000 : null)
const secondsLeft = computed(() => deadline.value !== null
  ? Math.max(0, Math.ceil((deadline.value - now.value) / 1000))
  : -1)
// A long wait reads better in minutes, hours or days than in seconds.
const timeLeft = computed(() => {
  const s = secondsLeft.value
  if (s < 120) return `${s}s`
  if (s < 7200) return `${Math.floor(s / 60)}m`
  if (s < 172800) return `${Math.floor(s / 3600)}h`
  return `${Math.floor(s / 86400)}d`
})

const promptId = computed(() => `human-input-prompt-${props.question.requestId}`)
const errorId = computed(() => `human-input-error-${props.question.requestId}`)

</script>

<template>
  <div class="human-input-card" data-testid="human-input-card" :data-request-id="question.requestId"
       role="group" :aria-labelledby="promptId">
    <div class="human-input-header">
      <span class="human-input-label">Question for you</span>
      <span v-if="secondsLeft > 0" class="human-input-expiry" data-testid="human-input-expiry">{{ timeLeft }} to answer</span>
      <span v-else-if="secondsLeft === 0" class="human-input-expiry" data-testid="human-input-expiry">Time is up</span>
    </div>
    <p :id="promptId" class="human-input-prompt" data-testid="human-input-prompt">{{ question.prompt }}</p>
    <p v-if="question.parked" class="human-input-parked" data-testid="human-input-parked">
      The run is waiting for your answer. You can keep chatting; it goes on once you answer.
    </p>
    <div v-if="contextEntries.length" class="human-input-context">
      <div v-for="[key, val] in contextEntries" :key="key" class="human-input-context-entry">
        <span class="ctx-key">{{ key }}:</span>
        <span class="ctx-val">{{ typeof val === 'string' ? val : JSON.stringify(val) }}</span>
      </div>
    </div>
    <details v-if="schemaText" class="human-input-schema">
      <summary>Expected answer</summary>
      <pre>{{ schemaText }}</pre>
    </details>
    <textarea
      v-model="text"
      class="human-input-text"
      name="human-input-answer"
      :aria-labelledby="promptId"
      :aria-invalid="shownError ? 'true' : 'false'"
      :aria-describedby="shownError ? errorId : undefined"
      data-testid="human-input-text"
      rows="3"
      :placeholder="placeholder"
      :disabled="!!question.unanswerable"
    ></textarea>
    <div v-if="shownError" :id="errorId" class="human-input-error" data-testid="human-input-error"
         role="alert" aria-live="assertive">{{ shownError }}</div>
    <input
      v-model="reason"
      class="human-input-reason"
      name="human-input-decline-reason"
      aria-label="Reason for declining"
      data-testid="human-input-reason"
      placeholder="Reason, if you decline (optional)"
      :disabled="!!question.unanswerable"
    />
    <div class="human-input-actions">
      <button
        class="human-input-btn human-input-btn--answer"
        data-testid="human-input-answer"
        :disabled="!!question.unanswerable || !text.trim() || !!parseError"
        @click="emit('answer', question.requestId, text)"
      >Answer</button>
      <button
        class="human-input-btn human-input-btn--decline"
        data-testid="human-input-decline"
        :disabled="!!question.unanswerable"
        @click="emit('decline', question.requestId, reason)"
      >Decline</button>
    </div>
  </div>
</template>

<style scoped>
.human-input-card {
  background: var(--bg-surface);
  border: 1px solid var(--border-color);
  border-left: 3px solid #f59e0b;
  border-radius: 4px 10px 10px 4px;
  padding: 0.75rem 1rem;
  margin-bottom: 0.5rem;
}

.human-input-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 0.375rem;
}

.human-input-label {
  font-size: 0.8125rem;
  font-weight: 600;
  color: var(--text-primary);
}

.human-input-expiry {
  font-size: 0.6875rem;
  color: #f59e0b;
  font-weight: 500;
}

.human-input-prompt {
  margin: 0 0 0.5rem 0;
  font-size: 0.8125rem;
  color: var(--text-primary);
  line-height: 1.4;
  white-space: pre-wrap;
}

.human-input-parked {
  margin: 0 0 0.5rem 0;
  font-size: 0.75rem;
  color: var(--text-secondary);
  line-height: 1.4;
}

.human-input-context {
  font-size: 0.75rem;
  color: var(--text-secondary);
  margin-bottom: 0.5rem;
}

.ctx-key {
  font-weight: 600;
  margin-right: 0.25rem;
}

.human-input-schema {
  font-size: 0.75rem;
  color: var(--text-secondary);
  margin-bottom: 0.5rem;
}

.human-input-schema pre {
  margin: 0.25rem 0 0 0;
  white-space: pre-wrap;
  word-break: break-word;
}

.human-input-text,
.human-input-reason {
  width: 100%;
  box-sizing: border-box;
  font: inherit;
  font-size: 0.8125rem;
  background: var(--bg-tertiary);
  color: var(--text-primary);
  border: 1px solid var(--border-color);
  border-radius: 6px;
  padding: 0.375rem 0.5rem;
  margin-bottom: 0.375rem;
}

.human-input-error {
  font-size: 0.75rem;
  color: #ef4444;
  line-height: 1.4;
  margin-bottom: 0.375rem;
  white-space: pre-wrap;
  word-break: break-word;
}

.human-input-actions {
  display: flex;
  gap: 0.5rem;
}

.human-input-btn {
  font-size: 0.75rem;
  font-weight: 600;
  padding: 0.3rem 0.75rem;
  border-radius: 6px;
  border: 1px solid var(--border-color);
  cursor: pointer;
}

.human-input-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.human-input-btn--answer {
  background: #10b981;
  border-color: #10b981;
  color: #fff;
}

.human-input-btn--decline {
  background: transparent;
  color: var(--text-primary);
}
</style>
