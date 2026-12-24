// SPDX-License-Identifier: Apache-2.0
import { screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { defaultMeasure, JobMeasureCurve, toChartPoints } from '@/features/jobs/job-measures';
import { renderWithProviders, stubFetch } from '@/test/render';
import { dimensionsLabel, thirtyDaysAgo } from './run-measures-api';
import { RunMeasuresTab } from './run-measures-tab';

const ERROR = 'application/vnd.graal.systems.v1.error+json';

describe('declared metrics of a run (ADR 0111)', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('one line per measure: name, sorted dimensions, value, translated unit', async () => {
    stubFetch([
      {
        match: /\/runs\/run_1\/measures$/u,
        body: {
          run_id: 'run_1',
          measures: [
            {
              name: 'dbt.nodes',
              value: 12,
              unit: 'count',
              dimensions: { status: 'success', command: 'run' },
            },
            { name: 'run.duration_seconds', value: 63, unit: 'seconds', dimensions: {} },
            { name: 'x.unknown', value: 1, unit: 'furlongs', dimensions: {} },
          ],
        },
      },
    ]);
    renderWithProviders(<RunMeasuresTab tenantId="t" jobId="job_1" runId="run_1" />);
    const table = await screen.findByTestId('run-measures');
    await within(table).findByText('dbt.nodes');
    expect(within(table).getByText('command=run, status=success')).toBeTruthy();
    expect(within(table).getByText('run.duration_seconds')).toBeTruthy();
    // An unknown unit is shown as is, never a raw i18n key.
    expect(within(table).getByText('furlongs')).toBeTruthy();
    expect(within(table).queryByText(/run\.measures\.units/u)).toBeNull();
  });

  it('a run without a measure: empty state, not an error', async () => {
    stubFetch([{ match: /\/measures$/u, body: { run_id: 'run_1', measures: [] } }]);
    renderWithProviders(<RunMeasuresTab tenantId="t" jobId="job_1" runId="run_1" />);
    expect(await screen.findByText(/GRAAL_RUN_METRICS/u)).toBeTruthy();
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('a 501 feature_disabled becomes “fonction indisponible”, without an alert', async () => {
    stubFetch([
      {
        match: /\/measures$/u,
        status: 501,
        contentType: ERROR,
        body: { code: 'feature_disabled', message: 'Feature disabled', reason: 'run-measures' },
      },
    ]);
    renderWithProviders(<RunMeasuresTab tenantId="t" jobId="job_1" runId="run_1" />);
    expect(await screen.findAllByTestId('resource-state-unavailable')).toHaveLength(1);
    expect(screen.queryByRole('alert')).toBeNull();
  });
});

describe('metric charts of a run (feedback of 2026-11-06)', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('a measure with a dimension: one bar per table, sorted, values as text; a scalar: a tile', async () => {
    stubFetch([
      {
        match: /\/runs\/run_1\/measures$/u,
        body: {
          run_id: 'run_1',
          measures: [
            {
              name: 'dlt.rows_loaded',
              value: 6120,
              unit: 'rows',
              dimensions: { pipeline: 'p', table: 'avenants' },
            },
            {
              name: 'dlt.rows_loaded',
              value: 18432,
              unit: 'rows',
              dimensions: { pipeline: 'p', table: 'contracts' },
            },
            {
              name: 'dlt.rows_loaded',
              value: 2304,
              unit: 'rows',
              dimensions: { pipeline: 'p', table: 'clients' },
            },
            { name: 'run.duration_seconds', value: 95, unit: 'seconds', dimensions: {} },
          ],
        },
      },
    ]);
    renderWithProviders(<RunMeasuresTab tenantId="t" jobId="job_1" runId="run_1" />);
    const chart = await screen.findByTestId('run-measure-chart-dlt.rows_loaded');
    // Title: what varies (the table); the common dimension (pipeline) as subtitle.
    expect(within(chart).getByText('dlt.rows_loaded by table')).toBeTruthy();
    expect(within(chart).getByText('pipeline=p')).toBeTruthy();
    const bars = within(chart).getAllByTestId('run-measure-bar');
    expect(bars.map((bar) => bar.textContent)).toEqual([
      'contracts18,432 rows',
      'avenants6,120 rows',
      'clients2,304 rows',
    ]);
    const tile = screen.getByTestId('run-measure-tile-run.duration_seconds');
    expect(tile.textContent).toContain('95 seconds');
  });
});

describe('curve of a job measure (ADR 0111)', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('the first known name is plotted over 30 days, the window is sent as `from`', async () => {
    stubFetch([
      {
        match: /\/jobs\/job_1\/measures\/dbt\.rows_affected/u,
        body: {
          name: 'dbt.rows_affected',
          unit: 'rows',
          points: [
            { run_id: 'r2', at: '2026-11-02T10:00:00Z', value: 200 },
            { run_id: 'r1', at: '2026-11-01T10:00:00Z', value: 100 },
          ],
        },
      },
      {
        match: /\/jobs\/job_1\/measures$/u,
        body: {
          names: [{ name: 'dbt.rows_affected', unit: 'rows', runs: 2, last_at: '2026-11-02T10:00:00Z' }],
        },
      },
    ]);
    renderWithProviders(<JobMeasureCurve tenantId="t" jobId="job_1" />);
    expect(await screen.findByTestId('job-measure-curve')).toBeTruthy();
    expect(await screen.findByRole('img', { name: /dbt\.rows_affected/u })).toBeTruthy();
    const calls = (fetch as unknown as { mock: { calls: [RequestInfo | URL][] } }).mock.calls.map(([url]) =>
      String(url),
    );
    expect(calls.some((url) => /measures\/dbt\.rows_affected\?from=/u.test(url))).toBe(true);
  });

  it('measures declared by the run come before the platform ones (run.*)', async () => {
    stubFetch([
      {
        match: /\/jobs\/job_1\/measures\/dlt\.rows_loaded/u,
        body: {
          name: 'dlt.rows_loaded',
          unit: 'rows',
          points: [{ run_id: 'r1', at: '2026-11-02T10:00:00Z', value: 26857 }],
        },
      },
      {
        match: /\/jobs\/job_1\/measures$/u,
        body: {
          names: [
            { name: 'run.cpu_core_hours', unit: 'core_hours', runs: 1 },
            { name: 'dlt.rows_loaded', unit: 'rows', runs: 1 },
          ],
        },
      },
    ]);
    renderWithProviders(<JobMeasureCurve tenantId="t" jobId="job_1" />);
    expect(await screen.findByRole('img', { name: /dlt\.rows_loaded/u })).toBeTruthy();
    // A single point: a visible marker, not a flat line with nothing.
    expect(screen.getAllByTestId('run-metric-marker')).toHaveLength(1);
  });

  it('no known name: the section does not exist', async () => {
    stubFetch([{ match: /\/jobs\/job_1\/measures$/u, body: { names: [] } }]);
    renderWithProviders(<JobMeasureCurve tenantId="t" jobId="job_1" />);
    await vi.waitFor(() =>
      expect((fetch as unknown as { mock: { calls: unknown[] } }).mock.calls.length).toBe(1),
    );
    expect(screen.queryByTestId('job-measure-curve')).toBeNull();
  });
});

