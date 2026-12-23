// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import type { AnchorHTMLAttributes, ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ContractRun } from '@/api/contract';
import { renderWithProviders, stubFetch } from '@/test/render';
import { RunOutputsSection } from './run-outputs';
import { locateOutput, runOutputs } from './run-outputs-model';

// No router in screen tests: the link to the explorer renders its address, readable.
vi.mock('@tanstack/react-router', () => ({
  Link: ({
    to,
    params,
    search,
    children,
    ...rest
  }: AnchorHTMLAttributes<HTMLAnchorElement> & {
    to: string;
    params: Record<string, string>;
    search: Record<string, string>;
    children?: ReactNode;
  }) => (
    <a
      {...rest}
      href={`${to.replace('$tenant', params['tenant'] ?? '').replace('$bucketId', params['bucketId'] ?? '')}?${new URLSearchParams(search).toString()}`}
    >
      {children}
    </a>
  ),
}));

const RUN = {
  id: 'run_1',
  job_id: 'job_1',
  status: 'complete',
  metadata: {
    results: {
      engine: 'graal-sas 1.0.0',
      exit_code: 0,
      outputs: [
        {
          kind: 'HTML',
          name: 'report.html',
          bytes: 20480,
          uri: 's3://energie-demo/reports/energy-report/run_1/report.html',
        },
        { kind: 'EXCEL', name: 'summary.xlsx', bytes: 5120, uri: 's3://other/x/summary.xlsx' },
        { kind: 'LISTING', name: 'listing.txt' },
        { kind: 'CSV' },
        'pas un objet',
      ],
    },
  },
} as unknown as ContractRun;

const BUCKETS = [
  { id: 'bkt_energie', name: 'energie-demo', uri: { type: 's3', path: 's3://energie-demo' } },
  { id: 'bkt_base', name: 'base', uri: { type: 'managed', path: 's3://other/base' } },
];

describe('output files of a run (results.outputs)', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('reads the declared outputs, and ignores what is not one', () => {
    expect(runOutputs(RUN).map((output) => output.name)).toEqual([
      'report.html',
      'summary.xlsx',
      'listing.txt',
    ]);
    expect(runOutputs({ id: 'r' } as ContractRun)).toEqual([]);
    expect(
      runOutputs({ id: 'r', metadata: { results: { outputs: 'x' } } } as unknown as ContractRun),
    ).toEqual([]);
  });

  it('locates an output in the bucket that holds it, relative to its base', () => {
    expect(locateOutput('s3://energie-demo/reports/j/run_1/report.html', BUCKETS)).toEqual({
      bucketId: 'bkt_energie',
      key: 'reports/j/run_1/report.html',
      folder: 'reports/j/run_1/',
    });
    expect(locateOutput('s3://other/base/r/x.csv', BUCKETS)).toEqual({
      bucketId: 'bkt_base',
      key: 'r/x.csv',
      folder: 'r/',
    });
    // Outside the bucket base, or unknown bucket: no link.
    expect(locateOutput('s3://other/x/summary.xlsx', BUCKETS)).toBeUndefined();
    expect(locateOutput('s3://unknown/a.html', BUCKETS)).toBeUndefined();
  });

  it('renders the section: name, type, size; download and folder for a located output', async () => {
    stubFetch([{ match: /\/buckets$/u, body: BUCKETS }]);
    renderWithProviders(<RunOutputsSection tenantId="energie" run={RUN} />);
    expect(await screen.findByText('report.html')).toBeTruthy();
    expect(screen.getByText('summary.xlsx')).toBeTruthy();
    expect(screen.getByText('listing.txt')).toBeTruthy();
    expect(screen.getByText('HTML')).toBeTruthy();
    // Non situable : l'URI reste readable.
    expect(screen.getByText('s3://other/x/summary.xlsx')).toBeTruthy();
    const browse = await screen.findAllByTestId('run-output-browse');
    expect(browse).toHaveLength(1);
    expect(browse[0]!.getAttribute('href')).toBe(
      '/energie/buckets/bkt_energie?tab=files&path=reports%2Fenergy-report%2Frun_1%2F',
    );
    expect(screen.getByRole('button', { name: /report\.html/u })).toBeTruthy();
  });

  it('does not exist for a run that declares no output', () => {
    const { container } = renderWithProviders(
      <RunOutputsSection tenantId="energie" run={{ id: 'r' } as ContractRun} />,
    );
    expect(container.textContent).toBe('');
  });
});
