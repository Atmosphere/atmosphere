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

import type { HumanInputError, HumanInputQuestion, RunParked, StreamingMessage } from './types';

/** The key of the metadata frame telling the client its run parked on a question. */
export const RUN_PARKED_KEY = 'ai.run.parked';

/** A question id the server mints: `hin_` and letters or digits. */
const REQUEST_ID = /^hin_[A-Za-z0-9]+$/;

/** Whether `requestId` is a question id the server could have minted. */
export function isHumanInputRequestId(requestId: unknown): requestId is string {
  return typeof requestId === 'string' && REQUEST_ID.test(requestId);
}

function checkedRequestId(requestId: string): string {
  if (!isHumanInputRequestId(requestId)) {
    throw new Error(`Not a human-input request id: ${String(requestId)}`);
  }
  return requestId;
}

/** The control frame answering question `requestId` with `value`, sent as JSON. */
export function humanInputAnswer(requestId: string, value: unknown): string {
  const id = checkedRequestId(requestId);
  let json: string | undefined;
  try {
    // undefined, a function or a symbol serializes to undefined; a BigInt throws.
    json = JSON.stringify(value);
  } catch (e) {
    throw new Error(`A human-input answer must be JSON-serializable: ${(e as Error).message}`);
  }
  if (json === undefined) {
    throw new Error('A human-input answer needs a value that JSON can carry');
  }
  return `/__approval/${id}/respond ${json}`;
}

/** The control frame declining question `requestId`, with `reason` when there is one. */
export function humanInputDecline(requestId: string, reason?: string): string {
  const id = checkedRequestId(requestId);
  // One line: a reason rides on a control frame.
  const why = reason?.replace(/\s+/g, ' ').trim();
  return why ? `/__approval/${id}/deny ${why}` : `/__approval/${id}/deny`;
}

/**
 * The question of a `human-input-required` AiEvent's `data`, or `null` when it
 * carries no usable request id. The server sends the answer's schema as a JSON
 * string; it is parsed here (`null` when it does not parse to an object).
 */
export function parseHumanInputQuestion(data: Record<string, unknown>): HumanInputQuestion | null {
  if (!isHumanInputRequestId(data.requestId)) return null;
  return {
    requestId: data.requestId,
    questionKey: typeof data.questionKey === 'string' ? data.questionKey : '',
    prompt: typeof data.prompt === 'string' ? data.prompt : '',
    jsonSchema: parseSchema(data.jsonSchema),
    context: isRecord(data.context) ? data.context : {},
    expiresIn: typeof data.expiresIn === 'number' ? data.expiresIn : 0,
  };
}

/**
 * The refusal an `error` frame carries for an answer to a question
 * (`{"type":"error","code":...,"requestId":"hin_…","recoverable":true}`), or
 * `null` for any other frame.
 */
export function parseHumanInputError(msg: StreamingMessage): HumanInputError | null {
  if (msg.type !== 'error' || msg.event || msg.recoverable !== true) return null;
  if (!isHumanInputRequestId(msg.requestId) || typeof msg.code !== 'string') return null;
  return {
    requestId: msg.requestId,
    code: msg.code,
    message: msg.data ?? msg.code,
    // Nothing was recorded: the same answer can go again.
    retry: msg.code === 'BUSY',
    // The question ended elsewhere: no answer reaches it any more.
    ended: msg.code === 'ALREADY_ANSWERED',
  };
}

/**
 * The parked run an `ai.run.parked` metadata frame's value names
 * (`{"requestId":"hin_…","expiresAt":"<ISO-8601>"}`), or `null` when it names
 * no usable question.
 */
export function parseRunParked(value: unknown): RunParked | null {
  if (!isRecord(value) || !isHumanInputRequestId(value.requestId)) return null;
  return {
    requestId: value.requestId,
    expiresAt: typeof value.expiresAt === 'string' && value.expiresAt ? value.expiresAt : null,
  };
}

function parseSchema(schema: unknown): Record<string, unknown> | null {
  if (isRecord(schema)) return schema;
  if (typeof schema !== 'string') return null;
  try {
    const parsed: unknown = JSON.parse(schema);
    return isRecord(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}
