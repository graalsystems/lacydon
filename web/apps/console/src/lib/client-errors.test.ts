// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  createClientErrorReporter,
  DEBOUNCE_MS,
  isReportable,
  MAX_FAILURES,
  MAX_PER_SESSION,
  stripQueries,
  toRelease,
  type ClientErrorReport,
  type ReporterOptions,
} from './client-errors';

function memoryStorage() {
  const values = new Map<string, string>();
  return {
    getItem: (key: string) => values.get(key) ?? null,
    setItem: (key: string, value: string) => void values.set(key, value),
  };
}

function setup(options: ReporterOptions = {}) {
  const sent: ClientErrorReport[] = [];
  const send = vi.fn((report: ClientErrorReport) => {
    sent.push(report);
    return Promise.resolve();
  });
  const storage = memoryStorage();
  const reporter = createClientErrorReporter({
    send,
    storage: () => storage,
    route: () => '/energie-demo/secrets',
    userAgent: () => 'Mozilla/5.0',
    release: '0.1.0',
    ...options,
  });
  return { reporter, send, sent, storage };
}

const boom = (message = 'boom') => {
  const error = new TypeError(message);
  error.stack = `TypeError: ${message}\n    at f (https://console.example/assets/index.js?v=3:1:2)`;
  return error;
};

describe('createClientErrorReporter', () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  it('batches: a single send, DEBOUNCE_MS after the last report, without query string', async () => {
    const { reporter, sent } = setup();
    reporter.report('render', boom());
    await vi.advanceTimersByTimeAsync(DEBOUNCE_MS - 1);
    expect(sent).toHaveLength(0);
    await vi.advanceTimersByTimeAsync(1);
    expect(sent).toEqual([
      {
        kind: 'render',
        message: 'TypeError: boom',
        stack: 'TypeError: boom\n    at f (https://console.example/assets/index.js:1:2)',
        route: '/energie-demo/secrets',
        userAgent: 'Mozilla/5.0',
        release: '0.1.0',
      },
    ]);
  });

  it('from an API error, only the status, code and reference are sent — never the server message', async () => {
    const { reporter, sent } = setup();
    reporter.report(
      'mutation',
      new ApiError(500, {
        code: 'INTERNAL_ERROR',
        message: 'project "Payroll 2026" refused',
        traceId: 'abc123',
      }),
    );
    await vi.runAllTimersAsync();
    expect(sent).toHaveLength(1);
    expect(sent[0]).toMatchObject({
      kind: 'mutation',
      message: 'HTTP 500 INTERNAL_ERROR',
      traceId: 'abc123',
    });
    expect(JSON.stringify(sent[0])).not.toContain('Payroll');
  });

  it('deduplicates: the same error is sent only once per session', async () => {
    const { reporter, sent } = setup();
    for (let i = 0; i < 5; i += 1) reporter.report('query', new ApiError(500, { code: 'INTERNAL_ERROR' }));
    reporter.report('render', boom());
    reporter.report('render', boom());
    await vi.runAllTimersAsync();
    reporter.report('query', new ApiError(500, { code: 'INTERNAL_ERROR' }));
    await vi.runAllTimersAsync();
    expect(sent.map((report) => report.kind)).toEqual(['query', 'render']);
  });

  it('does not report a refusal, a missing resource, a disabled feature or a busy database', () => {
    for (const status of [400, 401, 403, 404, 409, 501, 503, 504]) {
      expect(isReportable('query', new ApiError(status, {}))).toBe(false);
    }
    expect(isReportable('query', new ApiError(500, {}))).toBe(true);
    expect(isReportable('query', new DOMException('aborted', 'AbortError'))).toBe(false);
    expect(isReportable('query', new TypeError('Failed to fetch'))).toBe(true);
    expect(isReportable('render', 'chaîne levée')).toBe(true);
  });

  it('nothing without a published session', async () => {
    const { reporter, send } = setup({ canSend: () => false });
    reporter.report('render', boom());
    await vi.runAllTimersAsync();
    expect(send).not.toHaveBeenCalled();
  });

  it('cap per session, counted in session storage (a reload does not reset it)', async () => {
    const storage = memoryStorage();
    const first = setup({ storage: () => storage });
    for (let i = 0; i < MAX_PER_SESSION + 5; i += 1) {
      first.reporter.report('render', boom(`e${i}`));
      await vi.runAllTimersAsync();
    }
    expect(first.sent).toHaveLength(MAX_PER_SESSION);

    const reloaded = setup({ storage: () => storage });
    reloaded.reporter.report('render', boom('after reload'));
    await vi.runAllTimersAsync();
    expect(reloaded.sent).toHaveLength(0);
  });

  it('never loops: a failed send reports nothing, and sending stops after MAX_FAILURES failures', async () => {
    const send = vi.fn(() => Promise.reject(new TypeError('Failed to fetch')));
    const { reporter } = setup({ send });
    for (let round = 0; round < MAX_FAILURES + 3; round += 1) {
      reporter.report('render', boom(`e${round}`));
      await vi.runAllTimersAsync();
    }
    expect(send).toHaveBeenCalledTimes(MAX_FAILURES);
  });

  it('a 429 or a 501 from the API stops sending for the session', async () => {
    for (const status of [429, 501]) {
      const send = vi.fn(() => Promise.reject(new ApiError(status, {})));
      const { reporter } = setup({ send });
      reporter.report('render', boom('a'));
      await vi.runAllTimersAsync();
      reporter.report('render', boom('b'));
      await vi.runAllTimersAsync();
      expect(send).toHaveBeenCalledTimes(1);
    }
  });
});

describe('cleanup', () => {
  it('strips query strings and fragments, keeps line:column and the prose', () => {
    expect(stripQueries('GET /api/v1/search?q=salaires&x=1 failed')).toBe('GET /api/v1/search failed');
    expect(stripQueries('at g (https://c/a.js?v=42:12:34)')).toBe('at g (https://c/a.js:12:34)');
    expect(stripQueries('/energie-demo/jobs#tab')).toBe('/energie-demo/jobs');
    expect(stripQueries('undefined? (reading id)')).toBe('undefined? (reading id)');
  });

  it('the version follows the API format', () => {
    expect(toRelease('0.1.0+abc')).toBe('0.1.0+abc');
    expect(toRelease('0.1.0 (dev)')).toBe('0.1.0--dev-');
    expect(toRelease('')).toBeUndefined();
  });
});
