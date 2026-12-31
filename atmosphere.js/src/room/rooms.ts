/*
 * Copyright 2011-2026 Async-IO.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import type {
  AtmosphereRequest,
  Subscription,
  RoomMember,
  RoomMessage,
  RoomHandlers,
  RoomHandle,
  PresenceEvent,
  TypingEvent,
  TransportType,
} from '../types';
import { Atmosphere } from '../core/atmosphere';
import { logger } from '../utils/logger';

/**
 * Client-side room manager that provides a high-level API for
 * joining/leaving rooms with presence tracking.
 *
 * Works with the server-side `org.atmosphere.room.RoomManager` and
 * `RoomProtocolInterceptor`, whose JSON messages it sends and reads.
 *
 * ```typescript
 * const rooms = new AtmosphereRooms(atmosphere, {
 *   url: 'ws://localhost:8080/atmosphere/room',
 *   transport: 'websocket',
 * });
 *
 * const lobby = await rooms.join('lobby', { id: 'user-1' }, {
 *   message: (data, member) => console.log(`${member.id}: ${data}`),
 *   join: (event) => console.log(`${event.member.id} joined`),
 *   leave: (event) => console.log(`${event.member.id} left`),
 * });
 *
 * lobby.broadcast('Hello everyone!');
 * lobby.sendTo('user-2', 'Private message');
 * lobby.leave();
 * ```
 *
 * @since 5.0.0
 */
export class AtmosphereRooms {
  private atmosphere: Atmosphere;
  private baseRequest: AtmosphereRequest;
  private subscription: Subscription | null = null;
  private rooms = new Map<string, ManagedRoom>();
  /** The first join's connection, shared by the joins made before it is open. */
  private connecting: Promise<void> | null = null;
  /** How many times all the rooms were left. */
  private left = 0;
  /** Ends the wait of {@link connecting} for the tracking id. */
  private settle: ((failure: string | null) => void) | null = null;

  constructor(atmosphere: Atmosphere, baseRequest: AtmosphereRequest) {
    this.atmosphere = atmosphere;
    this.baseRequest = baseRequest;
  }

  /**
   * Join a room with the given member identity.
   *
   * On first call, establishes the underlying transport connection.
   * Subsequent joins reuse the same connection.
   */
  async join<T = unknown>(
    roomName: string,
    member: RoomMember,
    handlers: RoomHandlers<T> = {},
  ): Promise<RoomHandle> {
    // Ensure connection exists
    if (!this.subscription || this.connecting) {
      this.connecting ??= this.connect().finally(() => { this.connecting = null; });
      await this.connecting;
      if (!this.subscription) throw new Error('Cannot join a room: the rooms were left');
    }

    // Create managed room
    const room = new ManagedRoom(roomName, member, handlers as RoomHandlers, this.subscription!);
    this.rooms.set(roomName, room);

    // Send join command
    this.subscription!.push(JSON.stringify({
      type: 'join',
      room: roomName,
      memberId: member.id,
      metadata: member.info,
    }));

    logger.info(`Joined room '${roomName}' as ${member.id}`);
    return room;
  }

  /**
   * Leave a specific room.
   */
  leave(roomName: string): void {
    const room = this.rooms.get(roomName);
    if (room) {
      room.leave();
      this.rooms.delete(roomName);
    }
  }

  /**
   * Leave all rooms and close the connection.
   */
  async leaveAll(): Promise<void> {
    for (const room of this.rooms.values()) {
      room.leave();
    }
    this.rooms.clear();
    this.left++;
    if (this.subscription) {
      const subscription = this.subscription;
      this.subscription = null;
      this.settle?.('the rooms were left');
      await subscription.close();
    }
  }

  /**
   * Get a room handle by name.
   */
  room(name: string): RoomHandle | undefined {
    return this.rooms.get(name);
  }

  /**
   * Get all joined room names.
   */
  joinedRooms(): string[] {
    return Array.from(this.rooms.keys());
  }

  private async connect(): Promise<void> {
    let transport: TransportType | undefined = this.baseRequest.transport;
    let settled = false;
    const left = this.left;
    const identified = new Promise<string | null>((resolve) => {
      this.settle = (failure) => {
        settled = true;
        resolve(failure);
      };
    });
    const settle = this.settle!;
    let opened: Subscription | undefined;
    // Not on any message: a server may write padding before it says who the client is.
    const identify = () => {
      if (opened && opened.uuid !== '0') settle(null);
    };

    const subscription = await this.atmosphere.subscribe(this.baseRequest, {
      open: identify,
      message: (response) => {
        identify();
        this.handleMessage(response.responseBody as unknown as string);
      },
      close: () => {
        if (!this.baseRequest.reconnect) settle('The connection closed');
      },
      error: (error) => {
        if (!settled && !error.willRetry) settle(error.message);
        for (const room of this.rooms.values()) {
          room.handlers.error?.(error);
        }
      },
      transportFailure: () => {
        transport = this.baseRequest.fallbackTransport;
      },
      failureToReconnect: () => settle('The connection could not be re-established'),
    });
    opened = subscription;
    if (this.left !== left) {
      await subscription.close();
      throw new Error('Cannot join a room: the rooms were left');
    }
    this.subscription = subscription;

    // Everything but a WebSocket sends with a POST of its own, which the server
    // matches to the connection by tracking id. subscribe() can resolve before
    // the server gave one: a join sent then would name no connection.
    if (transport !== 'websocket' && transport !== 'webtransport' && subscription.uuid === '0') {
      if (this.baseRequest.enableProtocol) {
        const failure = await identified;
        if (failure !== null) {
          if (this.subscription === subscription) {
            this.subscription = null;
            await subscription.close();
          }
          throw new Error(`Cannot join a room: ${failure}`);
        }
      } else if (transport) {
        logger.warn(`Rooms over ${transport} need enableProtocol: true, the server cannot tell who joins`);
      }
    }
  }

