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

  it('regroupe : un seul envoi, DEBOUNCE_MS après le dernier signalement, sans query string', async () => {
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

  it('d’une erreur d’API, seuls le statut, le code et la référence partent — jamais le message du serveur', async () => {
    const { reporter, sent } = setup();
    reporter.report(
      'mutation',
      new ApiError(500, {
        code: 'INTERNAL_ERROR',
        message: 'projet « Paie 2026 » refusé',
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
    expect(JSON.stringify(sent[0])).not.toContain('Paie');
  });

  it('dédoublonne : la même erreur ne part qu’une fois par session', async () => {
    const { reporter, sent } = setup();
    for (let i = 0; i < 5; i += 1) reporter.report('query', new ApiError(500, { code: 'INTERNAL_ERROR' }));
    reporter.report('render', boom());
    reporter.report('render', boom());
    await vi.runAllTimersAsync();
    reporter.report('query', new ApiError(500, { code: 'INTERNAL_ERROR' }));
    await vi.runAllTimersAsync();
    expect(sent.map((report) => report.kind)).toEqual(['query', 'render']);
  });

  it('ne rapporte pas un refus, une absence, une fonction coupée ni une base occupée', () => {
    for (const status of [400, 401, 403, 404, 409, 501, 503, 504]) {
      expect(isReportable('query', new ApiError(status, {}))).toBe(false);
    }
    expect(isReportable('query', new ApiError(500, {}))).toBe(true);
    expect(isReportable('query', new DOMException('aborted', 'AbortError'))).toBe(false);
    expect(isReportable('query', new TypeError('Failed to fetch'))).toBe(true);
    expect(isReportable('render', 'chaîne levée')).toBe(true);
  });

  it('rien sans session publiée', async () => {
    const { reporter, send } = setup({ canSend: () => false });
    reporter.report('render', boom());
    await vi.runAllTimersAsync();
    expect(send).not.toHaveBeenCalled();
  });

  it('plafond par session, compté dans le stockage de session (un rechargement ne le remet pas à zéro)', async () => {
    const storage = memoryStorage();
    const first = setup({ storage: () => storage });
    for (let i = 0; i < MAX_PER_SESSION + 5; i += 1) {
      first.reporter.report('render', boom(`e${i}`));
      await vi.runAllTimersAsync();
    }
    expect(first.sent).toHaveLength(MAX_PER_SESSION);

    const reloaded = setup({ storage: () => storage });
    reloaded.reporter.report('render', boom('après rechargement'));
    await vi.runAllTimersAsync();
    expect(reloaded.sent).toHaveLength(0);
  });

  it('jamais en boucle : un échec d’envoi ne rapporte rien, et l’envoi s’arrête après MAX_FAILURES échecs', async () => {
    const send = vi.fn(() => Promise.reject(new TypeError('Failed to fetch')));
    const { reporter } = setup({ send });
    for (let round = 0; round < MAX_FAILURES + 3; round += 1) {
      reporter.report('render', boom(`e${round}`));
      await vi.runAllTimersAsync();
    }
    expect(send).toHaveBeenCalledTimes(MAX_FAILURES);
  });

  it('un 429 ou un 501 de l’API arrête l’envoi pour la session', async () => {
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

describe('nettoyage', () => {
  it('retire query strings et fragments, garde la ligne:colonne et la prose', () => {
    expect(stripQueries('GET /api/v1/search?q=salaires&x=1 failed')).toBe('GET /api/v1/search failed');
    expect(stripQueries('at g (https://c/a.js?v=42:12:34)')).toBe('at g (https://c/a.js:12:34)');
    expect(stripQueries('/energie-demo/jobs#onglet')).toBe('/energie-demo/jobs');
    expect(stripQueries('undefined? (reading id)')).toBe('undefined? (reading id)');
  });

  it('la version suit le format de l’API', () => {
    expect(toRelease('0.1.0+abc')).toBe('0.1.0+abc');
    expect(toRelease('0.1.0 (dev)')).toBe('0.1.0--dev-');
    expect(toRelease('')).toBeUndefined();
  });
});
