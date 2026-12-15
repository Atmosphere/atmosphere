import { test, expect } from '@playwright/test';
import { startAiTestServer, type AiTestServer } from './fixtures/ai-test-server';
import { AiWsClient, type StreamingEvent } from './helpers/ai-ws-client';

/**
 * A @Prompt body asks the person a typed question through its HumanDesk
 * (HumanInputTestEndpoint): the client sees human-input-required, answers on
 * its own connection with /__approval/<id>/respond <json> or declines with
 * /__approval/<id>/deny <reason>, and the turn streams what it did with the
 * answer. A malformed answer is refused with a recoverable error frame that
 * names the question, which keeps waiting.
 */
const PORT = 8116;
const PATH = '/ai/human-input';
/** ParkedHumanInputTestEndpoint: a 60s question on a 5s turn, so its durable run parks. */
const PARKED_PATH = '/ai/human-input-parked';
/** What that endpoint sends before it asks. */
const PREFACE = 'Checking where to publish. ';
let server: AiTestServer;

test.beforeAll(async () => {
  server = await startAiTestServer(PORT);
});

test.afterAll(async () => {
  await server?.stop();
});

async function until<T>(read: () => T | undefined, what: string, timeoutMs = 10_000): Promise<T> {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    const value = read();
    if (value !== undefined) return value;
    await new Promise(r => setTimeout(r, 100));
  }
  throw new Error(`${what} not received within ${timeoutMs}ms`);
}

async function question(client: AiWsClient): Promise<Record<string, unknown>> {
  return until(() => client.aiEventData('human-input-required'), 'human-input-required');
}

/** The turn's own text: its streaming-text frames on the session that asked. */
function turnText(client: AiWsClient, sessionId: string): string {
  return client.tokensForSession(sessionId).join('');
}

function sessionOf(client: AiWsClient): string {
  const asked = client.aiEvents('human-input-required')[0];
  expect(asked?.sessionId).toBeTruthy();
  return asked!.sessionId!;
}

async function completed(client: AiWsClient, sessionId: string): Promise<void> {
  await until(() => client.events.find(e => e.type === 'complete' && e.sessionId === sessionId),
    'the turn\'s complete frame', 15_000);
}

test.describe('HumanDesk question on an @AiEndpoint', () => {

  test('@smoke answering with JSON resumes the turn with the typed answer', async () => {
    const client = new AiWsClient(server.wsUrl, PATH);
    try {
      await client.connect();
      client.sendResilient('launch post');

      const asked = await question(client);
      const requestId = asked.requestId as string;
      expect(requestId).toMatch(/^hin_[A-Za-z0-9]+$/);
      expect(asked.questionKey).toBe('plan');
      expect(asked.prompt).toBe('Where should "launch post" be published?');
      expect(asked.context).toEqual({ post: 'launch post' });
      expect(asked.expiresIn as number).toBeGreaterThan(0);
      const schema = JSON.parse(asked.jsonSchema as string) as Record<string, unknown>;
      expect(schema.type).toBe('object');
      const properties = schema.properties as Record<string, Record<string, unknown>>;
      expect(properties.channel.type).toBe('string');
      expect(properties.publish.type).toBe('boolean');

      const sessionId = sessionOf(client);
      client.send(`/__approval/${requestId}/respond ${JSON.stringify({ channel: '#launch', publish: true })}`);

      await completed(client, sessionId);
      expect(turnText(client, sessionId)).toContain('publishing to #launch');
      expect(client.events.filter(e => e.type === 'error')).toEqual([]);
    } finally {
      client.close();
    }
  });

  test('declining with a reason resumes the turn with the reason', async () => {
    const client = new AiWsClient(server.wsUrl, PATH);
    try {
      await client.connect();
      client.sendResilient('pricing page');

      const requestId = (await question(client)).requestId as string;
      const sessionId = sessionOf(client);
      client.send(`/__approval/${requestId}/deny legal has not reviewed it`);

      await completed(client, sessionId);
      expect(turnText(client, sessionId)).toContain('not publishing: legal has not reviewed it');
    } finally {
      client.close();
    }
  });

  test('a malformed answer is refused with a recoverable error and the question keeps waiting', async () => {
    const client = new AiWsClient(server.wsUrl, PATH);
    try {
      await client.connect();
      client.sendResilient('release notes');

      const requestId = (await question(client)).requestId as string;
      const sessionId = sessionOf(client);
      client.send(`/__approval/${requestId}/respond {"channel": 42`);

      const refusal = await until(
        () => client.events.find(e => e.type === 'error'
          && (e as StreamingEvent & { requestId?: string }).requestId === requestId),
        'the refusal frame') as StreamingEvent & { code?: string; requestId?: string; recoverable?: boolean };
      expect(refusal.code).toBe('MALFORMED');
      expect(refusal.recoverable).toBe(true);
      expect(refusal.sessionId).not.toBe(sessionId);
      // The turn that asked has not ended.
      expect(client.events.some(e => e.sessionId === sessionId && (e.type === 'complete' || e.type === 'error')))
        .toBe(false);

      client.send(`/__approval/${requestId}/respond ${JSON.stringify({ channel: '#changelog', publish: false })}`);

      await completed(client, sessionId);
      expect(turnText(client, sessionId)).toContain('keeping it as a draft for #changelog');
    } finally {
      client.close();
    }
  });
});

