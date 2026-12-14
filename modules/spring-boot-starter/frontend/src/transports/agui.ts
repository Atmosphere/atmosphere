import type { ChatTransport, ChatTransportHandlers, ChatTransportOptions } from './types'

/**
 * One parsed AG-UI SSE event: the `event: TYPE` name plus its `data:` JSON.
 */
export interface AgUiEvent {
  type: string
  data: Record<string, unknown>
}

/**
 * Incremental parser for AG-UI's named-event SSE framing
 * (AgUiHandler#SseWriter): `event: <TYPE>\ndata: <json>\n\n`. Feed it raw
 * chunks; it returns completed events and buffers partial lines. Pure state
 * machine so the framing rules are unit-testable without a live stream.
 */
export class AgUiSseParser {
  private buffer = ''
  private eventType: string | null = null

  push(chunk: string): AgUiEvent[] {
    this.buffer += chunk
    const lines = this.buffer.split('\n')
    this.buffer = lines.pop() ?? ''
    const events: AgUiEvent[] = []
    for (const line of lines) {
      if (line.startsWith('event:')) {
        this.eventType = line.slice(6).trim()
      } else if (line.startsWith('data:') && this.eventType) {
        try {
          events.push({ type: this.eventType, data: JSON.parse(line.slice(5)) })
        } catch {
          // Malformed data line — drop the frame, keep the stream alive.
        }
        this.eventType = null
      }
      // Blank separator lines need no handling: the event name resets after
      // each data line, matching the server's strict event/data pairing.
    }
    return events
  }
}

/**
 * A TOOL_CALL_RESULT's content as text. The AG-UI schema types it as a string
 * or an array of content parts: text parts are joined, any other part keeps
 * its JSON form.
 */
function toolResultText(content: unknown): string {
  if (typeof content === 'string') return content
  if (Array.isArray(content)) {
    return content
      .map(part => (part && typeof part === 'object' && (part as { type?: unknown }).type === 'text'
        && typeof (part as { text?: unknown }).text === 'string')
        ? (part as { text: string }).text
        : JSON.stringify(part))
      .join('')
  }
  return JSON.stringify(content ?? '')
}

/**
 * Map one AG-UI event onto the Console's normalized chat-event vocabulary
 * (the inverse of the server's AgUiEventMapper). Stateful: AG-UI correlates
 * tool results by toolCallId while the Console's renderer correlates by
 * tool name, so the adapter keeps the id→name map for the current run.
 * Returns the Console events to emit (possibly none).
 */
export class AgUiEventTranslator {
  private toolNames = new Map<string, string>()

  translate(event: AgUiEvent): Array<Record<string, unknown>> {
    const d = event.data
    switch (event.type) {
      case 'TEXT_MESSAGE_CONTENT': {
        const delta = d.delta
        return typeof delta === 'string' && delta
          ? [{ type: 'streaming-text', data: delta }]
          : []
      }
      case 'TOOL_CALL_START': {
        const id = String(d.toolCallId ?? '')
        const name = String(d.toolCallName ?? '')
        if (!name) return []
        if (id) this.toolNames.set(id, name)
        return [{ event: 'tool-start', data: { toolName: name, arguments: {} } }]
      }
      case 'TOOL_CALL_RESULT': {
        const id = String(d.toolCallId ?? '')
        const name = this.toolNames.get(id) ?? ''
        const result = toolResultText(d.content)
        return [{ event: 'tool-result', data: { toolName: name, result } }]
      }
      case 'CUSTOM': {
        // AG-UI has no tool-error event: the server reports a failed tool
        // call with CUSTOM "tool-error" {toolCallId, toolName, error} before
        // its TOOL_CALL_RESULT, whose content is the same error text.
        if (d.name !== 'tool-error') return []
        const value = (d.value ?? {}) as Record<string, unknown>
        const id = String(value.toolCallId ?? '')
        const name = this.toolNames.get(id) ?? (typeof value.toolName === 'string' ? value.toolName : '')
        const error = typeof value.error === 'string' ? value.error : ''
        return [{ event: 'tool-error', data: { toolName: name, error } }]
      }
      case 'RUN_FINISHED':
        this.toolNames.clear()
        return [{ type: 'complete' }]
      case 'RUN_ERROR': {
        this.toolNames.clear()
        // AG-UI has no cancel event: the server ends a run it cut short with
        // RUN_ERROR coded 'cancelled', which the Console renders as cancelled.
        if (d.code === 'cancelled') {
          return [{ type: 'cancelled', data: String(d.message ?? '') }]
        }
        return [{ type: 'error', data: String(d.message ?? 'AG-UI run error') }]
      }
      case 'ACTIVITY_DELTA':
        return [{ type: 'progress', data: d }]
      default:
        // RUN_STARTED, TEXT_MESSAGE_START/END, TOOL_CALL_ARGS/END,
        // STEP_STARTED/FINISHED, STATE_* — no Console-renderable mapping yet
        // (the steps timeline is Phase-1 panel work); dropping them is the
        // same behavior the bespoke sample applied to unknown types.
        return []
    }
  }
}

