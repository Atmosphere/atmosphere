import { ref, computed, watch, onMounted, onUnmounted, type Ref } from 'vue'
import { ConnectionStatus, roomMemberId } from 'atmosphere.js'
import { useOfflineQueue } from 'atmosphere.js/vue'
import { recordPlanUpdate, resetLivePlan } from '../lib/workspaceStore'
import { mergeRoutingMetadata, normalizeMetadataFrame, type RoutingMetadata } from '../lib/routingMetadata'
import { mergeGovernanceFeedback, type GovernanceFeedback } from '../lib/governanceFeedback'
import { createChatTransport } from '../transports'
import type { ChatTransport, ConsoleTransportName } from '../transports'
import type { ConnectionStatusSnapshot } from 'atmosphere.js'

export interface ChatMessage {
  id: string
  role: 'user' | 'assistant'
  content: string
  timestamp: number
  /** Who sent a user message this tab did not: another member of the room. */
  author?: string
  /** A message a person typed shown on the reply side (a broadcast room's): no math rendering. */
  typed?: boolean
}

export interface PendingApproval {
  approvalId: string
  message: string
  expiresIn: number
  requestedAt: number
}

export interface ToolCall {
  id: string
  name: string
  args: Record<string, unknown>
  result?: string
  done: boolean
  approval?: PendingApproval
  /**
   * How the tool ended other than with a result: its approval was not given in
   * time or was refused (it never ran), it failed (`error` says why), or its
   * turn ended with no result or error reported for it.
   */
  outcome?: 'timed-out' | 'denied' | 'failed' | 'ended'
  /** The error a failed tool reported. */
  error?: string
  /** The session whose frames opened the card: its terminal frame ends it. */
  sessionId?: string
}

/**
 * The outcome a tool result reports for a tool that never ran because of its
 * approval: the framework's own `{"status":"timeout"|"cancelled","message":…}`
 * result, nothing else.
 */