describe('aides pures', () => {
  it('defaultMeasure: a declared measure in rows, then a declared one, then the platform', () => {
    expect(
      defaultMeasure([
        { name: 'dlt.failed_jobs', unit: 'count' },
        { name: 'dlt.load_packages', unit: 'count' },
        { name: 'dlt.rows_loaded', unit: 'rows' },
        { name: 'dlt.table.rows_loaded', unit: 'rows' },
        { name: 'run.duration_seconds', unit: 'seconds' },
      ]),
    ).toBe('dlt.rows_loaded');
    expect(
      defaultMeasure([
        { name: 'dbt.elapsed_seconds', unit: 'seconds' },
        { name: 'run.duration_seconds', unit: 'seconds' },
      ]),
    ).toBe('dbt.elapsed_seconds');
    expect(defaultMeasure([{ name: 'run.duration_seconds', unit: 'seconds' }])).toBe('run.duration_seconds');
    expect(defaultMeasure([])).toBeUndefined();
  });

  it('toChartPoints sorts from oldest to newest and discards incomplete points', () => {
    expect(
      toChartPoints([
        { at: '2026-11-02T00:00:00Z', value: 2 },
        { at: '2026-11-01T00:00:00Z', value: 1 },
        { value: 3 },
      ]),
    ).toEqual([
      { at: '2026-11-01T00:00:00Z', value: 1 },
      { at: '2026-11-02T00:00:00Z', value: 2 },
    ]);
  });

  it('dimensionsLabel is sorted and stable', () => {
    expect(dimensionsLabel({ b: '2', a: '1' })).toBe('a=1, b=2');
    expect(dimensionsLabel(undefined)).toBe('');
  });

  it('thirtyDaysAgo: start of UTC day, 30 days before', () => {
    expect(thirtyDaysAgo(new Date('2026-11-05T15:30:00Z'))).toBe('2026-10-06T00:00:00.000Z');
  });
});
