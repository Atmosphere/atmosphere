<script setup lang="ts">
import { ref, computed, nextTick, watch } from 'vue'
import { useAtmosphereChat } from '../composables/useAtmosphereChat'
import { formatCost } from '../lib/routingMetadata'
import { agentColor, type FleetInfo } from '../lib/fleet'
import type { ConsoleTransportName } from '../transports'
import ChatMessage from './ChatMessage.vue'
import ChatInput from './ChatInput.vue'
import ConnectionStatus from './ConnectionStatus.vue'
import ToolCard from './ToolCard.vue'
import HumanInputCard from './HumanInputCard.vue'

const props = defineProps<{
  endpoint?: string
  // 'ai' (default) for @AiEndpoint / @Agent / @Coordinator endpoints, 'broadcast'
  // for @ManagedService chats. Server picks this in /api/console/info via
  // AtmosphereConsoleInfoEndpoint#detectMode by inspecting the registered
  // handler class — keeps frontend copy honest for samples like
  // spring-boot-mcp-server / spring-boot-otel-chat where there is no AI
  // assistant on the other side, just other connected peers.
  mode?: 'ai' | 'broadcast'
  // Wire transport reported by /api/console/info (atmosphere default;
  // grpc / a2a / ag-ui for samples exposing a foreign protocol). Selects
  // the ChatTransport adapter behind the same rendering pipeline.
  transport?: ConsoleTransportName
  // Live HTTP/3 sidecar coordinates from /api/console/info — the Atmosphere
  // transport connects WT-first with WS fallback when present.
  webTransport?: { port: number; certificateHash?: string }
  // Runtime-truth coordinator fleet roster (/api/admin/coordinators/{n}/fleet)
  // — renders the multi-agent welcome cards + the live activity strip.
  fleet?: FleetInfo
  // Room Protocol room to join (atmosphere.console-room) — presence chip +
  // history-synced broadcasts over the RoomProtocolInterceptor dialect.
  room?: string
}>()

const { messages, toolCalls, isConnected, isStreaming, connectionState, connectionStatus, send, clearMessages, respondToApproval, humanInputs, answerHumanInput, declineHumanInput, waitingForAnswer, stats, routing, governanceFeedback, agentSteps, presenceCount, offlineSize, canQueueOffline } = useAtmosphereChat(props.endpoint, props.mode, props.transport, props.webTransport, props.room)
const messagesContainer = ref<HTMLElement | null>(null)

// "Agent Collaboration" only when agents of a fleet report steps this turn
// (agent-step events, reset on every send). A single agent calling a tool is
// a tool call: the 2026-10-16 sweep saw one get_weather call on the AG-UI
// sample headed "Agent Collaboration" with no other agent involved.
const toolSectionLabel = computed(() =>
  Object.keys(agentSteps.value).length > 0 ? 'Agent Collaboration' : 'Tool Calls')

/**
 * Index of the newest user message — the only turn the tool cards belong to.
 *
 * `toolCalls` is per-turn state, reset on every send, so it never describes an
 * earlier turn. Keying the section off "any user message followed by an
 * assistant one" therefore rendered the *current* turn's cards into every
 * earlier slot too: ask a question, then ask a second one that calls a tool,
 * and the first turn retroactively grew tool cards it never made. A single-turn
 * conversation hid it, which is why it survived — every headline assertion in
 * the sample sweep drove exactly one turn.
 */
const lastUserIndex = computed(() => {
  for (let i = messages.value.length - 1; i >= 0; i--) {
    if (messages.value[i].role === 'user') return i
  }
  return -1
})

function scrollToBottom() {
  nextTick(() => {
    if (messagesContainer.value) {
      messagesContainer.value.scrollTop = messagesContainer.value.scrollHeight
    }
  })
}

watch([messages, toolCalls], () => {
  scrollToBottom()
}, { deep: true })

function handleSend(text: string) {
  send(text)
  scrollToBottom()
}
</script>