  private handleMessage(raw: string): void {
    let msg: ServerMessage;
    try {
      msg = typeof raw === 'string' ? JSON.parse(raw) : raw;
    } catch {
      logger.warn('Failed to parse room message:', raw);
      return;
    }

    const room = this.rooms.get(msg.room);
    if (!room) {
      logger.debug(`Message for unknown room '${msg.room}', ignoring`);
      return;
    }

    room.handleIncoming(msg);
  }
}

/**
 * What the server's `RoomProtocolCodec` writes. The {@link RoomMessage} shapes,
 * which an application may broadcast itself, are read too.
 */
interface ServerMessage extends Omit<RoomMessage, 'type'> {
  readonly type: RoomMessage['type'] | 'join_ack' | 'message' | 'error';
  readonly members?: ServerMember[];
  readonly action?: 'join' | 'leave';
  readonly memberId?: string;
  readonly metadata?: Record<string, unknown>;
  readonly from?: string;
  readonly typing?: boolean;
}

interface ServerMember {
  readonly id: string;
  readonly metadata?: Record<string, unknown>;
}

function toMember(id: string, metadata?: Record<string, unknown>): RoomMember {
  return metadata && Object.keys(metadata).length > 0 ? { id, info: metadata } : { id };
}

/**
 * Internal managed room that tracks members and dispatches events.
 */
class ManagedRoom implements RoomHandle {
  readonly name: string;
  readonly handlers: RoomHandlers;
  private _members = new Map<string, RoomMember>();
  private localMember: RoomMember;
  private subscription: Subscription;
  private _left = false;

  constructor(
    name: string,
    localMember: RoomMember,
    handlers: RoomHandlers,
    subscription: Subscription,
  ) {
    this.name = name;
    this.localMember = localMember;
    this.handlers = handlers;
    this.subscription = subscription;

    // Add self to members
    this._members.set(localMember.id, localMember);
  }

  get members(): ReadonlyMap<string, RoomMember> {
    return this._members;
  }

  broadcast(data: unknown): void {
    if (this._left) throw new Error(`Already left room '${this.name}'`);
    this.subscription.push(JSON.stringify({ type: 'broadcast', room: this.name, data }));
  }

  sendTo(memberId: string, data: unknown): void {
    if (this._left) throw new Error(`Already left room '${this.name}'`);
    this.subscription.push(JSON.stringify({
      type: 'direct',
      room: this.name,
      targetId: memberId,
      data,
    }));
  }

  setTyping(typing: boolean): void {
    if (this._left) throw new Error(`Already left room '${this.name}'`);
    this.subscription.push(JSON.stringify({
      type: 'typing',
      room: this.name,
      typing,
    }));
  }

  leave(): void {
    if (this._left) return;
    this._left = true;
    this.subscription.push(JSON.stringify({ type: 'leave', room: this.name }));
    this._members.delete(this.localMember.id);
    logger.info(`Left room '${this.name}'`);
  }

  /**
   * Handle an incoming room protocol message.
   */
  handleIncoming(msg: ServerMessage): void {
    switch (msg.type) {
      case 'presence': {
        // A member that joined without an id has none to tell.
        const member = msg.member ?? (msg.memberId ? toMember(msg.memberId, msg.metadata) : null);
        if (!member) break;
        const event: PresenceEvent = {
          type: (msg.action ?? msg.data) === 'leave' ? 'leave' : 'join',
          room: this.name,
          member,
          timestamp: Date.now(),
        };
        if (event.type === 'join') {
          this._members.set(member.id, member);
          this.handlers.join?.(event);
        } else {
          this._members.delete(member.id);
          this.handlers.leave?.(event);
        }
        break;
      }
      case 'message':
      case 'broadcast':
      case 'direct': {
        const sender: RoomMember = msg.member
          ?? (msg.from ? this._members.get(msg.from) ?? { id: msg.from } : { id: 'unknown' });
        this.handlers.message?.(msg.data, sender);
        break;
      }
      case 'typing': {
        const typingEvent: TypingEvent = {
          room: this.name,
          memberId: msg.memberId ?? null,
          typing: msg.typing ?? true,
          timestamp: Date.now(),
        };
        this.handlers.typing?.(typingEvent);
        break;
      }
      case 'join_ack': {
        for (const m of msg.members ?? []) {
          this._members.set(m.id, toMember(m.id, m.metadata));
        }
        this.handlers.joined?.(this.name, Array.from(this._members.values()));
        break;
      }
      case 'error': {
        this.handlers.error?.(new Error(String(msg.data)));
        break;
      }
      case 'join': {
        // Server confirms join with member list
        if (Array.isArray(msg.data)) {
          for (const m of msg.data as RoomMember[]) {
            this._members.set(m.id, m);
          }
        }
        this.handlers.joined?.(this.name, Array.from(this._members.values()));
        break;
      }
      default:
        logger.debug(`Unknown room message type: ${msg.type}`);
    }
  }
}
