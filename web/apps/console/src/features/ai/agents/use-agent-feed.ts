// SPDX-License-Identifier: Apache-2.0
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useMemo, useState } from 'react';
import { agentActivityQuery, agentKeys, type AgentEvent } from './agents-api';
import { isTerminalStreamError, mergeEvents, readAgentStream, reconnectDelay } from './agent-stream';

/**
 * `connecting`: first attempt of the stream · `live`: stream open · `polling`: stream down (or denied),
 * the list is read again every 5 s while waiting for reconnection.
 */
export type FeedMode = 'connecting' | 'live' | 'polling';

/** Re-read interval of the list when the SSE stream does not hold. */
export const POLL_INTERVAL_MS = 5_000;
const LIMIT = 50;

/**
 * Activity feed of a project's agents: the list (`GET /agent-activity`) for history, the
 * SSE stream for live. A dropped stream does not empty the screen: we switch to the list polled
 * every 5 s and retry the stream (2 s, 4 s… 30 s). A definitive refusal (403, 501) stops the
 * reconnections; the list then carries the state (access denied, feature unavailable).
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
          // What happened during the outage: read once, then the stream takes over.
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
