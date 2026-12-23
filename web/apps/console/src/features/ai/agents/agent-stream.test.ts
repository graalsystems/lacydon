// SPDX-License-Identifier: Apache-2.0
import { ApiError, setAccessToken, setCurrentTenant } from '@graal/api';
import { getResponse } from 'msw';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { aiHandlers, agentStreamTiming } from '@/mocks/ai-handlers';
import { resetAiDb } from '@/mocks/ai-db';
import { parseSseBody } from '@/mocks/handlers.contract.ai';
import {
  createSseParser,
  isTerminalStreamError,
  mergeEvents,
  readAgentStream,
  reconnectDelay,
  toAgentEvent,
  type SseMessage,
} from './agent-stream';

const collect = (chunks: string[]) => {
  const messages: SseMessage[] = [];
  const parse = createSseParser((message) => messages.push(message));
  for (const chunk of chunks) parse(chunk);
  return messages;
};

describe('SSE parser (W3C grammar)', () => {
  it('reads the stream as AgentHandler emits it: comments ignored, id, event, data', () => {
    const messages = collect([
      ': connected\n\n',
      'id: evt_1\nevent: agent-call\ndata: {"id":"evt_1","outcome":"allowed"}\n\n',
      ': keep-alive\n\n',
    ]);
    expect(messages).toEqual([
      { id: 'evt_1', event: 'agent-call', data: '{"id":"evt_1","outcome":"allowed"}' },
    ]);
  });

  it('glues back a line, an event and a CRLF split between two network chunks', () => {
    const messages = collect([
      'event: agent-c',
      'all\r',
      '\ndata: {"id":',
      '"a"}\r\n\r',
      '\n',
      'data: x\n\n',
    ]);
    expect(messages).toEqual([
      { event: 'agent-call', data: '{"id":"a"}' },
      { event: 'message', data: 'x' },
    ]);
  });

  it('joins several data lines with LF, removes ONE space, keeps the last id', () => {
    const messages = collect(['id: 7\ndata:  deux espaces\ndata:sans\n\n', 'data: next\n\n']);
    expect(messages).toEqual([
      { id: '7', event: 'message', data: ' deux espaces\nsans' },
      { id: '7', event: 'message', data: 'next' },
    ]);
  });

  it('an event without data is not emitted; a chunk without an end of event waits for the rest', () => {
    expect(collect(['event: agent-call\n\n'])).toEqual([]);
    expect(collect(['data: en cours'])).toEqual([]);
  });

  it('toAgentEvent: only `agent-call`, JSON object, never an exception', () => {
    expect(toAgentEvent({ event: 'agent-call', data: '{"path":"/x"}', id: 'e1' })).toEqual({
      path: '/x',
      id: 'e1',
    });
    expect(toAgentEvent({ event: 'agent-call', data: 'not json' })).toBeUndefined();
    expect(toAgentEvent({ event: 'agent-call', data: '[1]' })).toBeUndefined();
    expect(toAgentEvent({ event: 'message', data: '{}' })).toBeUndefined();
  });
});

describe('reading the stream through fetch', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    setAccessToken(null);
    setCurrentTenant('');
    agentStreamTiming.intervalMs = 4_000;
    agentStreamTiming.closeAfterMs = 45_000;
  });

  const stream = (chunks: string[]) =>
    new ReadableStream<Uint8Array>({
      start(controller) {
        const encoder = new TextEncoder();
        for (const chunk of chunks) controller.enqueue(encoder.encode(chunk));
        controller.close();
      },
    });

  it('sets Authorization and X-Tenant (EventSource cannot) and returns each agent-call', async () => {
    setAccessToken('test-token');
    setCurrentTenant('energie-demo');
    const fetchImpl = vi.fn(
      async () =>
        new Response(stream([': connected\n\n', 'event: agent-call\ndata: {"id":"e1","method":"GET"}\n\n']), {
          status: 200,
          headers: { 'Content-Type': 'text/event-stream' },
        }),
    );
    const events: unknown[] = [];
    const opened = vi.fn();
    await readAgentStream({
      projectId: 'prj_conso',
      signal: new AbortController().signal,
      onOpen: opened,
      onEvent: (event) => events.push(event),
      fetchImpl: fetchImpl as unknown as typeof fetch,
    });
    const [url, init] = fetchImpl.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe('/api/v1/agent-activity/stream?project_id=prj_conso');
    const headers = new Headers(init.headers);
    expect(headers.get('Authorization')).toBe('Bearer test-token');
    expect(headers.get('X-Tenant')).toBe('energie-demo');
    expect(headers.get('Accept')).toBe('text/event-stream');
    expect(opened).toHaveBeenCalledOnce();
    expect(events).toEqual([{ id: 'e1', method: 'GET' }]);
  });

  it('a refusal (403) throws an ApiError, and it is a definitive refusal: no reconnection', async () => {
    const fetchImpl = vi.fn(
      async () =>
        new Response(JSON.stringify({ code: 'UNAUTHORIZED', message: 'no' }), {
          status: 403,
          headers: { 'Content-Type': 'application/json' },
        }),
    );
    const failure = await readAgentStream({
      projectId: undefined,
      signal: new AbortController().signal,
      onEvent: () => undefined,
      fetchImpl: fetchImpl as unknown as typeof fetch,
    }).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(ApiError);
    expect((failure as ApiError).code).toBe('UNAUTHORIZED');
    expect(isTerminalStreamError(failure)).toBe(true);
    expect(isTerminalStreamError(new ApiError(503, {}))).toBe(false);
    expect(isTerminalStreamError(new TypeError('network'))).toBe(false);
  });

  it('the MSW mock stream is an SSE that the same parser reads (agent-call events)', async () => {
    resetAiDb();
    agentStreamTiming.intervalMs = 0;
    agentStreamTiming.closeAfterMs = 0;
    const response = await getResponse(
      aiHandlers(),
      new Request(`${window.location.origin}/api/v1/agent-activity/stream?project_id=prj_conso`, {
        headers: { Accept: 'text/event-stream' },
      }),
    );
    expect(response?.headers.get('Content-Type')).toBe('text/event-stream');
    const events = parseSseBody(await response!.text());
    expect(events).toHaveLength(agentStreamTiming.events);
    expect(events.every((event) => event?.project_id === 'prj_conso' && event.id)).toBe(true);
  });
});

describe('merged feed and reconnection', () => {
  it('without duplicates, newest to oldest, bounded', () => {
    const merged = mergeEvents(
      [{ id: 'b', created: '2026-10-10T10:02:00Z' }],
      [
        { id: 'a', created: '2026-10-10T10:01:00Z' },
        { id: 'b', created: '2026-10-10T10:02:00Z' },
        { id: 'c', created: '2026-10-10T10:03:00Z' },
      ],
      2,
    );
    expect(merged.map((event) => event.id)).toEqual(['c', 'b']);
  });

  it('reconnection delays: 2 s, 4 s, 8 s… capped at 30 s', () => {
    expect([0, 1, 2, 3, 4, 10].map(reconnectDelay)).toEqual([2_000, 4_000, 8_000, 16_000, 30_000, 30_000]);
  });
});
