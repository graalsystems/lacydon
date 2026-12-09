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

describe('analyseur SSE (grammaire W3C)', () => {
  it('lit le flux tel que l’émet AgentHandler : commentaires ignorés, id, event, data', () => {
    const messages = collect([
      ': connected\n\n',
      'id: evt_1\nevent: agent-call\ndata: {"id":"evt_1","outcome":"allowed"}\n\n',
      ': keep-alive\n\n',
    ]);
    expect(messages).toEqual([
      { id: 'evt_1', event: 'agent-call', data: '{"id":"evt_1","outcome":"allowed"}' },
    ]);
  });

  it('recolle une ligne, un événement et un CRLF coupés entre deux morceaux réseau', () => {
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

  it('joint plusieurs lignes data par LF, retire UN espace, garde le dernier id', () => {
    const messages = collect(['id: 7\ndata:  deux espaces\ndata:sans\n\n', 'data: suivant\n\n']);
    expect(messages).toEqual([
      { id: '7', event: 'message', data: ' deux espaces\nsans' },
      { id: '7', event: 'message', data: 'suivant' },
    ]);
  });

  it('un événement sans data n’est pas émis ; un morceau sans fin d’événement attend la suite', () => {
    expect(collect(['event: agent-call\n\n'])).toEqual([]);
    expect(collect(['data: en cours'])).toEqual([]);
  });

  it('toAgentEvent : seulement `agent-call`, JSON objet, jamais d’exception', () => {
    expect(toAgentEvent({ event: 'agent-call', data: '{"path":"/x"}', id: 'e1' })).toEqual({
      path: '/x',
      id: 'e1',
    });
    expect(toAgentEvent({ event: 'agent-call', data: 'pas du json' })).toBeUndefined();
    expect(toAgentEvent({ event: 'agent-call', data: '[1]' })).toBeUndefined();
    expect(toAgentEvent({ event: 'message', data: '{}' })).toBeUndefined();
  });
});

describe('lecture du flux par fetch', () => {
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

  it('pose Authorization et X-Tenant (EventSource ne le peut pas) et rend chaque agent-call', async () => {
    setAccessToken('jeton-de-test');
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
    expect(headers.get('Authorization')).toBe('Bearer jeton-de-test');
    expect(headers.get('X-Tenant')).toBe('energie-demo');
    expect(headers.get('Accept')).toBe('text/event-stream');
    expect(opened).toHaveBeenCalledOnce();
    expect(events).toEqual([{ id: 'e1', method: 'GET' }]);
  });

  it('un refus (403) lève une ApiError, et c’est un refus définitif : pas de reconnexion', async () => {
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

  it('le flux du mock MSW est un SSE que le même analyseur lit (événements agent-call)', async () => {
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

describe('fil fusionné et reconnexion', () => {
  it('sans doublon, du plus récent au plus ancien, borné', () => {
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

  it('délais de reconnexion : 2 s, 4 s, 8 s… plafonnés à 30 s', () => {
    expect([0, 1, 2, 3, 4, 10].map(reconnectDelay)).toEqual([2_000, 4_000, 8_000, 16_000, 30_000, 30_000]);
  });
});
