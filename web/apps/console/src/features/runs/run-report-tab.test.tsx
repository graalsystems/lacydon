// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { renderWithProviders, stubFetch } from '@/test/render';
import { countOutcomes, orderSteps } from './run-report-api';
import { RunReportTab } from './run-report-tab';

const REPORT = {
  run_id: 'run_1',
  available: true,
  producer: 'mon-script',
  invocations: [{ command: 'load', exit_code: 1, elapsed: 20, truncated: true }],
  steps: [
    { id: 'a', name: 'a', kind: 'table', outcome: 'success', duration_seconds: 2, rows_affected: 10 },
    { id: 'b', name: 'b', kind: 'table', outcome: 'failure', duration_seconds: 1, message: 'HTTP 503' },
    { id: 'c', name: 'c', kind: 'test', outcome: 'inventée' },
  ],
};

describe('rapport d’exécution d’un run (lot L4)', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('ordonne les étapes : échecs d’abord, puis avertissements, inconnues, ignorées, réussies', () => {
    const ordered = orderSteps([
      { id: 'ok', outcome: 'success' },
      { id: 'skip', outcome: 'skipped' },
      { id: 'ko-court', outcome: 'failure', duration_seconds: 1 },
      { id: 'warn', outcome: 'warning' },
      { id: 'ko-long', outcome: 'failure', duration_seconds: 9 },
      { id: 'bizarre', outcome: 'autre' },
    ]);
    expect(ordered.map((step) => step.id)).toEqual(['ko-long', 'ko-court', 'warn', 'bizarre', 'skip', 'ok']);
    expect(countOutcomes(ordered)).toEqual({ failure: 2, warning: 1, unknown: 1, skipped: 1, success: 1 });
  });

  it('affiche un rapport de n’importe quel producteur, l’échec en tête, une issue hors vocabulaire en « inconnue »', async () => {
    stubFetch([{ match: /\/report$/u, body: REPORT }]);
    renderWithProviders(<RunReportTab tenantId="t" jobId="job_1" runId="run_1" />);

    const summary = await screen.findByTestId('run-report-summary');
    expect(summary.textContent).toContain('mon-script');
    const rows = within(screen.getByTestId('run-report-steps')).getAllByRole('row').slice(1);
    expect(rows[0]?.textContent).toContain('HTTP 503');
    expect(rows[0]?.querySelector('[data-outcome]')?.getAttribute('data-outcome')).toBe('failure');
    expect(rows.map((row) => row.querySelector('[data-outcome]')?.getAttribute('data-outcome'))).toEqual([
      'failure',
      'unknown',
      'success',
    ]);
  });

  it('un run sans rapport (200, available faux) : l’état vide, pas une erreur', async () => {
    stubFetch([
      { match: /\/report$/u, body: { run_id: 'run_1', available: false, invocations: [], steps: [] } },
    ]);
    renderWithProviders(<RunReportTab tenantId="t" jobId="job_1" runId="run_1" />);
    expect(await screen.findByTestId('resource-state-empty')).toBeTruthy();
    expect(screen.queryByRole('alert')).toBeNull();
    // Un run qui n'a pas échoué ne renvoie pas aux logs.
    expect(screen.queryByTestId('run-report-show-logs')).toBeNull();
  });

  it('un run EN ÉCHEC sans rapport : l’état vide renvoie aux Logs', async () => {
    stubFetch([
      { match: /\/report$/u, body: { run_id: 'run_1', available: false, invocations: [], steps: [] } },
    ]);
    const onShowLogs = vi.fn();
    renderWithProviders(
      <RunReportTab tenantId="t" jobId="job_1" runId="run_1" failed onShowLogs={onShowLogs} />,
    );
    fireEvent.click(await screen.findByTestId('run-report-show-logs'));
    expect(onShowLogs).toHaveBeenCalledOnce();
    expect(screen.queryByRole('alert')).toBeNull();
  });
});