/**
 * AG-UI (CopilotKit-compatible) chat transport: one POST per user turn to
 * /atmosphere/agent/{name}/agui, streaming named SSE events back.
 * "Connected" means the endpoint is reachable — AG-UI defines no side-effect-
 * free probe, so reachability (any HTTP response) is the strongest truthful
 * signal available before the first run.
 */
export class AgUiChatTransport implements ChatTransport {
  readonly name = 'ag-ui' as const

  private readonly lifecycle
  private readonly threadId = crypto.randomUUID()
  private abort: AbortController | null = null
  private connected = false

  constructor(
    private readonly options: ChatTransportOptions,
    private readonly handlers: ChatTransportHandlers,
  ) {
    this.lifecycle = options.status.wrap<string>({})
  }

  async connect(): Promise<void> {
    // Reachability probe: AG-UI defines no side-effect-free request on its
    // endpoint (a HEAD there 405s, which the browser red-logs as a resource
    // error — probe noise the console forbids), so probe the origin root
    // instead. Any HTTP response proves the server answers; only a
    // network-level failure rejects.
    await fetch('/', { method: 'HEAD' })
    this.connected = true
    this.lifecycle.open?.(undefined as never)
    this.handlers.onOpen()
  }

  disconnect(): void {
    this.abort?.abort()
    this.abort = null
    if (this.connected) {
      this.connected = false
      this.lifecycle.close?.(undefined as never)
      this.handlers.onClose()
    }
  }

  send(text: string): void {
    if (!this.connected) return
    this.abort?.abort()
    this.abort = new AbortController()
    void this.run(text, this.abort.signal)
  }

  readonly canSendControl = false

  sendControl(): void {
    // AG-UI has no client→server control channel mid-run — documented no-op.
  }

  private async run(text: string, signal: AbortSignal): Promise<void> {
    let finished = false
    try {
      const res = await fetch(this.options.endpoint, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          threadId: this.threadId,
          runId: crypto.randomUUID(),
          // RunAgentInput requires an id on every message.
          messages: [{ id: crypto.randomUUID(), role: 'user', content: text }],
        }),
        signal,
      })
      if (!res.ok || !res.body) {
        throw new Error(`AG-UI run failed: HTTP ${res.status}`)
      }

      const reader = res.body.getReader()
      const decoder = new TextDecoder()
      const parser = new AgUiSseParser()
      const translator = new AgUiEventTranslator()
      try {
        for (;;) {
          const chunk = await reader.read()
          if (chunk.done) break
          for (const event of parser.push(decoder.decode(chunk.value, { stream: true }))) {
            for (const msg of translator.translate(event)) {
              if (msg.type === 'complete' || msg.type === 'error' || msg.type === 'cancelled') finished = true
              this.handlers.onEvent(msg)
            }
          }
        }
      } finally {
        reader.releaseLock()
      }
    } catch (e) {
      if (signal.aborted) return
      finished = true
      this.handlers.onEvent({ type: 'error', data: String(e) })
    }
    if (!finished && !signal.aborted) {
      // Stream ended without RUN_FINISHED/RUN_ERROR — close the bubble so the
      // UI never sticks in "streaming" (terminal-path completeness).
      this.handlers.onEvent({ type: 'complete' })
    }
  }
}
