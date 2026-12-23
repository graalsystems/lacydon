// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { act, renderHook, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type * as contractModule from '@/api/contract';
import type * as sseModule from '@/lib/sse';
import type { SseMessage } from '@/lib/sse';
import { appendBounded, toLogBatch, useRunLogs } from './use-run-logs';

const sse = vi.hoisted(() => ({
  openSse: vi.fn(),
}));
const contract = vi.hoisted(() => ({
  getRunLogs: vi.fn(),
}));

vi.mock('@/lib/sse', async (importOriginal) => ({
  ...(await importOriginal<typeof sseModule>()),
  openSse: sse.openSse,
}));
vi.mock('@/api/contract', async (importOriginal) => ({
  ...(await importOriginal<typeof contractModule>()),
  getRunLogs: contract.getRunLogs,
}));

type OpenArgs = {
  lastEventId?: string;
  onOpen?: () => void;
  onMessage: (message: SseMessage) => void;
};

const log = (id: string, ...messages: string[]): SseMessage => ({
  event: 'log',
  id,
  data: JSON.stringify(
    messages.map((message) => ({ at: '2026-10-19T10:00:00Z', message, source: 'driver' })),
  ),
});

beforeEach(() => {
  sse.openSse.mockReset();
  contract.getRunLogs.mockReset();
});

afterEach(() => {
  vi.useRealTimers();
});

describe('toLogBatch and appendBounded', () => {
  it('a readable `log` batch, nothing otherwise', () => {
    expect(toLogBatch(log('c1', 'a'))).toHaveLength(1);
    expect(toLogBatch({ event: 'status', data: '{}' })).toBeUndefined();
    expect(toLogBatch({ event: 'log', data: 'not json' })).toBeUndefined();
  });

  it('bounds the screen and counts the removed lines', () => {
    expect(appendBounded([1, 2, 3], [4, 5], 4)).toEqual({ lines: [2, 3, 4, 5], dropped: 1 });
    expect(appendBounded([], [1], 4)).toEqual({ lines: [1], dropped: 0 });
  });
});

describe('useRunLogs', () => {
  it('appends pushed batches, without re-reading, until `end`', async () => {
    sse.openSse.mockImplementation(({ onOpen, onMessage }: OpenArgs) => {
      onOpen?.();
      onMessage(log('c1', 'a', 'b'));
      onMessage(log('c2', 'c'));
      onMessage({ event: 'end', data: '{"status":"complete"}' });
      return Promise.resolve();
    });

    const { result } = renderHook(() => useRunLogs('job', 'run', true));

    await waitFor(() => expect(result.current.mode).toBe('ended'));
    expect(result.current.entries.map((entry) => entry.message)).toEqual(['a', 'b', 'c']);
    expect(sse.openSse).toHaveBeenCalledTimes(1);
    expect(contract.getRunLogs).not.toHaveBeenCalled();
  });

  it('stream closed without `end`: reconnection with Last-Event-ID = last cursor received', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const calls: (string | undefined)[] = [];
    sse.openSse.mockImplementation(({ lastEventId, onOpen, onMessage }: OpenArgs) => {
      calls.push(lastEventId);
      onOpen?.();
      if (calls.length === 1) onMessage(log('c1', 'a'));
      else onMessage({ event: 'end', data: '{}' });
      return Promise.resolve();
    });

    const { result } = renderHook(() => useRunLogs('job', 'run', true));
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2_500);
    });

    await waitFor(() => expect(result.current.mode).toBe('ended'));
    expect(calls).toEqual([undefined, 'c1']);
    expect(result.current.entries.map((entry) => entry.message)).toEqual(['a']);
  });

  it('stream refused (403): re-reading by cursor, then a last one at the terminal transition', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    sse.openSse.mockRejectedValue(new ApiError(403, { code: 'UNAUTHORIZED' }));
    contract.getRunLogs
      .mockResolvedValueOnce({ entries: [{ message: 'a' }], cursor: 'k1' })
      .mockResolvedValueOnce({ entries: [{ message: 'b' }], cursor: 'k2' });

    const { result, rerender } = renderHook(({ live }) => useRunLogs('job', 'run', live), {
      initialProps: { live: true },
    });
    await waitFor(() => expect(result.current.mode).toBe('polling'));
    await waitFor(() => expect(result.current.entries).toHaveLength(1));

    rerender({ live: false });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(5_100);
    });

    await waitFor(() => expect(result.current.mode).toBe('ended'));
    expect(result.current.entries.map((entry) => entry.message)).toEqual(['a', 'b']);
    expect(contract.getRunLogs.mock.calls.map((call: unknown[]) => call[2])).toEqual([undefined, 'k1']);
  });
});
