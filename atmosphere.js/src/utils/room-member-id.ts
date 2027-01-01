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

/**
 * The id a room shows a member by, computed from the member's own tracking id
 * (`Subscription.uuid`): the first 128 bits of
 * `SHA-256("atmosphere.room.member:" + trackingId)`, in lowercase hex — the
 * server's `org.atmosphere.ai.RoomMemberIds.of`. A room never broadcasts a
 * tracking id (a capability: a close message naming it closes that
 * connection); it names members by this id, which cannot be turned back into
 * the tracking id. A client compares the `from` of a room's `prompt` frame with
 * its own id to tell its own prompt from another member's.
 *
 * Synchronous and dependency-free, so it works outside a secure context, where
 * `crypto.subtle` is missing.
 *
 * @returns 32 lowercase hex characters, or `''` for an empty or unknown (`'0'`) tracking id
 */
export function roomMemberId(trackingId: string | null | undefined): string {
  if (!trackingId || trackingId === '0') return '';
  const digest = sha256(utf8('atmosphere.room.member:' + trackingId));
  let hex = '';
  for (let i = 0; i < 16; i++) {
    hex += digest[i].toString(16).padStart(2, '0');
  }
  return hex;
}

function utf8(text: string): Uint8Array {
  return new TextEncoder().encode(text);
}

/**
 * The first 32 bits of the fractional part of the `root`-th root of the first
 * `count` primes: how FIPS 180-4 defines SHA-256's constants. Computed, they
 * take a tenth of the room their table does in every bundle; a double holds
 * them with 17 bits to spare.
 */
function primeRoots(count: number, root: number): Uint32Array {
  const out = new Uint32Array(count);
  for (let found = 0, n = 2; found < count; n++) {
    let d = 2;
    while (n % d) d++;
    if (d === n) out[found++] = (Math.pow(n, 1 / root) % 1) * 0x100000000;
  }
  return out;
}

const K = /* @__PURE__ */ primeRoots(64, 3);

/** SHA-256 (FIPS 180-4) of `data`. */
function sha256(data: Uint8Array): Uint8Array {
  const bitLength = data.length * 8;
  const padded = new Uint8Array(((data.length + 9 + 63) >> 6) << 6);
  padded.set(data);
  padded[data.length] = 0x80;
  const view = new DataView(padded.buffer);
  view.setUint32(padded.length - 8, Math.floor(bitLength / 0x100000000));
  view.setUint32(padded.length - 4, bitLength >>> 0);

  const h = primeRoots(8, 2);
  const w = new Uint32Array(64);
  const rotr = (x: number, n: number) => (x >>> n) | (x << (32 - n));
  for (let offset = 0; offset < padded.length; offset += 64) {
    for (let i = 0; i < 16; i++) w[i] = view.getUint32(offset + i * 4);
    for (let i = 16; i < 64; i++) {
      const s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >>> 3);
      const s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >>> 10);
      w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
    }
    let a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], k = h[7];
    for (let i = 0; i < 64; i++) {
      const t1 = (k + (rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)) + ((e & f) ^ (~e & g)) + K[i] + w[i]) >>> 0;
      const t2 = ((rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)) + ((a & b) ^ (a & c) ^ (b & c))) >>> 0;
      k = g; g = f; f = e; e = (d + t1) >>> 0;
      d = c; c = b; b = a; a = (t1 + t2) >>> 0;
    }
    h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += k;
  }
  const out = new Uint8Array(32);
  const outView = new DataView(out.buffer);
  for (let i = 0; i < 8; i++) outView.setUint32(i * 4, h[i]);
  return out;
}