export function approvalOutcome(result: unknown): ToolCall['outcome'] {
  let parsed: unknown = result
  if (typeof result === 'string') {
    if (!result.startsWith('{')) return undefined
    try {
      parsed = JSON.parse(result)
    } catch {
      return undefined
    }
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return undefined
  const keys = Object.keys(parsed)
  if (keys.length !== 2 || !keys.includes('status') || !keys.includes('message')) return undefined
  const status = (parsed as { status?: unknown }).status
  return status === 'timeout' ? 'timed-out' : status === 'cancelled' ? 'denied' : undefined
}

/**
 * A question the server asks a person and waits for (`human-input-required`):
 * a `@Prompt` body asked it through `HumanDesk`, or the model asked it with the
 * built-in `ask_human` tool.
 */
export interface PendingHumanInput {
  requestId: string
  questionKey: string
  prompt: string
  /** The answer's JSON schema, parsed; `null` when the server sent none. */
  jsonSchema: Record<string, unknown> | null
  /** The schema's `type` (`string`, `object`, ...); '' when it names none. A `string` answer is sent as typed. */
  answerType: string
  context: Record<string, unknown>
  expiresIn: number
  requestedAt: number
  /** The session that asked: its terminal frame ends the question. */
  sessionId?: string
  /** Why the last answer was not sent or was refused by the server; the question still waits. */
  error?: string
  /** The answer last sent, shown again when the server refuses it. */
  lastAnswer?: string
  /** Why this page cannot answer the question (its transport carries no control frame); its card is read-only. */
  unanswerable?: string
  /** Whether the run that asked parked on the question (`ai.run.parked`): nothing waits on it, it can be answered any time before it expires. */
  parked?: boolean
  /** When the question expires (epoch ms), from the park frame: it outranks `requestedAt + expiresIn`, which a replayed card restarts. */
  expiresAt?: number
}

/** A question id the server mints. */
const HUMAN_INPUT_ID = /^hin_[A-Za-z0-9]+$/

/** The question a `human-input-required` frame's data carries, or `null` when it has no usable id. */
export function parseHumanInput(data: unknown, sessionId?: string): PendingHumanInput | null {
  if (!data || typeof data !== 'object') return null
  const d = data as Record<string, unknown>
  if (typeof d.requestId !== 'string' || !HUMAN_INPUT_ID.test(d.requestId)) return null
  let schema: unknown = d.jsonSchema
  if (typeof schema === 'string') {
    try {
      schema = JSON.parse(schema)
    } catch {
      schema = null
    }
  }
  const jsonSchema = schema && typeof schema === 'object' && !Array.isArray(schema)
    ? schema as Record<string, unknown> : null
  return {
    requestId: d.requestId,
    questionKey: typeof d.questionKey === 'string' ? d.questionKey : '',
    prompt: typeof d.prompt === 'string' ? d.prompt : '',
    jsonSchema,
    answerType: typeof jsonSchema?.type === 'string' ? jsonSchema.type : '',
    context: d.context && typeof d.context === 'object' && !Array.isArray(d.context)
      ? d.context as Record<string, unknown> : {},
    expiresIn: typeof d.expiresIn === 'number' ? d.expiresIn : 0,
    requestedAt: Date.now(),
    ...(sessionId ? { sessionId } : {}),
  }
}

export interface SessionStats {
  totalStreamingTexts: number
  elapsedMs: number
  streamingTextsPerSecond: number
}

export function useAtmosphereChat(endpoint: string = '/atmosphere/ai-chat',
                                  mode?: 'ai' | 'broadcast',
                                  transportName: ConsoleTransportName = 'atmosphere',
                                  webTransport?: { port: number; certificateHash?: string },
                                  room?: string) {
  const messages = ref<ChatMessage[]>([])
  const toolCalls = ref<ToolCall[]>([])
  // Questions the server waits for a person to answer, shown as cards until
  // answered, declined or ended with the turn that asked.
  const humanInputs = ref<PendingHumanInput[]>([])
  // Answered cards, kept so a refusal of the answer (the server's own error
  // frame) brings the card back with the reason. Bounded.
  const sentHumanInputs = new Map<string, PendingHumanInput>()
  // The question a run of this page is parked on (its `ai.run.parked` frame):
  // the run's turn is not streaming, the input is free, and the run waits for
  // the answer. Null once the run streams on, ends, or the question ended.
  const waitingForAnswer = ref<{ requestId: string; expiresAt: number | null } | null>(null)
  // This page's name in a broadcast room: the author of what it sends (and its
  // Room Protocol member id). A broadcast endpoint writes a message to every
  // subscriber, the sender included; the page already shows what it sent as
  // its own bubble, so its echo, known by this name, is not shown again.
  const selfName = `console-${Math.random().toString(16).slice(2, 6)}`
  const isConnected = ref(false)
  const isStreaming = ref(false)
  const connectionState = ref<string>('disconnected')
  const stats = ref<SessionStats | null>(null)
  // Cost/latency routing readout from the server's metadata events —
  // rendered as header chips + in the per-turn stats footer.
  const routing = ref<RoutingMetadata>({})
  // Governance guidance the server injected into THIS turn's system prompt
  // (ai.governance.feedback.* metadata frames). Per-turn: reset on send.
  const governanceFeedback = ref<GovernanceFeedback | null>(null)
  // Live per-agent activity from agent-step events (agent → current step) —
  // drives the fleet activity strip during multi-agent coordinations.
  const agentSteps = ref<Record<string, string>>({})
  // Live room headcount. Fed by two wire shapes: presence frames carrying a
  // server-computed count (classroom), or join_ack/presence member deltas
  // (Room Protocol) tracked in a local set.
  const presenceCount = ref(0)
  let presenceMembers = new Set<string>()

  // Offline queue for the Atmosphere transport: sends while disconnected
  // enqueue (the core auto-enqueues on push when state !== 'connected') and
  // drain automatically on reopen. The queue only fills after a first
  // successful connect — the core drains on *reopen*, not first open — so
  // offline input is gated on everConnected (Runtime Truth: never advertise
  // a queue that would never drain).
  const offline = useOfflineQueue<string>({ maxSize: 50 })
  const everConnected = ref(false)
  const canQueueOffline = computed(() =>
    transportName === 'atmosphere' && everConnected.value)
  // Re-wrap in a local computed: the package's ComputedRef type comes from
  // its own vue instance, which vue-tsc won't unwrap in templates here.
  const offlineSize = computed(() => offline.size.value)
  // User bubbles sent while disconnected carry a "(queued)" suffix until the
  // queue drains (size back to 0), then the suffix is stripped.
  const QUEUED_SUFFIX = ' *(queued)*'
  // A prompt the server never took (atmosphere.js gave up resending it): the
  // bubble says so, and the input is free again to send it once more.
  const UNDELIVERED_SUFFIX = ' *(not delivered — send it again)*'
  const SEND_ERROR_NAME = 'AtmosphereSendError'
  let lastSentUserMessageId: string | null = null
  const queuedBubbleIds = new Set<string>()
  watch(offlineSize, (size) => {
    if (size === 0 && queuedBubbleIds.size > 0) {
      messages.value = messages.value.map(m => queuedBubbleIds.has(m.id)
        ? { ...m, content: m.content.replace(QUEUED_SUFFIX, '') }
        : m)
      queuedBubbleIds.clear()
    }
  })

  // Broadcast-mode endpoints (@ManagedService chat rooms) decode a JSON
  // {author, message, time} envelope, not the raw prompt string the AI
  // pipeline accepts. The caller (App.vue → ChatContainer) already resolved
  // the mode from the console info endpoint before mounting, so prefer the
  // prop — a second unawaited fetch here could lose the race with the first
  // send() and push the wrong dialect, permanently locking isStreaming on a
  // broadcast console. The fetch remains only as a fallback for callers that
  // don't pass the mode.
  const broadcastMode = ref(mode === 'broadcast')
  if (mode === undefined) {
    fetch('/api/console/info')
      .then(r => (r.ok ? r.json() : null))
      .then(info => { broadcastMode.value = info?.mode === 'broadcast' })
      .catch(() => { /* AI dialect stays the default */ })
  }

  // Resilience tracker — surfaces fallback, reconnect-attempts and the
  // terminal "lost" state to the operator UI via ConnectionStatusBadge.
  // The pill names the wire honestly: 'websocket' for the Atmosphere
  // transport (long-polling shows via fallback tracking), the foreign
  // protocol name otherwise (ConnectionTransportName is deliberately wide).
  const status = new ConnectionStatus({
    initialTransport: transportName === 'atmosphere' ? 'websocket' : transportName,
  })
  const connectionStatus: Ref<ConnectionStatusSnapshot> = ref(status.snapshot)
  const unsubscribeStatus = status.onChange((s) => { connectionStatus.value = s })

  let transport: ChatTransport | null = null
  let currentAssistantMessage: ChatMessage | null = null
  // Server-assigned id of the last Room Protocol message seen — the reconnect
  // join carries it as the sinceId history cursor so replays deduplicate.
  let lastRoomMessageId = 0
  let toolCallCounter = 0
  let reactivityTimer: ReturnType<typeof setTimeout> | null = null
  let reconnectAttempts = 0
  const MAX_RECONNECT_ON_CLOSE = 10
  // The stats of the turn in flight: its start (0 while none) and its chunks.
  // Each turn counts alone: one this page sent from send(), another member's
  // from its prompt echo, any other reply (a reattached run) from its first
  // chunk. They used to start only in send(), so a turn the page received
  // added to the last one it sent, timed from that send.
  let streamStartedAt = 0
  let streamTokenCount = 0
  function startTurnStats() {
    streamStartedAt = Date.now()
    streamTokenCount = 0
  }
  // Clear-during-stream guard: when the user clears the conversation while a
  // reply is still streaming, the late deltas belong to the cleared
  // conversation and must not resurrect an assistant bubble. Set on clear,
  // reset when the discarded stream terminates or a new send starts.
  let discardInFlightStream = false
  // The session of the stream being discarded, so a room turn that starts
  // meanwhile (another member's prompt) still renders; null while unknown (a
  // Clear before this client's turn delivered a frame).
  let discardSessionId: string | null = null
  let lastStreamSessionId: string | null = null
  // Sessions of other members' room turns, named by their prompt echo: never
  // the turn a Clear discards while that turn's session is still unknown.
  const otherMemberSessions = new Set<string>()

  /**
   * Whether `msg` belongs to the stream a clear discarded. While that stream's
   * session is unknown, the first session that is not another member's turn
   * is taken as it, and only it is discarded from then on.
   */
  function isDiscarded(msg: Record<string, unknown>): boolean {
    if (!discardInFlightStream) return false
    const sessionId = typeof msg.sessionId === 'string' ? msg.sessionId : null
    if (sessionId === null) return true
    if (discardSessionId === null) {
      if (otherMemberSessions.has(sessionId)) return false
      discardSessionId = sessionId
    }
    return sessionId === discardSessionId
  }

  // Room prompts (broadcastReply): rendered once per turn, the turn named by
  // its run id (a live echo's session maps to it through the run-id metadata
  // frame; a replayed echo carries it as its session).
  const RUN_ID_KEY = 'X-Atmosphere-Run-Id'
  const MAX_TRACKED_TURNS = 64
  const runOfSession = new Map<string, string>()
  const renderedPromptTurns = new Set<string>()

  /** The metadata frame telling the client its run parked on a question. */
  const RUN_PARKED_KEY = 'ai.run.parked'
  // The turn whose run parked, from its park frame until the run's terminal
  // frame: once it is woken, the run's frames come under its run id (in the
  // run's numbering), not under the session that asked, and continue the
  // reply bubble the park left (bubbleId) — also after another turn was sent
  // meanwhile, which streams into a bubble of its own. Discarded by a Clear.
  type ParkedTurn = { sessionId: string; runId?: string; requestId: string; bubbleId: string | null; discarded: boolean }
  let parkedTurn: ParkedTurn | null = null
  // The woken run whose reply had no bubble yet: the bubble the frame being
  // handled opens is its.
  let adoptingParked: ParkedTurn | null = null
  function ofParkedTurn(msg: Record<string, unknown>): boolean {
    const sessionId = sessionOf(msg)
    if (!parkedTurn || !sessionId) return false
    return sessionId === parkedTurn.sessionId || sessionId === parkedTurn.runId
      || (parkedTurn.runId !== undefined && runOfSession.get(sessionId) === parkedTurn.runId)
  }
  /** Whether sessions `a` and `b` stream the same run: its asking session and its run id. */
  function sameRun(a: string, b: string): boolean {
    return a === b || runOfSession.get(a) === b || runOfSession.get(b) === a
      || (!!parkedTurn && (a === parkedTurn.sessionId || a === parkedTurn.runId)
        && (b === parkedTurn.sessionId || b === parkedTurn.runId))
  }
  function remember(set: Set<string>, value: string) {
    set.add(value)
    if (set.size > MAX_TRACKED_TURNS) set.delete(set.values().next().value as string)
  }

  // The prompt of this tab's turn in flight, kept in sessionStorage with the
  // turn's session and run id. The server records a prompt with the run for a
  // broadcastReply room only, so a per-client run reattached after a reload
  // replays its reply alone; the Console shows the prompt from here. A
  // replayed prompt frame (a room's) supersedes it, and the turn's terminal
  // frame ends it. A handoff hands the turn to another agent's run: the
  // prompt follows the run the server announces next (the one atmosphere.js
  // reattaches to), and the end of the run that handed off does not end it.
  // The prompt is shown once per turn, whatever run it is kept under.
  const IN_FLIGHT_PROMPT_KEY = 'atmosphere.console.inFlightPrompt'
  /** The server's frame saying it has no run by the id a reconnect carried. */
  const RUN_UNKNOWN_KEY = 'X-Atmosphere-Run-Unknown'
  type InFlightPrompt = { sessionId: string; runId: string; text: string; turn?: string }
  let promptAwaitingRun: string | null = null
  let inFlightPromptShown: string | null = null
  let handedOffInFlight = false
  const turnOf = (prompt: InFlightPrompt) => prompt.turn ?? prompt.runId
  function inFlightPrompt(): InFlightPrompt | null {
    try {
      const p = JSON.parse(sessionStorage.getItem(IN_FLIGHT_PROMPT_KEY) ?? 'null')
      return p && typeof p.sessionId === 'string' && typeof p.runId === 'string'
        && typeof p.text === 'string' ? p : null
    } catch {
      return null
    }
  }
  function keepInFlightPrompt(prompt: InFlightPrompt | null) {
    try {
      if (prompt) sessionStorage.setItem(IN_FLIGHT_PROMPT_KEY, JSON.stringify(prompt))
      else sessionStorage.removeItem(IN_FLIGHT_PROMPT_KEY)
    } catch { /* storage unavailable: a reload shows the reply without its prompt */ }
  }
  function ofInFlightPrompt(msg: Record<string, unknown>, prompt: InFlightPrompt | null): prompt is InFlightPrompt {
    return !!prompt && (msg.sessionId === prompt.sessionId || msg.sessionId === prompt.runId)
  }
  // A prompt sent under a run id this tab minted is kept before its run's
  // session is known: after a reload, the first frame its reattached run
  // writes (outside a room, only this tab's run writes to it) names it.
  function adoptSessionOfInFlightPrompt(msg: Record<string, unknown>, type: string | undefined) {
    if (room || typeof msg.sessionId !== 'string' || type === 'metadata' || type === 'prompt' || !type) return
    // Another member's turn (a broadcastReply room) opens with its prompt echo.
    if (otherMemberSessions.has(msg.sessionId)) return
    const prompt = inFlightPrompt()
    if (!prompt) return
    if (handedOffInFlight && msg.sessionId !== prompt.sessionId && msg.sessionId !== prompt.runId) {
      // The turn was handed off and a reattach follows it to the target's run,
      // which the server names to no client that did not mint its id: its
      // first frame names its session, under which the turn ends.
      keepInFlightPrompt({ ...prompt, sessionId: msg.sessionId, turn: turnOf(prompt) })
      handedOffInFlight = false
      return
    }
    if (prompt.sessionId !== '' && prompt.sessionId !== prompt.runId) return
    if (msg.sessionId === prompt.runId) return
    keepInFlightPrompt({ ...prompt, sessionId: msg.sessionId })
  }

  /**
   * The server has no run by the id of the prompt kept for a reload, and this
   * tab is not sending that prompt again (it was acknowledged, its run then
   * expired): the prompt shown for it is withdrawn.
   */
  function forgetPromptTheServerLost(msg: Record<string, unknown>) {
    const prompt = inFlightPrompt()
    if (!prompt || msg.value !== prompt.runId || transport?.pendingRunId === prompt.runId) return
    keepInFlightPrompt(null)
    if (restoredBubbleId !== null) {
      const id = restoredBubbleId
      messages.value = messages.value.filter(m => m.id !== id)
      restoredBubbleId = null
    }
  }

  /** The bubble shown on mount for the prompt kept across a reload, until its turn ends. */
  let restoredBubbleId: string | null = null

  /**
   * On mount: the prompt this tab sent before it was reloaded, shown at once —
   * before the server answered, which may not have the prompt yet (it was sent
   * under a run id this tab minted, and the transport sends it again).
   */
  function restoreInFlightPromptOnMount() {
    const prompt = inFlightPrompt()
    if (!prompt || inFlightPromptShown === turnOf(prompt)) return
    inFlightPromptShown = turnOf(prompt)
    restoredBubbleId = crypto.randomUUID()
    messages.value = [...messages.value, { id: restoredBubbleId, role: 'user', content: prompt.text, timestamp: Date.now() }]
  }

  /** Before the first replayed text of the turn this tab sent before a reload: its prompt. */
  function restoreInFlightPrompt(msg: Record<string, unknown>) {
    // Only the first text of a bubble can open a turn: no storage read per chunk.
    if (currentAssistantMessage) return
    const prompt = inFlightPrompt()
    if (!ofInFlightPrompt(msg, prompt) || inFlightPromptShown === turnOf(prompt)) return
    inFlightPromptShown = turnOf(prompt)
    messages.value = [...messages.value, { id: crypto.randomUUID(), role: 'user', content: prompt.text, timestamp: Date.now() }]
  }

  // This tab's room member ids (roomMemberId of each tracking id it had), kept
  // in sessionStorage so a prompt it sent before a reload, replayed with its
  // run, renders as its own bubble rather than another member's. A duplicated
  // tab starts with a copy of the original's sessionStorage (these ids and the
  // run id atmosphere.js keeps there), so it takes the original's prompts as its own.
  const OWN_MEMBER_IDS_KEY = 'atmosphere.console.roomMemberIds'
  const MAX_OWN_MEMBER_IDS = 8
  function ownMemberIds(): string[] {
    try {
      const raw = sessionStorage.getItem(OWN_MEMBER_IDS_KEY)
      const ids = raw ? JSON.parse(raw) : []
      return Array.isArray(ids) ? ids.filter((id): id is string => typeof id === 'string') : []
    } catch {
      return []
    }
  }
  /** Record this connection's member id; returns it ('' while unknown). */
  function rememberOwnMemberId(): string {
    const id = roomMemberId(transport?.uuid)
    if (!id) return ''
    const ids = ownMemberIds()
    if (!ids.includes(id)) {
      try {
        sessionStorage.setItem(OWN_MEMBER_IDS_KEY, JSON.stringify([...ids, id].slice(-MAX_OWN_MEMBER_IDS)))
      } catch { /* storage unavailable: own prompts after a reload show as a member's */ }
    }
    return id
  }

  /**
   * Turn whatever shape the server emits for an error into a compact
   * {message, status?, retryDelay?} card. Handles:
   *  - plain string (legacy)
   *  - {message: "..."} (LC4j / Spring AI / Built-in)
   *  - stringified JSON arrays from the OpenAI-compat layer, e.g.
   *    `[{"error":{"code":429,"message":"quota...","status":"RESOURCE_EXHAUSTED",
   *       "details":[{"@type":".../RetryInfo","retryDelay":"5s"}, ...]}}]`
   *    (this is the Gemini 429 case — the whole envelope used to render raw).
   */
  function extractErrorShape(raw: unknown): {
    message: string
    status?: string
    retryDelay?: string
  } {
    // Unwrap one or two levels of JSON-in-string — the pipeline sometimes
    // double-stringifies the upstream error.
    let data: unknown = raw
    for (let i = 0; i < 2 && typeof data === 'string'; i++) {
      const trimmed = data.trim()
      if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
        try { data = JSON.parse(trimmed) } catch { break }
      } else {
        break
      }
    }

    // Flatten single-element arrays
    if (Array.isArray(data) && data.length === 1) {
      data = data[0]
    }

    // Plain string after unwrap
    if (typeof data === 'string') {
      return { message: data }
    }
    if (data == null || typeof data !== 'object') {
      return { message: 'Unknown error' }
    }

    // {error: {message, status, details: [...]}}
    const obj = data as Record<string, unknown>
    const errNode = (obj.error ?? obj) as Record<string, unknown>
    const message = (errNode.message as string)
      ?? (obj.message as string)
      ?? 'Unknown error'
    const status = errNode.status as string | undefined

    // Walk details for google.rpc.RetryInfo
    let retryDelay: string | undefined
    const details = errNode.details as unknown
    if (Array.isArray(details)) {
      for (const d of details) {
        if (d && typeof d === 'object') {
          const dr = d as Record<string, unknown>
          if (typeof dr.retryDelay === 'string') {
            retryDelay = dr.retryDelay as string
            break
          }
        }
      }
    }

    return { message, status, retryDelay }
  }

  /**
   * The line a cancelled run ends with. `data` is the cancelled frame's reason
   * code; a protocol bridge that only carries text (AG-UI, A2A) passes its
   * message, shown as is.
   */
  function cancelledNotice(data: unknown): string {
    switch (data) {
      case 'disconnect': return 'Run cancelled: the client disconnected before it finished.'
      case 'operator': return 'Run cancelled by an operator.'
      case 'sweep': return 'Run cancelled: the session expired.'
      case 'caller': return 'Run cancelled by the caller.'
      case 'timeout': return 'Run cancelled: the reply ran past its time limit.'
      default:
        return typeof data === 'string' && data ? data : 'Run cancelled.'
    }
  }

  // The last seq received of each session (bounded): a member of a
  // broadcastReply room that reconnects in the middle of a turn may be written
  // the turn's frames it already had again, by the run's replay, under the room
  // session's id and numbering.
  const lastSeqOfSession = new Map<string, number>()
  function alreadyReceived(msg: Record<string, unknown>): boolean {
    if (typeof msg.sessionId !== 'string' || typeof msg.seq !== 'number') return false
    const last = lastSeqOfSession.get(msg.sessionId)
    if (last !== undefined && msg.seq <= last) return true
    lastSeqOfSession.delete(msg.sessionId)
    lastSeqOfSession.set(msg.sessionId, msg.seq)
    if (lastSeqOfSession.size > MAX_TRACKED_TURNS) {
      lastSeqOfSession.delete(lastSeqOfSession.keys().next().value as string)
    }
    return false
  }

  // A connection that closed in the middle of an answer and reconnects
  // resumes it: the server writes the rest of the same turn (its session),
  // which continues the reply in progress rather than opening a second
  // bubble. The reply ends at its terminal frame, when what follows is
  // another turn, or when the transport gives up.
  let droppedMidAnswer = false
  let droppedSessionId: string | null = null

  /**
   * The server refused an answer to a question (`{"type":"error","code":...,
   * "requestId":"hin_…","recoverable":true}`, a session of its own): the card
   * shows why and stays, and the turn that asked goes on. Never an error of
   * the turn.
   */
  function humanInputRefused(msg: Record<string, unknown>): boolean {
    if (msg.type !== 'error' || msg.recoverable !== true || typeof msg.code !== 'string'
        || typeof msg.requestId !== 'string' || !HUMAN_INPUT_ID.test(msg.requestId)) {
      return false
    }
    const requestId = msg.requestId
    if (msg.code === 'ALREADY_ANSWERED') {
      // The question ended elsewhere (another answer, its expiry or a cancel
      // was recorded first): nothing answers it any more, so its card goes.
      sentHumanInputs.delete(requestId)
      humanInputs.value = humanInputs.value.filter(c => c.requestId !== requestId)
      if (waitingForAnswer.value?.requestId === requestId) waitingForAnswer.value = null
      return true
    }
    const reason = msg.code === 'BUSY'
      // Nothing was recorded: the same answer can go again as it is.
      ? 'Your answer was not recorded: the run could not take it just now. Send it again.'
      : typeof msg.data === 'string' && msg.data ? msg.data : msg.code
    const card = humanInputs.value.find(c => c.requestId === requestId) ?? sentHumanInputs.get(requestId)
    if (card) {
      sentHumanInputs.delete(requestId)
      showHumanInput({ ...card, error: reason })
    }
    return true
  }

  /**
   * The run of the turn `msg` belongs to parked on a question
   * (`{"requestId":"hin_…","expiresAt":"<ISO-8601>"}`): its turn stops
   * streaming without a terminal frame. The reply so far stays, the input is
   * free, and the question's card stays answerable, counting down to the
   * real deadline; the run's later frames continue the same reply.
   */
  function runParked(msg: Record<string, unknown>) {
    const value = msg.value
    if (!value || typeof value !== 'object') return
    const v = value as Record<string, unknown>
    if (typeof v.requestId !== 'string' || !HUMAN_INPUT_ID.test(v.requestId)) return
    const requestId = v.requestId
    const parsed = typeof v.expiresAt === 'string' ? Date.parse(v.expiresAt) : NaN
    const expiresAt = Number.isFinite(parsed) ? parsed : null
    const sessionId = sessionOf(msg) ?? ''
    flushAssistant()
    if (parkedTurn && ofParkedTurn(msg)) {
      // The woken run parked again (on another question, or the same one asked again).
      parkedTurn = { ...parkedTurn, requestId, bubbleId: currentAssistantMessage?.id ?? parkedTurn.bubbleId }
    } else {
      // The run id: from its run-id frame, else (a reload, whose replay names
      // no run) the one this tab kept for the prompt in flight.
      const kept = inFlightPrompt()
      const runId = runOfSession.get(sessionId)
        ?? (kept && (kept.sessionId === sessionId || kept.runId === sessionId) ? kept.runId : undefined)
      parkedTurn = { sessionId, runId, requestId, bubbleId: currentAssistantMessage?.id ?? null, discarded: false }
    }
    // The turn waits for a person, not for the model: the input is free.
    currentAssistantMessage = null
    isStreaming.value = false
    streamStartedAt = 0
    lastSentUserMessageId = null
    waitingForAnswer.value = { requestId, expiresAt }
    const mark = (card: PendingHumanInput) => ({ ...card, parked: true, ...(expiresAt !== null ? { expiresAt } : {}) })
    if (humanInputs.value.some(c => c.requestId === requestId)) {
      humanInputs.value = humanInputs.value.map(c => c.requestId === requestId ? mark(c) : c)
    }
    const sent = sentHumanInputs.get(requestId)
    if (sent) sentHumanInputs.set(requestId, mark(sent))
  }

  /**
   * A frame of the parked (or woken) run while another turn this page sent
   * streams into the current bubble: the run's text goes to the bubble its
   * park left, its end ends it there. Returns whether `msg` was handled.
   */
  function parkedRunAside(msg: Record<string, unknown>, type: string | undefined): boolean {
    const turn = parkedTurn
    if (!turn) return false
    const terminal = type === 'complete' || type === 'error' || type === 'cancelled'
    let text = ''
    if (type === 'streaming-text' || type === 'text-delta') {
      text = typeof msg.data === 'string' ? msg.data
        : typeof msg.data === 'object' && msg.data !== null
          ? ((msg.data as Record<string, unknown>).text as string) || '' : ''
    } else if (type === 'error') {
      text = `\n\n**Error:** ${extractErrorShape(msg.data).message}`
    } else if (type === 'cancelled') {
      text = `\n\n*${cancelledNotice(msg.data)}*`
    } else if (!terminal) {
      return false
    }
    if (text) {
      const at = turn.bubbleId ? messages.value.findIndex(m => m.id === turn.bubbleId) : -1
      if (at >= 0) {
        const updated = { ...messages.value[at], content: messages.value[at].content + text }
        messages.value = [...messages.value.slice(0, at), updated, ...messages.value.slice(at + 1)]
      } else {
        const bubble: ChatMessage = { id: crypto.randomUUID(), role: 'assistant', content: text, timestamp: Date.now() }
        turn.bubbleId = bubble.id
        messages.value = [...messages.value, bubble]
      }
    }
    if (terminal) {
      endHumanInputsOf(msg)
      parkedTurn = null
    }
    return true
  }

  function showHumanInput(card: PendingHumanInput) {
    const others = humanInputs.value.filter(c => c.requestId !== card.requestId)
    humanInputs.value = [...others, card]
  }

  function rememberSentHumanInput(card: PendingHumanInput) {
    sentHumanInputs.delete(card.requestId)
    sentHumanInputs.set(card.requestId, card)
    if (sentHumanInputs.size > MAX_TRACKED_TURNS) {
      sentHumanInputs.delete(sentHumanInputs.keys().next().value as string)
    }
  }

  /** The turn `msg` ends asked its questions for nothing more: their cards go. */
  function endHumanInputsOf(msg: Record<string, unknown>) {
    const sessionId = typeof msg.sessionId === 'string' ? msg.sessionId : null
    if (!sessionId) return
    // A parked run ends under its run id, the questions it asked under its session.
    const ofTurn = (card: PendingHumanInput) => !!card.sessionId && sameRun(card.sessionId, sessionId)
    if (humanInputs.value.some(ofTurn)) {
      humanInputs.value = humanInputs.value.filter(c => !ofTurn(c))
    }
    for (const [id, card] of sentHumanInputs) {
      if (ofTurn(card)) sentHumanInputs.delete(id)
    }
    if (waitingForAnswer.value && parkedTurn && ofParkedTurn({ sessionId })) waitingForAnswer.value = null
  }

  function handleStreamingEvent(msg: Record<string, unknown>) {
    if (humanInputRefused(msg)) return
    if (alreadyReceived(msg)) return
    adoptingParked = null
    const type = (msg.type as string) || (msg.event as string)
    if (parkedTurn && type !== 'metadata' && type !== 'human-input-required' && ofParkedTurn(msg)) {
      // The parked run streams on: it woke (its question was answered,
      // declined or expired), under its run id.
      const terminal = type === 'complete' || type === 'error' || type === 'cancelled'
      if (parkedTurn.discarded) {
        // Cleared with its conversation: what it streams has nowhere to go.
        if (terminal) parkedTurn = null
        return
      }
      if (waitingForAnswer.value?.requestId === parkedTurn.requestId) waitingForAnswer.value = null
      if (currentAssistantMessage !== null && currentAssistantMessage.id !== parkedTurn.bubbleId) {
        // Another turn streams into the current bubble: the run's own goes on aside.
        if (parkedRunAside(msg, type)) return
      } else {
        // Nothing else streams: the run's reply is the current one again.
        const bubbleId = parkedTurn.bubbleId
        const bubble = bubbleId ? messages.value.find(m => m.id === bubbleId) : undefined
        if (bubble) currentAssistantMessage = bubble
        else if (currentAssistantMessage === null) adoptingParked = parkedTurn
        droppedMidAnswer = false
        if (terminal) {
          endHumanInputsOf(msg)
          parkedTurn = null
        }
      }
    }
    if (droppedMidAnswer && typeof msg.sessionId === 'string') {
      droppedMidAnswer = false
      if (droppedSessionId === null || !sameRun(msg.sessionId, droppedSessionId)) finalizeAssistant()
    }
    adoptSessionOfInFlightPrompt(msg, type)
    if (type === 'metadata' && msg.key === RUN_UNKNOWN_KEY) {
      forgetPromptTheServerLost(msg)
    }
    if (type === 'handoff' && ofInFlightPrompt(msg, inFlightPrompt())) {
      handedOffInFlight = true
    }
    if ((type === 'prompt' || type === 'complete' || type === 'error' || type === 'cancelled')
        && ofInFlightPrompt(msg, inFlightPrompt()) && !(handedOffInFlight && type === 'complete')) {
      keepInFlightPrompt(null)
      if (type === 'prompt' && restoredBubbleId !== null) {
        // A room's run replays its prompt, which renders as its own bubble.
        const id = restoredBubbleId
        messages.value = messages.value.filter(m => m.id !== id)
        inFlightPromptShown = null
      }
    }
    if (type === 'complete' || type === 'error' || type === 'cancelled') {
      if (!inFlightPrompt()) restoredBubbleId = null
      endHumanInputsOf(msg)
    }

    if (!type && typeof msg.message === 'string' && msg.message) {
      // Event-less frame: a broadcast-mode payload ({author?, message, time?})
      // from a @ManagedService/Broadcaster endpoint. Render it as its own
      // bubble instead of dropping it — this is how another client's message
      // (and the sender's own echo) reaches the console in broadcast mode.
      if (msg.author === selfName) return
      const author = typeof msg.author === 'string' && msg.author ? `${msg.author}: ` : ''
      appendBroadcastMessage(author + (msg.message as string))
      return
    }

    switch (type) {
      case 'streaming-text':
      case 'text-delta':
        if (isDiscarded(msg)) break
        if (typeof msg.sessionId === 'string') lastStreamSessionId = msg.sessionId
        // A reply this client did not send() for — a run it reattached to
        // after a reload, a room reply — streams like one it did: the turn is
        // in flight until its complete/error/cancelled frame.
        isStreaming.value = true
        if (streamStartedAt === 0) startTurnStats()
        streamTokenCount += 1
        restoreInFlightPrompt(msg)
        appendToAssistant(
          typeof msg.data === 'string'
            ? msg.data
            : typeof msg.data === 'object' && msg.data !== null
              ? (msg.data as Record<string, unknown>).text as string || ''
              : ''
        )
        break
      case 'complete': {
        if (isDiscarded(msg)) {
          discardInFlightStream = false
          break
        }
        if (streamStartedAt > 0) {
          const elapsedMs = Math.max(1, Date.now() - streamStartedAt)
          // A turn that showed nothing (no text, no tool card) has no bubble
          // to sit under: its "0 chunks · Nms" line would dangle alone.
          stats.value = turnShowedSomething(msg) ? {
            totalStreamingTexts: streamTokenCount,
            elapsedMs,
            streamingTextsPerSecond: (streamTokenCount / elapsedMs) * 1000,
          } : null
        }
        finalizeAssistant()
        endUnresolvedTools(msg)
        break
      }
      case 'error': {
        if (isDiscarded(msg)) {
          discardInFlightStream = false
          break
        }
        const { message, retryDelay, status } = extractErrorShape(msg.data)
        let rendered = `\n\n**Error:** ${message}`
        if (status) {
          rendered += `\n\n*${status}*`
        }
        if (retryDelay) {
          rendered += `  •  retry in ${retryDelay}`
        }
        appendToAssistant(rendered)
        finalizeAssistant()
        endUnresolvedTools(msg)
        break
      }
      case 'cancelled': {
        // The run's one terminal frame when the server cut it short: the
        // answer so far stays, marked as cut off — not an error.
        if (isDiscarded(msg)) {
          discardInFlightStream = false
          break
        }
        appendToAssistant(`\n\n*${cancelledNotice(msg.data)}*`)
        finalizeAssistant()
        endUnresolvedTools(msg)
        break
      }
      case 'prompt': {
        // A room member's prompt (@AiEndpoint(broadcastReply = true)), echoed
        // to the room as the turn's first frame, and replayed with the run to
        // a client that reattaches. `from` is the sender's room member id,
        // never its tracking id. Rendered once per turn: this connection's own
        // prompt is already on screen (the optimistic bubble send() added); a
        // prompt this tab sent before a reload comes back as its own bubble;
        // another member's becomes a user bubble labelled with its member id.
        // The reply that follows opens a bubble of its own.
        const text = typeof msg.text === 'string' ? msg.text : ''
        const from = typeof msg.from === 'string' ? msg.from : ''
        const sessionId = typeof msg.sessionId === 'string' ? msg.sessionId : ''
        const turn = runOfSession.get(sessionId) ?? sessionId
        const current = rememberOwnMemberId()
        if (sessionId && from) {
          if (from === current) {
            // This connection's own turn: the one a Clear before its first
            // frame meant to discard.
            if (discardInFlightStream && discardSessionId === null) discardSessionId = sessionId
          } else {
            remember(otherMemberSessions, sessionId)
          }
        }
        if (!text || (turn && renderedPromptTurns.has(turn))) break
        if (turn) remember(renderedPromptTurns, turn)
        if (from && from === current) break
        flushAssistant()
        dropBlankAssistant()
        currentAssistantMessage = null
        // A turn this connection did not send starts here.
        startTurnStats()
        const own = !!from && ownMemberIds().includes(from)
        messages.value = [...messages.value, {
          id: crypto.randomUUID(),
          role: 'user',
          content: text,
          timestamp: Date.now(),
          ...(from && !own ? { author: `Member ${from.slice(0, 8)}` } : {}),
        }]
        break
      }
      case 'progress':
        // Ignored for chat display
        break
      case 'metadata': {
        // Cost/latency routing readout (routing.model / routing.cost /
        // routing.latency keys, plus the runtime's bare model) — feeds the
        // header chips and the per-turn stats footer. The Atmosphere wire
        // frame is {type:'metadata', key, value} top-level (see
        // DefaultStreamingSession), normalized here into a keyed record;
        // frames without a top-level key fall back to a data payload map.
        // The same record feeds the per-turn governance guidance panel.
        if (msg.key === RUN_ID_KEY && typeof msg.value === 'string' && typeof msg.sessionId === 'string') {
          // A turn's run id: its prompt replayed on a reattach comes under it.
          runOfSession.set(msg.sessionId, msg.value)
          const kept = inFlightPrompt()
          if (kept && kept.runId === msg.value) {
            // The run this tab named when it sent the prompt (or reattached to
            // after a reload): the turn goes on, now under its session.
            if (msg.sessionId !== msg.value) keepInFlightPrompt({ ...kept, sessionId: msg.sessionId })
            promptAwaitingRun = null
            handedOffInFlight = false
          } else if (promptAwaitingRun !== null) {
            const turn = crypto.randomUUID()
            keepInFlightPrompt({ sessionId: msg.sessionId, runId: msg.value, text: promptAwaitingRun, turn })
            inFlightPromptShown = turn
            promptAwaitingRun = null
            handedOffInFlight = false
          } else if (handedOffInFlight) {
            // The run the turn was handed off to: the prompt goes on under it.
            const prompt = inFlightPrompt()
            if (prompt && prompt.sessionId !== msg.sessionId) {
              keepInFlightPrompt({ ...prompt, sessionId: msg.sessionId, runId: msg.value, turn: turnOf(prompt) })
              handedOffInFlight = false
            }
          }
          if (runOfSession.size > MAX_TRACKED_TURNS) {
            runOfSession.delete(runOfSession.keys().next().value as string)
          }
        }
        if (msg.key === RUN_PARKED_KEY) {
          runParked(msg)
          break
        }
        const frame = normalizeMetadataFrame(msg)
        routing.value = mergeRoutingMetadata(routing.value, frame)
        governanceFeedback.value = mergeGovernanceFeedback(governanceFeedback.value, frame)
        break
      }
      case 'tool-start': {
        const name = ((msg.data as Record<string, unknown>)?.toolName ?? '') as string
        const args = ((msg.data as Record<string, unknown>)?.arguments ?? {}) as Record<string, unknown>
        if (name) {
          const id = `${++toolCallCounter}-${name}`
          toolCalls.value = [...toolCalls.value, { id, name, args, done: false, sessionId: sessionOf(msg) }]
        }
        break
      }
      case 'tool-result': {
        const name = ((msg.data as Record<string, unknown>)?.toolName ?? '') as string
        const result = ((msg.data as Record<string, unknown>)?.result ?? '') as string
        // FIFO match: finds the first unfinished tool call with this name.
        // For true out-of-order correlation, the server should include a correlation ID
        // in tool-start/tool-result events (planned for AgentRuntime SPI).
        let tc = toolCalls.value.find(t => t.name === name && !t.done)
        if (!tc && name) {
          // A tool already reported failed may still send the result the model
          // was given (the built-in client's unknown tool): it stays failed and
          // does not close another tool's card. One its turn ended without a
          // result takes the result that arrives after all.
          const reported = toolCalls.value.find(t => t.name === name && t.outcome === 'failed' && t.result === undefined)
          if (reported) {
            reported.result = typeof result === 'string' ? result : JSON.stringify(result)
            toolCalls.value = [...toolCalls.value]
            break
          }
          tc = toolCalls.value.find(t => t.name === name && t.outcome === 'ended')
        }
        if (!tc) {
          // Fallback: if no unfinished match by name, match any unfinished call
          tc = toolCalls.value.find(t => !t.done)
        }
        if (tc) {
          tc.result = typeof result === 'string' ? result : JSON.stringify(result)
          tc.done = true
          // A result ends the tool's approval, answered or not: no card to answer any more.
          tc.approval = undefined
          tc.outcome = approvalOutcome(result)
          toolCalls.value = [...toolCalls.value]
        }
        break
      }
      case 'tool-error': {
        // AiEvent.ToolError: {toolName, error}. Same correlation as tool-result,
        // and a card of its own when no tool-start announced the tool, so a
        // failure is never dropped.
        const data = (msg.data ?? {}) as Record<string, unknown>
        const name = typeof data.toolName === 'string' ? data.toolName : ''
        const error = typeof data.error === 'string' && data.error ? data.error : 'The tool failed.'
        let tc = name
          ? toolCalls.value.find(t => t.name === name && !t.done)
            ?? toolCalls.value.find(t => t.name === name && t.outcome === 'ended')
          : toolCalls.value.find(t => !t.done)
        if (!tc) {
          tc = { id: `${++toolCallCounter}-${name || 'tool'}`, name: name || 'tool', args: {}, done: false, sessionId: sessionOf(msg) }
          toolCalls.value = [...toolCalls.value, tc]
        }
        tc.done = true
        tc.approval = undefined
        tc.outcome = 'failed'
        tc.error = error
        toolCalls.value = [...toolCalls.value]
        break
      }
      case 'presence': {
        // Two wire shapes: classroom presence frames ship the current room
        // headcount; Room Protocol presence frames are member join/leave
        // deltas tracked in a local set seeded by join_ack.
        const count = msg.count
        if (typeof count === 'number') {
          presenceCount.value = count
        } else if (typeof msg.memberId === 'string' && msg.memberId) {
          if (msg.action === 'leave') {
            presenceMembers.delete(msg.memberId)
          } else {
            presenceMembers.add(msg.memberId)
          }
          presenceCount.value = presenceMembers.size
        }
        break
      }
      case 'join_ack': {
        // Room Protocol join acknowledgement seeds the member set. The wire
        // carries RoomMember objects ({id, metadata}); tolerate bare strings.
        if (Array.isArray(msg.members)) {
          presenceMembers = new Set(msg.members
            .map((m: unknown) => typeof m === 'string'
              ? m
              : (m as { id?: unknown })?.id)
            .filter((id): id is string => typeof id === 'string' && id.length > 0))
          presenceCount.value = presenceMembers.size
        }
        break
      }
      case 'message': {
        // Room Protocol broadcast from another member: {from, data, id}.
        // Rendered as an author-prefixed bubble like broadcast mode.
        const from = typeof msg.from === 'string' && msg.from ? `${msg.from}: ` : ''
        if (typeof msg.data === 'string' && msg.data) {
          appendBroadcastMessage(from + msg.data)
        }
        if (typeof msg.id === 'number') {
          lastRoomMessageId = msg.id
        }
        break
      }
      case 'agent-step': {
        // Multi-agent coordination progress — surfaced as the live fleet
        // activity strip while the coordinator fans out. Wire shape is the
        // serialized AiEvent.AgentStep record: {stepName, description,
        // data: {agent, skill, ...}} — the agent name lives one level down.
        const data = msg.data as Record<string, unknown> | undefined
        const inner = data?.data as Record<string, unknown> | undefined
        const agent = inner?.agent
        const stepName = data?.stepName
        if (typeof agent === 'string' && agent && typeof stepName === 'string') {
          agentSteps.value = { ...agentSteps.value, [agent]: stepName }
        }
        break
      }
      case 'plan-update':
        // The agent's plan changed (write_todos / native plan bridge). Full-
        // list replace semantics — the event carries the whole plan, rendered
        // live by the Workspace tab via the shared workspaceStore.
        recordPlanUpdate(msg.data)
        break
      case 'approval-required': {
        const data = msg.data as Record<string, unknown> | undefined
        if (!data) break
        const approvalId = data.approvalId as string
        const toolName = (data.toolName as string) ?? ''
        const args = (data.arguments as Record<string, unknown>) ?? {}
        const message = (data.message as string) ?? `Approve running ${toolName}?`
        const expiresIn = (data.expiresIn as number) ?? 300
        if (!approvalId) break
        const approval: PendingApproval = {
          approvalId,
          message,
          expiresIn,
          requestedAt: Date.now(),
        }
        // Attach to the most recent unfinished tool call with the same name
        // (tool-start arrives before approval-required in the BuiltIn runtime
        // path). Fall back to creating a new card so framework runtimes that
        // skip tool-start still surface an approve/deny prompt.
        const existing = [...toolCalls.value].reverse().find(t => t.name === toolName && !t.done && !t.approval)
        if (existing) {
          existing.approval = approval
          toolCalls.value = [...toolCalls.value]
        } else {
          const id = `${++toolCallCounter}-${toolName || 'approval'}`
          toolCalls.value = [...toolCalls.value, {
            id, name: toolName || 'approval', args, done: false, approval, sessionId: sessionOf(msg),
          }]
        }
        break
      }
      case 'human-input-required': {
        // A question for the person, answered on its card (answerHumanInput /
        // declineHumanInput). A reattached page gets the card of a question
        // still waiting again: the same request id replaces it.
        const parsed = parseHumanInput(msg.data, sessionOf(msg))
        if (!parsed) break
        // A card replayed after it parked (a reconnect) keeps its real deadline.
        const shown = humanInputs.value.find(c => c.requestId === parsed.requestId)
        const card = shown?.parked ? { ...parsed, parked: true, expiresAt: shown.expiresAt } : parsed
        sentHumanInputs.delete(card.requestId)
        showHumanInput(transport?.canSendControl === false
          ? { ...card, unanswerable: `This question cannot be answered over the ${transport.name} transport.` }
          : card)
        break
      }
      case 'entity-start':
        // Structured output starting — suppress raw JSON text
        break
      case 'structured-field':
        // Progressive field parsing — ignore (entity-complete is authoritative)
        break
      case 'entity-complete': {
        // Structured output: replace raw JSON with formatted entity fields.
        // Must replace the object reference (not just mutate .content) for Vue reactivity.
        const data = msg.data as Record<string, unknown>
        const entity = data?.entity as Record<string, unknown>
        const typeName = (data?.typeName ?? 'Entity') as string
        if (entity && currentAssistantMessage) {
          const lines = [`**${typeName}**\n`]
          for (const [key, val] of Object.entries(entity)) {
            const display = typeof val === 'string' && val.length > 200
              ? val.substring(0, 200) + '...'
              : String(val)
            lines.push(`- **${key}:** ${display}`)
          }
          // Cancel any pending throttled update
          if (reactivityTimer) {
            clearTimeout(reactivityTimer)
            reactivityTimer = null
          }
          // Replace the object reference so Vue detects the change
          const updated = { ...currentAssistantMessage, content: lines.join('\n') }
          const idx = messages.value.findIndex(m => m.id === updated.id)
          if (idx >= 0) {
            messages.value[idx] = updated
          }
          currentAssistantMessage = updated
          messages.value = [...messages.value]
        }
        break
      }
      default:
        // Unknown type — try to use data as text
        if (typeof msg.data === 'string' && msg.data) {
          appendToAssistant(msg.data)
        }
    }
  }

  function appendBroadcastMessage(text: string) {
    // A discrete broadcast message: always its own bubble, never merged into
    // an in-flight streaming reply (leaves currentAssistantMessage untouched).
    if (!text) return
    messages.value = [...messages.value, {
      id: crypto.randomUUID(),
      role: 'assistant',
      content: text,
      timestamp: Date.now(),
      typed: true,
    }]
  }

  function appendToAssistant(text: string) {
    if (!text) return
    if (!currentAssistantMessage) {
      currentAssistantMessage = {
        id: crypto.randomUUID(),
        role: 'assistant',
        content: text,
        timestamp: Date.now(),
      }
      if (adoptingParked) {
        adoptingParked.bubbleId = currentAssistantMessage.id
        adoptingParked = null
      }
      messages.value = [...messages.value, currentAssistantMessage]
    } else {
      currentAssistantMessage.content += text
      // Throttle Vue reactivity — rapid chunks fire hundreds of updates.
      // Replace the message object so Vue detects the change (shallow comparison).
      if (!reactivityTimer) {
        reactivityTimer = setTimeout(() => {
          reactivityTimer = null
          if (currentAssistantMessage) {
            const updated = { ...currentAssistantMessage }
            const idx = messages.value.findIndex(m => m.id === updated.id)
            if (idx >= 0) {
              messages.value[idx] = updated
              currentAssistantMessage = updated
            }
            messages.value = [...messages.value]
          }
        }, 50)
      }
    }
  }

  /**
   * Commit whatever `appendToAssistant` has buffered into the message object
   * but not yet published to Vue.
   *
   * Chunks are accumulated on the message object immediately and published on a
   * 50ms throttle. Anything appended after the last timer fired is therefore
   * live on the object but absent from the DOM, and the throttle callback bails
   * on `if (currentAssistantMessage)` — so once the stream ends and that field
   * is nulled, the pending text is never rendered at all. A deterministic
   * handler that calls `session.send()` three times and completes shows only
   * the first chunk; a real model stream silently loses its last ≤50ms of
   * tokens, which reads as the model trailing off mid-sentence.
   */
  function flushAssistant() {
    if (reactivityTimer) {
      clearTimeout(reactivityTimer)
      reactivityTimer = null
    }
    if (!currentAssistantMessage) return
    const updated = { ...currentAssistantMessage }
    const idx = messages.value.findIndex(m => m.id === updated.id)
    if (idx >= 0) {
      messages.value[idx] = updated
      currentAssistantMessage = updated
    }
    messages.value = [...messages.value]
  }

  /**
   * Remove the reply bubble of a turn that ended without any text in it: a
   * model turn that ends with no text and no tool call (whitespace at most)
   * rendered an empty assistant bubble. Only an ended reply is removed; while
   * the turn is in flight the streaming indicator shows it is pending. An
   * error or a cancellation always writes its notice into the bubble, so it
   * is never blank.
   */
  function dropBlankAssistant() {
    const blank = currentAssistantMessage
    if (!blank || blank.content.trim() !== '') return
    messages.value = messages.value.filter(m => m.id !== blank.id)
  }

  /** Whether the turn `msg` ends showed its user anything: reply text or a tool card. */
  function turnShowedSomething(msg: Record<string, unknown>): boolean {
    if (currentAssistantMessage && currentAssistantMessage.content.trim() !== '') return true
    const session = sessionOf(msg)
    return toolCalls.value.some(tc => !session || !tc.sessionId || tc.sessionId === session)
  }

  function sessionOf(msg: Record<string, unknown>): string | undefined {
    return typeof msg.sessionId === 'string' && msg.sessionId ? msg.sessionId : undefined
  }

  /**
   * A turn's terminal frame ends the cards its session opened that never got
   * a result or an error: nothing more will come for them, so they read as
   * ended without a result rather than working forever. A frame or card with
   * no session (AG-UI) ends every open card. Only the terminal frame does this:
   * a dropped connection may reattach and replay the tool's answer.
   */
  function endUnresolvedTools(msg: Record<string, unknown>) {
    const session = sessionOf(msg)
    let changed = false
    for (const tc of toolCalls.value) {
      if (tc.done) continue
      if (session && tc.sessionId && tc.sessionId !== session) continue
      tc.done = true
      tc.approval = undefined
      tc.outcome = 'ended'
      changed = true
    }
    if (changed) toolCalls.value = [...toolCalls.value]
  }

  function finalizeAssistant() {
    flushAssistant()
    // If content looks like JSON (structured output from responseAs), format it
    if (currentAssistantMessage) {
      const raw = currentAssistantMessage.content
      const content = raw.trim()
        .replace(/^```json\s*\n?/, '').replace(/\n?```\s*$/, '').trim()
      if (content.startsWith('{') && content.endsWith('}')) {
        try {
          const entity = JSON.parse(content) as Record<string, unknown>
          const lines: string[] = []
          for (const [key, val] of Object.entries(entity)) {
            const display = typeof val === 'string' && val.length > 200
              ? val.substring(0, 200) + '...'
              : String(val)
            lines.push(`- **${key}:** ${display}`)
          }
          currentAssistantMessage.content = lines.join('\n')
          messages.value = [...messages.value]
        } catch { /* not valid JSON, keep as-is */ }
      }
    }
    dropBlankAssistant()
    currentAssistantMessage = null
    isStreaming.value = false
    streamStartedAt = 0
    // The prompt was answered (or its connection closed): a later refused send
    // is not this prompt.
    lastSentUserMessageId = null
  }

  async function connect() {
    try {
      transport = await createChatTransport(transportName, {
        endpoint,
        isBroadcast: () => broadcastMode.value,
        author: selfName,
        status,
        maxReconnectOnClose: MAX_RECONNECT_ON_CLOSE,
        webTransport,
        ...(transportName === 'atmosphere' ? { offlineQueue: offline.queue } : {}),
        ...(room ? {
          rooms: {
            room,
            memberId: selfName,
            sinceId: () => lastRoomMessageId,
          },
        } : {}),
      }, {
        onOpen: () => {
          isConnected.value = true
          everConnected.value = true
          connectionState.value = 'connected'
          reconnectAttempts = 0
        },
        onClose: () => {
          isConnected.value = false
          connectionState.value = 'disconnected'
          if (currentAssistantMessage) {
            // Show what arrived; the reconnect may resume the same answer.
            flushAssistant()
            isStreaming.value = false
            droppedMidAnswer = true
            droppedSessionId = lastStreamSessionId
          } else {
            finalizeAssistant()
          }
        },
        onError: (error?: Error) => {
          if (error?.name === SEND_ERROR_NAME) {
            // One prompt was refused; the connection itself is still up.
            markLastPromptUndelivered()
            return
          }
          connectionState.value = 'error'
        },
        onReconnect: () => {
          reconnectAttempts += 1
          // Stop advertising "reconnecting" after the client has exhausted
          // its quota of retries — atmosphere.js will silently give up at
          // that point, so surface the terminal state explicitly.
          connectionState.value = reconnectAttempts >= MAX_RECONNECT_ON_CLOSE
            ? 'disconnected'
            : 'reconnecting'
        },
        onReopen: () => {
          isConnected.value = true
          connectionState.value = 'connected'
          reconnectAttempts = 0
        },
        onClientTimeout: () => {
          // Heartbeat watchdog tripped — the transport will reconnect.
          connectionState.value = 'reconnecting'
        },
        onFailureToReconnect: () => {
          // Reconnect quota exhausted. Make this visible in the operator UI.
          isConnected.value = false
          connectionState.value = 'disconnected'
          if (droppedMidAnswer) {
            droppedMidAnswer = false
            finalizeAssistant()
          }
        },
        onEvent: handleStreamingEvent,
        // A broadcast endpoint's bare text frame is a message of its own (two
        // `posted` broadcasts rendered as one "postedposted" bubble: broadcast
        // mode has no terminal frame to end a bubble). An AI reply's bare text
        // deltas still stream into the bubble in progress.
        onRawText: (text: string) => broadcastMode.value
          ? appendBroadcastMessage(text)
          : appendToAssistant(text),
      })
      await transport.connect()
      rememberOwnMemberId()
    } catch (e) {
      // Transport construction/connect failed terminally (e.g. the reported
      // transport's adapter isn't in this build). Fail loud, not blank.
      console.error('[console] chat transport failed:', e)
      isConnected.value = false
      connectionState.value = 'error'
    }
  }

  function send(text: string) {
    if (!transport || !text.trim()) return

    // Disconnected sends are only meaningful when the offline queue will
    // catch them (Atmosphere transport, after a first connect).
    const offlineSend = !isConnected.value
    if (offlineSend && !canQueueOffline.value) return

    const userMessage: ChatMessage = {
      id: crypto.randomUUID(),
      role: 'user',
      content: text.trim() + (offlineSend ? QUEUED_SUFFIX : ''),
      timestamp: Date.now(),
    }
    if (offlineSend) queuedBubbleIds.add(userMessage.id)
    lastSentUserMessageId = userMessage.id
    promptAwaitingRun = text.trim()
    messages.value = [...messages.value, userMessage]
    toolCalls.value = []
    agentSteps.value = {}
    governanceFeedback.value = null
    stats.value = null
    startTurnStats()
    // A new prompt starts a stream the user wants to see, even if a discarded
    // one never delivered its terminal event. Its session is not known yet, so
    // a Clear before its first token discards whatever streams next.
    discardInFlightStream = false
    lastStreamSessionId = null

    // Broadcast and Room Protocol sends have no streamed AI reply — the room
    // echo renders as its own bubble ({type:'message'} or the event-less
    // frame). The wire envelope itself is the transport's dialect concern.
    // Offline sends stream nothing until the queue drains on reopen.
    isStreaming.value = !broadcastMode.value && !room && !offlineSend
    rememberOwnMemberId()
    const runId = transport.send(text.trim())
    if (typeof runId === 'string' && runId) {
      // Kept under the run id this tab minted before the server answers
      // anything: a reload shows it again and reattaches to its turn.
      keepInFlightPrompt({ sessionId: '', runId, text: text.trim(), turn: runId })
      inFlightPromptShown = runId
    }
  }

  function markLastPromptUndelivered() {
    const id = lastSentUserMessageId
    // A reply already under way means the prompt arrived: the refused send was
    // another frame (an approval), and the stream is left alone.
    if (!id || currentAssistantMessage !== null || toolCalls.value.length > 0) {
      console.warn('[console] a message sent during a reply was not delivered')
      return
    }
    lastSentUserMessageId = null
    messages.value = messages.value.map(m => m.id === id && !m.content.endsWith(UNDELIVERED_SUFFIX)
      ? { ...m, content: m.content + UNDELIVERED_SUFFIX }
      : m)
    // No reply will stream for it: stop waiting so the input is enabled again.
    finalizeAssistant()
  }

  function respondToApproval(approvalId: string, approved: boolean) {
    if (!transport || !approvalId) return
    // Clear approval state locally so the UI collapses the buttons
    // immediately — the server will follow up with tool-result.
    const tc = toolCalls.value.find(t => t.approval?.approvalId === approvalId)
    if (tc) {
      tc.approval = undefined
      toolCalls.value = [...toolCalls.value]
    }
    transport.sendControl(`/__approval/${approvalId}/${approved ? 'approve' : 'deny'}`)
  }

  /**
   * Answer the question `requestId` with what the person typed: as typed for
   * a `string` answer, else parsed as JSON (a parse error shows on the card and
   * nothing is sent; for a schema that names no type, the text is sent as a
   * JSON string). Nothing is sent over a transport with no control frame. Sent as a control frame, as an approval is; the card
   * goes until the server refuses the answer or the turn ends.
   */
  function answerHumanInput(requestId: string, text: string): boolean {
    const card = humanInputs.value.find(c => c.requestId === requestId)
    if (!transport || !card || !HUMAN_INPUT_ID.test(requestId) || card.unanswerable
        || transport.canSendControl === false) return false
    let value: unknown = text
    if (card.answerType !== 'string') {
      try {
        value = JSON.parse(text)
      } catch (e) {
        // A schema that names no type (an enum, a union, none at all): the
        // text goes as a JSON string. A typed non-string answer must be JSON.
        if (card.answerType !== '') {
          showHumanInput({ ...card, error: `Not valid JSON: ${(e as Error).message}`, lastAnswer: text })
          return false
        }
      }
    }
    humanInputs.value = humanInputs.value.filter(c => c.requestId !== requestId)
    rememberSentHumanInput({ ...card, error: undefined, lastAnswer: text })
    transport.sendControl(`/__approval/${requestId}/respond ${JSON.stringify(value)}`)
    return true
  }

  /** Decline the question `requestId`, with the person's reason when they gave one. */
  function declineHumanInput(requestId: string, reason?: string): boolean {
    const card = humanInputs.value.find(c => c.requestId === requestId)
    if (!transport || !card || !HUMAN_INPUT_ID.test(requestId) || card.unanswerable
        || transport.canSendControl === false) return false
    const why = reason?.replace(/\s+/g, ' ').trim()
    humanInputs.value = humanInputs.value.filter(c => c.requestId !== requestId)
    rememberSentHumanInput({ ...card, error: undefined })
    transport.sendControl(why ? `/__approval/${requestId}/deny ${why}` : `/__approval/${requestId}/deny`)
    return true
  }

  function clearMessages() {
    // A reply still streaming belongs to the conversation being cleared —
    // without the discard flag its late deltas would resurrect an assistant
    // bubble and the empty state would never return.
    if (isStreaming.value) {
      discardInFlightStream = true
      discardSessionId = lastStreamSessionId
      isStreaming.value = false
    }
    messages.value = []
    toolCalls.value = []
    humanInputs.value = []
    sentHumanInputs.clear()
    waitingForAnswer.value = null
    // A parked run of the cleared conversation still wakes: its frames are dropped.
    if (parkedTurn) parkedTurn.discarded = true
    agentSteps.value = {}
    governanceFeedback.value = null
    stats.value = null
    currentAssistantMessage = null
    promptAwaitingRun = null
    handedOffInFlight = false
    keepInFlightPrompt(null)
    // The suffixed bubbles are gone; queued sends themselves stay queued.
    queuedBubbleIds.clear()
    // The Workspace tab's live plan belongs to the conversation being
    // cleared — keeping it would render the previous conversation's plan
    // against the new chat.
    resetLivePlan()
  }

  onMounted(() => {
    restoreInFlightPromptOnMount()
    connect()
  })

  onUnmounted(() => {
    unsubscribeStatus()
    transport?.disconnect()
    transport = null
  })

  return {
    messages,
    toolCalls,
    isConnected,
    isStreaming,
    connectionState,
    connectionStatus,
    send,
    clearMessages,
    respondToApproval,
    humanInputs,
    answerHumanInput,
    declineHumanInput,
    waitingForAnswer,
    stats,
    routing,
    governanceFeedback,
    agentSteps,
    presenceCount,
    offlineSize,
    canQueueOffline,
  }
}