<template>
  <div class="chat-container" data-testid="chat-layout">
    <div class="chat-toolbar">
      <ConnectionStatus :state="connectionState" :status="connectionStatus" />
      <!-- Live room headcount from presence frames -->
      <span v-if="presenceCount > 0" class="presence-chip" data-testid="presence-count">
        {{ presenceCount }} online
      </span>
      <!-- Sends buffered while disconnected; drains automatically on reconnect -->
      <span v-if="offlineSize > 0" class="offline-chip" data-testid="offline-queue-size">
        {{ offlineSize }} queued
      </span>
      <!-- Cost/latency routing readout from the server's metadata events -->
      <div v-if="routing.model || routing.cost !== undefined || routing.latency !== undefined"
           class="routing-chips" data-testid="routing-chips">
        <span v-if="routing.model" class="routing-chip">{{ routing.model }}</span>
        <span v-if="routing.cost !== undefined" class="routing-chip">{{ formatCost(routing.cost) }}</span>
        <span v-if="routing.latency !== undefined" class="routing-chip">{{ routing.latency }}ms</span>
      </div>
      <button class="clear-btn" @click="clearMessages" title="Clear messages">
        Clear
      </button>
    </div>
    <div ref="messagesContainer" class="messages-area" data-testid="message-list">
      <div v-if="messages.length === 0" class="empty-state">
        <div class="empty-icon">
          <svg width="48" height="48" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5">
            <path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/>
          </svg>
        </div>
        <p class="empty-title">{{ mode === 'broadcast' ? 'Start a broadcast' : 'Start a conversation' }}</p>
        <!-- Coordinator fleet roster — runtime truth from the admin API -->
        <div v-if="fleet" class="fleet-roster" data-testid="fleet-roster">
          <div class="fleet-roster-title">{{ fleet.name }} · {{ fleet.agents.length }} agents</div>
          <div class="fleet-cards">
            <div v-for="agent in fleet.agents" :key="agent.name" class="fleet-card"
                 :style="{ borderLeftColor: agentColor(agent.name) }" data-testid="fleet-agent">
              <span class="fleet-agent-name" :style="{ color: agentColor(agent.name) }">{{ agent.name }}</span>
              <span class="fleet-agent-meta">
                {{ agent.isLocal === false ? 'remote' : 'local' }}
                <span v-if="agent.isAvailable === false" class="fleet-agent-down">· unavailable</span>
              </span>
            </div>
          </div>
        </div>
        <p class="empty-subtitle">
          <!--
            The broadcast copy intentionally avoids the substring "connected"
            because cli-runtime.spec.ts asserts on the Connection status badge
            via getByText('Connected') in strict mode (case-insensitive
            partial match) — duplicating the substring here would resolve to
            two elements and break the spec.
          -->
          {{ mode === 'broadcast'
            ? 'Type a message below — every subscriber on this endpoint will receive it.'
            : 'Type a message below to begin chatting with the AI assistant.' }}
        </p>
      </div>
      <template v-for="(msg, idx) in messages" :key="msg.id">
        <ChatMessage :message="msg" />
        <!-- Governance guidance the server injected into this turn's system prompt
             (ai.governance.feedback.* frames from GovernanceFeedbackInterceptor).
             Per-turn state like toolCalls, so it renders under the latest turn only. -->
        <div v-if="idx === lastUserIndex && governanceFeedback" class="governance-feedback"
             data-testid="governance-feedback" :data-injected="governanceFeedback.injected">
          <div class="governance-feedback-label">
            Governance guidance applied ({{ governanceFeedback.injected || governanceFeedback.lines.length }})
          </div>
          <ul class="governance-feedback-lines">
            <li v-for="(line, i) in governanceFeedback.lines" :key="i"
                data-testid="governance-feedback-line">{{ line }}</li>
          </ul>
        </div>
        <!-- Show tool cards after user message, before assistant response -->
        <div v-if="idx === lastUserIndex && toolCalls.length > 0" class="tool-section" data-testid="tool-activity">
          <div class="tool-section-label">{{ toolSectionLabel }}</div>
          <ToolCard
            v-for="tc in toolCalls"
            :key="tc.id"
            :tool="tc"
            @approve="respondToApproval($event, true)"
            @deny="respondToApproval($event, false)"
          />
        </div>
      </template>
      <!-- Questions the server waits for a person to answer (human-input-required):
           a card each, gone once answered, declined or ended with its turn. -->
      <div v-if="humanInputs.length > 0" class="tool-section" data-testid="human-input-section">
        <HumanInputCard
          v-for="q in humanInputs"
          :key="q.requestId"
          :question="q"
          @answer="(id, text) => answerHumanInput(id, text)"
          @decline="(id, why) => declineHumanInput(id, why)"
        />
      </div>
      <!-- Live per-agent activity from agent-step events during coordinations -->
      <div v-if="Object.keys(agentSteps).length > 0" class="agent-activity-strip" data-testid="agent-activity">
        <span v-for="(step, agent) in agentSteps" :key="agent" class="agent-activity"
              :style="{ borderColor: agentColor(String(agent)) }">
          <span class="agent-activity-name" :style="{ color: agentColor(String(agent)) }">{{ agent }}</span>
          <span class="agent-activity-step">{{ step }}</span>
        </span>
      </div>
      <div v-if="isStreaming" class="streaming-indicator">
        <span class="dot"></span><span class="dot"></span><span class="dot"></span>
      </div>
      <!-- A run parked on a question: not streaming, waiting for the answer on its card. -->
      <div v-else-if="waitingForAnswer" class="waiting-for-answer" data-testid="waiting-for-answer" role="status">
        Waiting for your answer
      </div>
      <div v-if="stats && !isStreaming" class="session-stats" data-testid="session-stats">
        <span>{{ stats.totalStreamingTexts }} chunks</span>
        <span class="sep">&middot;</span>
        <span>{{ stats.elapsedMs }}ms</span>
        <span class="sep">&middot;</span>
        <span>{{ stats.streamingTextsPerSecond.toFixed(1) }} chunks/s</span>
        <template v-if="routing.model">
          <span class="sep">&middot;</span>
          <span>{{ routing.model }}</span>
        </template>
        <template v-if="routing.cost !== undefined">
          <span class="sep">&middot;</span>
          <span>{{ formatCost(routing.cost) }}</span>
        </template>
      </div>
    </div>
    <!-- Offline-capable transports keep the input live while disconnected:
         sends enqueue with a "(queued)" suffix and drain on reconnect. -->
    <ChatInput :disabled="!isConnected && !canQueueOffline" :is-streaming="isStreaming" @send="handleSend" />
  </div>
