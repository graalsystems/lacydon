// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useEffect, useRef, useState } from 'react';
import { getRunLogs, type ContractLogEntry } from '@/api/contract';
import { runtimeEnv } from '@/lib/env';
import { isTerminalStreamError, openSse, reconnectDelay, type SseMessage } from '@/lib/sse';

/**
 * `connecting`: first stream attempt · `live`: stream open, lines arrive pushed ·
 * `polling`: stream refused or dropped, the log is re-read by cursor every 5 s · `ended`: the run
 * is over and its log read to the end.
 */
export type RunLogsMode = 'connecting' | 'live' | 'polling' | 'ended';

export const RUN_LOGS_POLL_MS = 5_000;
/** Beyond that, the oldest lines leave the screen (the download keeps everything). */
export const RUN_LOGS_MAX_LINES = 100_000;

export const runLogsStreamUrl = (jobId: string, runId: string) =>
  `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}/jobs/${encodeURIComponent(jobId)}/runs/${encodeURIComponent(runId)}/logs/stream`;

/** The batch of a `log` event: an array of `LogEntry`, otherwise nothing (never an exception). */
export function toLogBatch(message: SseMessage): ContractLogEntry[] | undefined {
  if (message.event !== 'log') return undefined;
  try {
    const parsed: unknown = JSON.parse(message.data);
    return Array.isArray(parsed) ? (parsed as ContractLogEntry[]) : undefined;
  } catch {
    return undefined;
  }
}

/** Append at the end, bounded to `max` lines; `dropped` counts those that left the screen. */
export function appendBounded<T>(current: readonly T[], batch: readonly T[], max = RUN_LOGS_MAX_LINES) {
  const next = current.length === 0 ? [...batch] : [...current, ...batch];
  const overflow = Math.max(0, next.length - max);
  return { lines: overflow > 0 ? next.slice(overflow) : next, dropped: overflow };
}

/**
 * Log of a run, pushed by the server (`GET …/logs/stream`) instead of being re-read in full every
 * 5 s. Lines are only ever added; the cursor (the `id` of the last batch) serves for resuming:
 * `Last-Event-ID` on reconnection, `?cursor` when polling. Stream refused for good (400, 403,
 * 404, 501) or saturated (429): re-read by cursor every 5 s while the run is alive, then one
 * last read on the terminal transition.
 */
type RunLogsState = { key: string; entries: ContractLogEntry[]; dropped: number; mode: RunLogsMode };

const fresh = (key: string): RunLogsState => ({ key, entries: [], dropped: 0, mode: 'connecting' });

export function useRunLogs(jobId: string, runId: string, live: boolean) {
  const key = `${jobId}/${runId}`;
  // The state carries the run key: another run starts from an empty state without a reset in the effect.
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

    // Cursor polling: only the new lines come back.
    const poll = () => {
      if (controller.signal.aborted) return;
      const wasLive = liveRef.current;
      getRunLogs(jobId, runId, cursor, controller.signal).then(
        (page) => {
          append(page.entries);
          cursor = page.cursor ?? cursor;
          if (!wasLive) {
            // Read after the terminal transition: it was the last one.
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
          // Closed without `end` (maximum duration, relay): we resume where we were.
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
            // Definitive refusal, saturated stream, or a stream that does not hold (relay, network): re-read by cursor.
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
