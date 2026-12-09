// SPDX-License-Identifier: Apache-2.0
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useMemo, useState } from 'react';
import { agentActivityQuery, agentKeys, type AgentEvent } from './agents-api';
import { isTerminalStreamError, mergeEvents, readAgentStream, reconnectDelay } from './agent-stream';

/**
 * `connecting` : premier essai du flux · `live` : flux ouvert · `polling` : flux tombé (ou refusé),
 * la liste est relue toutes les 5 s en attendant la reconnexion.
 */
export type FeedMode = 'connecting' | 'live' | 'polling';

/** Intervalle de relecture de la liste quand le flux SSE ne tient pas. */
export const POLL_INTERVAL_MS = 5_000;
const LIMIT = 50;

/**
 * Fil d'activité des agents d'un projet : la liste (`GET /agent-activity`) pour l'historique, le
 * flux SSE pour le direct. Le flux tombé ne vide pas l'écran : on bascule sur la liste interrogée
 * toutes les 5 s et on retente le flux (2 s, 4 s… 30 s). Un refus définitif (403, 501) arrête les
 * reconnexions ; la liste, elle, porte alors l'état (accès refusé, fonction indisponible).
 */
export function useAgentFeed(tenantId: string, projectId: string | undefined) {
  const queryClient = useQueryClient();
  const [mode, setMode] = useState<FeedMode>('connecting');
  const [live, setLive] = useState<AgentEvent[]>([]);
  const filter = useMemo(() => ({ projectId, limit: LIMIT }), [projectId]);
  const list = useQuery({
    ...agentActivityQuery(tenantId, filter),
    refetchInterval: mode === 'polling' ? POLL_INTERVAL_MS : false,
  });

  useEffect(() => {
    const controller = new AbortController();
    let attempt = 0;
    let timer: number | undefined;

    const connect = () => {
      if (controller.signal.aborted) return;
      readAgentStream({
        projectId,
        signal: controller.signal,
        onOpen: () => {
          attempt = 0;
          setMode('live');
          // Ce qui s'est passé pendant la coupure : relu une fois, puis le flux prend le relais.
          void queryClient.invalidateQueries({ queryKey: agentKeys.activity(tenantId, filter) });
        },
        onEvent: (event) => setLive((current) => mergeEvents([event], current, LIMIT)),
      }).then(
        () => retry(),
        (error: unknown) => {
          if (controller.signal.aborted) return;
          if (isTerminalStreamError(error)) {
            setMode('polling');
            return;
          }
          retry();
        },
      );
    };

    const retry = () => {
      if (controller.signal.aborted) return;
      setMode('polling');
      timer = window.setTimeout(connect, reconnectDelay(attempt));
      attempt += 1;
    };

    connect();
    return () => {
      controller.abort();
      if (timer !== undefined) window.clearTimeout(timer);
    };
  }, [tenantId, projectId, filter, queryClient]);

  const events = useMemo(() => mergeEvents(live, list.data ?? [], LIMIT), [live, list.data]);
  return { mode, events, list };
}
