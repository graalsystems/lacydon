// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { renderWithProviders, stubFetch } from '@/test/render';
import { RunFilesTab, RunMetricsTab } from './run-tab-panels';

const RUN = {
  id: 'run_1',
  job_id: 'job_1',
  status: 'succeeded',
  created: '2026-09-24T09:00:00Z',
  updated: '2026-09-24T09:10:00Z',
};
const ERROR = 'application/vnd.graal.systems.v1.error+json';

describe('onglets du détail de run', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('Métriques : un 501 feature_disabled devient « fonction indisponible », un seul état, pas une erreur', async () => {
    stubFetch([
      {
        match: /\/metrics\?/u,
        status: 501,
        contentType: ERROR,
        body: { code: 'feature_disabled', message: 'Feature disabled', reason: 'metrics' },
      },
    ]);
    renderWithProviders(<RunMetricsTab tenantId="t" jobId="job_1" runId="run_1" run={RUN} live={false} />);
    expect(await screen.findAllByTestId('resource-state-unavailable')).toHaveLength(1);
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('Métriques : chaque série servie (cpu, memory — ADR 0053) devient un graphique nommé, avec sa dernière valeur', async () => {
    stubFetch([
      {
        match: /\/metrics\?/u,
        body: [
          { at: '2026-09-24T09:00:00Z', value: 1.5 },
          { at: '2026-09-24T09:05:00Z', value: 2.25 },
        ],
      },
    ]);
    renderWithProviders(<RunMetricsTab tenantId="t" jobId="job_1" runId="run_1" run={RUN} live={false} />);
    expect(await screen.findAllByTestId('run-metric')).toHaveLength(2);
    const calls = (fetch as unknown as { mock: { calls: [RequestInfo | URL][] } }).mock.calls.map(([url]) =>
      String(url),
    );
    // `metric` (requis) et la fenêtre du run partent sur chaque requête.
    expect(calls.every((url) => /metric=/u.test(url) && url.includes('from=2026-09-24T09%3A00%3A00Z'))).toBe(
      true,
    );
    expect(screen.getByRole('img', { name: /CPU/u }).getAttribute('aria-label')).toMatch(/2[.,]25/u);
  });

  it('Fichiers : les noms rendus par GET …/files, un par ligne', async () => {
    stubFetch([{ match: /\/files$/u, body: ['curated/a/part-0.parquet', 'curated/a/part-1.parquet'] }]);
    renderWithProviders(<RunFilesTab tenantId="t" jobId="job_1" runId="run_1" />);
    expect(await screen.findByText('curated/a/part-0.parquet')).toBeTruthy();
    expect(screen.getByText('curated/a/part-1.parquet')).toBeTruthy();
  });
});
