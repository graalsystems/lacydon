// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useEffect, useRef, useState } from 'react';
import { getRunLogs, type ContractLogEntry } from '@/api/contract';
import { runtimeEnv } from '@/lib/env';
import { isTerminalStreamError, openSse, reconnectDelay, type SseMessage } from '@/lib/sse';

/**
 * `connecting` : premier essai du flux · `live` : flux ouvert, les lignes arrivent poussées ·
 * `polling` : flux refusé ou tombé, le journal est relu par curseur toutes les 5 s · `ended` : le run
 * est fini et son journal lu jusqu'au bout.
 */
export type RunLogsMode = 'connecting' | 'live' | 'polling' | 'ended';

export const RUN_LOGS_POLL_MS = 5_000;
/** Au-delà, les plus anciennes lignes quittent l'écran (le téléchargement garde tout). */
export const RUN_LOGS_MAX_LINES = 100_000;

export const runLogsStreamUrl = (jobId: string, runId: string) =>
  `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}/jobs/${encodeURIComponent(jobId)}/runs/${encodeURIComponent(runId)}/logs/stream`;

/** Le lot d'un événement `log` : un tableau de `LogEntry`, sinon rien (jamais une exception). */
export function toLogBatch(message: SseMessage): ContractLogEntry[] | undefined {
  if (message.event !== 'log') return undefined;
  try {
    const parsed: unknown = JSON.parse(message.data);
    return Array.isArray(parsed) ? (parsed as ContractLogEntry[]) : undefined;
  } catch {
    return undefined;
  }
}

/** Ajout en fin, borné à `max` lignes ; `dropped` compte celles sorties de l'écran. */
export function appendBounded<T>(current: readonly T[], batch: readonly T[], max = RUN_LOGS_MAX_LINES) {
  const next = current.length === 0 ? [...batch] : [...current, ...batch];
  const overflow = Math.max(0, next.length - max);
  return { lines: overflow > 0 ? next.slice(overflow) : next, dropped: overflow };
}

/**
 * Journal d'un run, poussé par le serveur (`GET …/logs/stream`) au lieu d'être relu en entier toutes
 * les 5 s. Les lignes ne font que s'ajouter ; le curseur (l'`id` du dernier lot) sert à la reprise :
 * `Last-Event-ID` à la reconnexion, `?cursor` en interrogation. Le flux refusé pour de bon (400, 403,
 * 404, 501) ou saturé (429) : relecture par curseur toutes les 5 s tant que le run vit, puis une
 * dernière lecture au passage terminal.
 */
type RunLogsState = { key: string; entries: ContractLogEntry[]; dropped: number; mode: RunLogsMode };

const fresh = (key: string): RunLogsState => ({ key, entries: [], dropped: 0, mode: 'connecting' });

export function useRunLogs(jobId: string, runId: string, live: boolean) {
  const key = `${jobId}/${runId}`;
  // L'état porte la clé du run : un autre run repart d'un état vide sans remise à zéro dans l'effet.
  const [stored, setStored] = useState<RunLogsState>(() => fresh(key));
  const state = stored.key === key ? stored : fresh(key);
  const liveRef = useRef(live);
  useEffect(() => {
    liveRef.current = live;
  }, [live]);

  useEffect(() => {
    const controller = new AbortController();
    let attempt = 0;
    let timer: number | undefined;
    let ended = false;
    let cursor: string | undefined;

    const update = (change: (current: RunLogsState) => Partial<RunLogsState>) =>
      setStored((current) => {
        const base = current.key === key ? current : fresh(key);
        return { ...base, ...change(base) };
      });

    const setMode = (mode: RunLogsMode) => update(() => ({ mode }));

    const append = (batch: readonly ContractLogEntry[]) => {
      if (batch.length === 0) return;
      update((current) => {
        const next = appendBounded(current.entries, batch);
        return { entries: next.lines, dropped: current.dropped + next.dropped };
      });
    };

    const later = (task: () => void, ms: number) => {
      if (controller.signal.aborted) return;
      timer = window.setTimeout(task, ms);
    };

    // Interrogation par curseur : seules les lignes nouvelles reviennent.
    const poll = () => {
      if (controller.signal.aborted) return;
      const wasLive = liveRef.current;
      getRunLogs(jobId, runId, cursor, controller.signal).then(
        (page) => {
          append(page.entries);
          cursor = page.cursor ?? cursor;
          if (!wasLive) {
            // Lue après le passage terminal : c'était la dernière.
            ended = true;
            setMode('ended');
            return;
          }
          later(poll, RUN_LOGS_POLL_MS);
        },
        () => later(poll, RUN_LOGS_POLL_MS),
      );
    };

    const fallBack = () => {
      if (controller.signal.aborted) return;
      setMode('polling');
      poll();
    };

    const connect = () => {
      if (controller.signal.aborted) return;
      openSse({
        url: runLogsStreamUrl(jobId, runId),
        signal: controller.signal,
        lastEventId: cursor,
        onOpen: () => {
          attempt = 0;
          setMode('live');
        },
        onMessage: (message) => {
          if (message.event === 'end') {
            ended = true;
            setMode('ended');
            return;
          }
          const batch = toLogBatch(message);
          if (!batch) return;
          append(batch);
          if (message.id) cursor = message.id;
        },
      }).then(
        () => {
          // Fermé sans `end` (durée maximale, relais) : on reprend où l'on en était.
          if (ended || controller.signal.aborted) return;
          later(connect, reconnectDelay(attempt++));
        },
        (error: unknown) => {
          if (controller.signal.aborted) return;
          if (
            isTerminalStreamError(error) ||
            (error instanceof ApiError && error.status === 429) ||
            attempt >= 3
          ) {
            // Refus définitif, flux saturé, ou flux qui ne tient pas (relais, réseau) : relecture par curseur.
            fallBack();
            return;
          }
          later(connect, reconnectDelay(attempt++));
        },
      );
    };

    connect();
    return () => {
      controller.abort();
      if (timer !== undefined) window.clearTimeout(timer);
    };
  }, [key, jobId, runId]);

  return { entries: state.entries, dropped: state.dropped, mode: state.mode };
}