</template>

<style scoped>
.chat-container {
  display: flex;
  flex-direction: column;
  height: 100%;
}

.chat-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0.5rem 1.5rem;
  border-bottom: 1px solid var(--border-color);
  background: var(--bg-surface);
}

.presence-chip {
  font-size: 0.6875rem;
  font-weight: 600;
  color: #10b981;
  background: rgba(16, 185, 129, 0.12);
  padding: 0.125rem 0.5rem;
  border-radius: 9999px;
  margin-left: 0.5rem;
}

.offline-chip {
  font-size: 0.6875rem;
  font-weight: 600;
  color: #f59e0b;
  background: rgba(245, 158, 11, 0.12);
  padding: 0.125rem 0.5rem;
  border-radius: 9999px;
  margin-left: 0.5rem;
}

.routing-chips {
  display: flex;
  gap: 0.375rem;
  margin-left: auto;
  margin-right: 0.75rem;
}

.routing-chip {
  font-size: 0.6875rem;
  font-weight: 500;
  color: var(--text-secondary);
  background: var(--bg-hover);
  padding: 0.125rem 0.5rem;
  border-radius: 9999px;
  font-family: 'SF Mono', 'Fira Code', monospace;
}

.clear-btn {
  font-size: 0.8125rem;
  color: var(--text-secondary);
  background: none;
  border: 1px solid var(--border-color);
  padding: 0.25rem 0.75rem;
  border-radius: 6px;
  cursor: pointer;
  transition: all 0.15s;
}

.clear-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.messages-area {
  flex: 1;
  overflow-y: auto;
  padding: 1.5rem;
  scroll-behavior: smooth;
}

