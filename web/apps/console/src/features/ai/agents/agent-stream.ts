// SPDX-License-Identifier: Apache-2.0
import { runtimeEnv } from '@/lib/env';
import { createSseParser, isTerminalStreamError, openSse, reconnectDelay, type SseMessage } from '@/lib/sse';
import type { AgentEvent } from './agents-api';

export { createSseParser, isTerminalStreamError, reconnectDelay, type SseMessage };

/**
 * Fil des appels d'agents en direct : `GET /agent-activity/stream` (SSE, événements `agent-call`,
 * un JSON d'`AgentEvent` par appel ; commentaires `: connected` puis `: keep-alive` toutes les 20 s,
 * `AgentHandler#stream`). Lecture et découpage : `@/lib/sse`.
 */

/** Un `agent-call` lisible, ou `undefined` (JSON invalide, autre événement) — jamais une exception. */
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
 * Ouvre le flux et rend la main QUAND IL SE FERME (fin normale : le serveur a coupé). Lève une
 * `ApiError` si la réponse n'est pas un 2xx (403 sans droit, 501 fonction coupée…), et l'erreur
 * d'annulation quand `signal` est déclenché.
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

/** Fusion du fil : sans doublon (par `id`), du plus récent au plus ancien, `limit` au plus. */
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
