import type { ConnectionStatus, OfflineQueue } from 'atmosphere.js'

/**
 * Wire transports the console can speak, as reported by
 * /api/console/info's `transport` field (validated server-side in
 * AtmosphereConsoleInfoEndpoint#detectTransport — unknown values are
 * reported as 'atmosphere', so this union is exhaustive on the wire).
 */
export type ConsoleTransportName = 'atmosphere' | 'grpc' | 'a2a' | 'ag-ui'

/**
 * Callbacks a transport drives. They carry the Console's *normalized*
 * chat-event vocabulary — the `{type|event, data}` shapes
 * useAtmosphereChat#handleStreamingEvent renders (streaming-text /
 * text-delta / complete / error / tool-start / tool-result /
 * approval-required / plan-update / entity-* ...). Foreign transports
 * (grpc / a2a / ag-ui) translate their own wire frames into this same
 * vocabulary so the renderer stays transport-agnostic.
 */
export interface ChatTransportHandlers {
  onOpen(): void
  onClose(): void
  /**
   * A transport error. An `Error` named `'AtmosphereSendError'` means one sent
   * message was not delivered while the connection stayed up.
   */
  onError(error?: Error): void
  onReconnect(): void
  onReopen(): void
  onClientTimeout(): void
  onFailureToReconnect(): void
  /** One parsed, Console-normalized chat event. */
  onEvent(msg: Record<string, unknown>): void
  /** Non-JSON payload fragment — rendered as raw assistant text. */
  onRawText(text: string): void
}

export interface ChatTransportOptions {
  endpoint: string
  /**
   * Live dialect getter — broadcast endpoints (@ManagedService rooms)
   * expect a JSON {author, message, time} envelope while AI endpoints
   * take the raw prompt string. A getter (not a boolean) because the
   * mode can resolve asynchronously from /api/console/info.
   */
  isBroadcast(): boolean
  /**
   * This page's name in a broadcast room, the author of what it sends
   * ('console' when not given). The page tells its own messages from other
   * members' by it when the server echoes them back.
   */
  author?: string
  /**
   * WebTransport (HTTP/3) sidecar coordinates, present only when
   * /api/console/info confirmed the server genuinely bound (Runtime
   * Truth). The Atmosphere transport then connects WT-first with WS
   * fallback, like the former bespoke sample UIs.
   */
  webTransport?: { port: number; certificateHash?: string }
  /**
   * Room Protocol dialect (RoomProtocolInterceptor endpoints): join this
   * room on every open/reopen — re-joins carry sinceId() as the history
   * cursor so replays deduplicate — and wrap sends as room broadcasts.
   */
  rooms?: { room: string; memberId: string; sinceId: () => number }
  /**
   * Offline queue wired into the subscription: sends while disconnected
   * enqueue instead of dropping, and drain automatically on reconnect.
   * The composable owns the instance so its size stays reactive.
   */
  offlineQueue?: OfflineQueue<string>
  /**
   * Shared resilience tracker driving the ConnectionStatus pill. The
   * Atmosphere transport instruments it via status.wrap(); foreign
   * adapters mark lifecycle transitions on it directly.
   */
  status: ConnectionStatus
  maxReconnectOnClose: number
}

/**
 * A chat wire transport. Owns the connection to the sample's endpoint
 * and translates its wire protocol into ChatTransportHandlers calls.
 * The composable (useAtmosphereChat) owns all rendering state.
 */
export interface ChatTransport {
  readonly name: ConsoleTransportName
  /**
   * The server's tracking id for this connection (the `AtmosphereResource`
   * uuid), when the transport knows it: a room's `prompt` echo carries its
   * sender's id in `from`, so this tab tells its own prompt from another
   * member's. Undefined for transports that have none.
   */
  readonly uuid?: string
  connect(): Promise<void>
  disconnect(): void
  /**
   * Send a user chat message in the transport's dialect. Returns the run id the
   * transport minted for it (an AI prompt over the Atmosphere transport, which
   * a reload reattaches by before the server answered), else nothing.
   */
  send(text: string): string | null | void
  /** The run id of a prompt the server has not acknowledged yet, when the transport mints them. */
  readonly pendingRunId?: string | null
  /**
   * Push a raw control frame (e.g. /__approval/<id>/approve). Transports
   * without a control channel treat this as a no-op.
   */
  sendControl(frame: string): void
  /**
   * `false` for a transport whose {@link sendControl} is a no-op: nothing it
   * sends answers an approval or a question, so the Console shows such a
   * question read-only. Absent means it can.
   */
  readonly canSendControl?: boolean
}