/**
 * A question that outlives its turn parks the durable run (AiFeatureTestServer
 * turns durable runs on, over the SQLite journal, with park timers): the client
 * gets the question, then the `ai.run.parked` metadata frame, and no terminal
 * frame, not even past the endpoint's 5 second timeout. The client leaves; a
 * new connection of the same principal (TestPrincipalInterceptor's
 * X-Test-Principal header) reattaches with the run id (X-Atmosphere-Run-Id),
 * is replayed the question, answers it, and receives the woken run's reply.
 */
test.describe('HumanDesk question that outlives its turn', () => {

  test('the run parks, a reattached connection answers it, and the woken run replies', async () => {
    test.setTimeout(60_000);
    const principal = { 'X-Test-Principal': 'alice' };
    const first = new AiWsClient(server.wsUrl, PARKED_PATH, principal);
    let second: AiWsClient | undefined;
    try {
      await first.connect();
      first.sendResilient('launch post');

      const asked = await question(first);
      const requestId = asked.requestId as string;
      expect(requestId).toMatch(/^hin_[A-Za-z0-9]+$/);
      const parked = await first.waitForMetadata('ai.run.parked') as { requestId?: string; expiresAt?: string };
      expect(parked.requestId).toBe(requestId);
      // The park carries the question's own deadline, 60s out, past the 5s turn.
      const expiresAt = Date.parse(parked.expiresAt ?? '');
      expect(expiresAt - Date.now()).toBeGreaterThan(30_000);
      const runId = await first.waitForMetadata('X-Atmosphere-Run-Id') as string;
      expect(runId).toBeTruthy();

      // Past the endpoint's timeout: a parked run gets no timeout frame, no end.
      await new Promise(r => setTimeout(r, 7_000));
      expect(first.events.filter(e => e.type === 'complete' || e.type === 'error')).toEqual([]);
      first.close();

      second = new AiWsClient(server.wsUrl, PARKED_PATH, { ...principal, 'X-Atmosphere-Run-Id': runId });
      await second.connect();
      // The reattach replays the run, the question it is parked on included.
      const replayed = await question(second);
      expect(replayed.requestId).toBe(requestId);
      expect(second.fullResponse).toContain(PREFACE);

      second.send(`/__approval/${requestId}/respond ${JSON.stringify({ channel: '#launch', publish: true })}`);

      await until(() => second!.fullResponse.includes('publishing to #launch') ? true : undefined,
        'the woken run\'s reply', 20_000);
      await second.waitForDone(20_000);
      // The connection follows the woken run once: its reply and its end are written once.
      expect(second.fullResponse.split('publishing to #launch').length - 1).toBe(1);
      expect(second.events.filter(e => e.type === 'complete').length).toBe(1);
      // Neither a refusal of the answer nor an error of the run.
      expect(second.events.filter(e => e.type === 'error')).toEqual([]);
    } finally {
      first.close();
      second?.close();
    }
  });
});
