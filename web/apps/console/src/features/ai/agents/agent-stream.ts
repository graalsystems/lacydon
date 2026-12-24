// SPDX-License-Identifier: Apache-2.0
import { runtimeEnv } from '@/lib/env';
import { createSseParser, isTerminalStreamError, openSse, reconnectDelay, type SseMessage } from '@/lib/sse';
import type { AgentEvent } from './agents-api';

export { createSseParser, isTerminalStreamError, reconnectDelay, type SseMessage };

/**
 * Live feed of agent calls: `GET /agent-activity/stream` (SSE, `agent-call` events,
 * one `AgentEvent` JSON per call; comments `: connected` then `: keep-alive` every 20 s,
 * `AgentHandler#stream`). Reading and splitting: `@/lib/sse`.
 */

/** A readable `agent-call`, or `undefined` (invalid JSON, other event) — never an exception. */
export function toAgentEvent(message: SseMessage): AgentEvent | undefined {
  if (message.event !== 'agent-call') return undefined;
  try {
    const parsed: unknown = JSON.parse(message.data);
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) return undefined;
    const event = parsed as AgentEvent;
    return event.id ? event : { ...event, id: message.id };
  } catch {
    return undefined;
  }
}

export const streamUrl = (projectId: string | undefined) => {
  const base = runtimeEnv().apiUrl.replace(/\/+$/u, '');
  return `${base}/agent-activity/stream${projectId ? `?project_id=${encodeURIComponent(projectId)}` : ''}`;
};

/**
 * Opens the stream and returns WHEN IT CLOSES (normal end: the server cut it). Throws an
 * `ApiError` if the response is not a 2xx (403 without permission, 501 feature switched off…), and the
 * abort error when `signal` is triggered.
 */
export function readAgentStream({
  projectId,
  signal,
  onOpen,
  onEvent,
  fetchImpl = fetch,
}: {
  projectId: string | undefined;
  signal: AbortSignal;
  onOpen?: () => void;
  onEvent: (event: AgentEvent) => void;
  fetchImpl?: typeof fetch;
}): Promise<void> {
  return openSse({
    url: streamUrl(projectId),
    signal,
    ...(onOpen ? { onOpen } : {}),
    onMessage: (message) => {
      const event = toAgentEvent(message);
      if (event) onEvent(event);
    },
    fetchImpl,
  });
}

/** Feed merge: no duplicates (by `id`), newest to oldest, at most `limit`. */
export function mergeEvents(
  live: readonly AgentEvent[],
  polled: readonly AgentEvent[],
  limit = 100,
): AgentEvent[] {
  const seen = new Set<string>();
  const out: AgentEvent[] = [];
  for (const event of [...live, ...polled]) {
    const key = event.id ?? `${event.created ?? ''}|${event.method ?? ''}|${event.path ?? ''}`;
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(event);
  }
  return out.sort((a, b) => (b.created ?? '').localeCompare(a.created ?? '')).slice(0, limit);
}