.empty-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  height: 100%;
  color: var(--text-tertiary);
  text-align: center;
  padding: 2rem;
}

.empty-icon {
  margin-bottom: 1rem;
  opacity: 0.4;
}

.empty-title {
  font-size: 1.125rem;
  font-weight: 500;
  color: var(--text-secondary);
  margin: 0 0 0.5rem 0;
}

.empty-subtitle {
  font-size: 0.875rem;
  margin: 0;
  max-width: 320px;
  line-height: 1.5;
}

.tool-section {
  margin: 0.5rem 0 1rem 2.75rem;
  max-width: 42rem;
}

.tool-section-label {
  font-size: 0.6875rem;
  font-weight: 600;
  color: var(--text-tertiary);
  text-transform: uppercase;
  letter-spacing: 0.08em;
  margin-bottom: 0.5rem;
}

.governance-feedback {
  margin: 0.5rem 0 1rem 2.75rem;
  max-width: 42rem;
  border-left: 3px solid #8b5cf6;
  background: rgba(139, 92, 246, 0.08);
  border-radius: 4px 8px 8px 4px;
  padding: 0.5rem 0.75rem;
}

.governance-feedback-label {
  font-size: 0.6875rem;
  font-weight: 600;
  color: var(--text-tertiary);
  text-transform: uppercase;
  letter-spacing: 0.08em;
  margin-bottom: 0.25rem;
}

.governance-feedback-lines {
  margin: 0;
  padding-left: 1rem;
  font-size: 0.8125rem;
  color: var(--text-secondary);
  line-height: 1.45;
}

.streaming-indicator {
  display: flex;
  gap: 4px;
  padding: 0.5rem 1rem;
}

.waiting-for-answer {
  padding: 0.5rem 1rem;
  font-size: 0.75rem;
  color: #f59e0b;
}

.fleet-roster {
  margin-top: 1.25rem;
  width: 100%;
  max-width: 480px;
}

.fleet-roster-title {
  font-size: 0.6875rem;
  font-weight: 600;
  color: var(--text-tertiary);
  text-transform: uppercase;
  letter-spacing: 0.08em;
  margin-bottom: 0.5rem;
  text-align: center;
}

.fleet-cards {
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: 0.5rem;
}

.fleet-card {
  display: flex;
  flex-direction: column;
  gap: 0.125rem;
  background: var(--bg-surface);
  border: 1px solid var(--border-color);
  border-left-width: 3px;
  border-radius: 4px 10px 10px 4px;
  padding: 0.5rem 0.75rem;
  text-align: left;
}

.fleet-agent-name {
  font-size: 0.8125rem;
  font-weight: 600;
}

.fleet-agent-meta {
  font-size: 0.6875rem;
  color: var(--text-tertiary);
}

.fleet-agent-down {
  color: #ef4444;
}

.agent-activity-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 0.375rem;
  padding: 0.25rem 1rem 0.5rem 2.75rem;
}

.agent-activity {
  display: inline-flex;
  align-items: center;
  gap: 0.375rem;
  font-size: 0.6875rem;
  border: 1px solid;
  border-radius: 9999px;
  padding: 0.125rem 0.625rem;
  background: var(--bg-surface);
}

.agent-activity-name {
  font-weight: 600;
}

.agent-activity-step {
  color: var(--text-secondary);
}

.session-stats {
  display: flex;
  gap: 0.4rem;
  padding: 0.375rem 1rem 0.5rem 2.75rem;
  font-size: 0.6875rem;
  color: var(--text-tertiary);
  font-family: 'SF Mono', 'Fira Code', monospace;
  letter-spacing: 0.02em;
}

.session-stats .sep {
  opacity: 0.5;
}

.dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--text-tertiary);
  animation: bounce 1.4s infinite both;
}

.dot:nth-child(2) { animation-delay: 0.16s; }
.dot:nth-child(3) { animation-delay: 0.32s; }

@keyframes bounce {
  0%, 80%, 100% { transform: scale(0); }
  40% { transform: scale(1); }
}
</style>
