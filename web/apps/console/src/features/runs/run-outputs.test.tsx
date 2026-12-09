// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import type { AnchorHTMLAttributes, ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ContractRun } from '@/api/contract';
import { renderWithProviders, stubFetch } from '@/test/render';
import { RunOutputsSection } from './run-outputs';
import { locateOutput, runOutputs } from './run-outputs-model';

// Pas de routeur dans les tests d'écran : le lien vers l'explorateur rend son adresse, lisible.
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
          name: 'rapport.html',
          bytes: 20480,
          uri: 's3://energie-demo/rapports/rapport-energie/run_1/rapport.html',
        },
        { kind: 'EXCEL', name: 'synthese.xlsx', bytes: 5120, uri: 's3://autre/x/synthese.xlsx' },
        { kind: 'LISTING', name: 'listing.txt' },
        { kind: 'CSV' },
        'pas un objet',
      ],
    },
  },
} as unknown as ContractRun;

const BUCKETS = [
  { id: 'bkt_energie', name: 'energie-demo', uri: { type: 's3', path: 's3://energie-demo' } },
  { id: 'bkt_base', name: 'base', uri: { type: 'managed', path: 's3://autre/base' } },
];

describe('fichiers produits d’un run (results.outputs)', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('lit les sorties déclarées, et ignore ce qui n’en est pas', () => {
    expect(runOutputs(RUN).map((output) => output.name)).toEqual([
      'rapport.html',
      'synthese.xlsx',
      'listing.txt',
    ]);
    expect(runOutputs({ id: 'r' } as ContractRun)).toEqual([]);
    expect(
      runOutputs({ id: 'r', metadata: { results: { outputs: 'x' } } } as unknown as ContractRun),
    ).toEqual([]);
  });

  it('situe une sortie dans le bucket qui la porte, relativement à sa base', () => {
    expect(locateOutput('s3://energie-demo/rapports/j/run_1/rapport.html', BUCKETS)).toEqual({
      bucketId: 'bkt_energie',
      key: 'rapports/j/run_1/rapport.html',
      folder: 'rapports/j/run_1/',
    });
    expect(locateOutput('s3://autre/base/r/x.csv', BUCKETS)).toEqual({
      bucketId: 'bkt_base',
      key: 'r/x.csv',
      folder: 'r/',
    });
    // Hors de la base du bucket, ou bucket inconnu : pas de lien.
    expect(locateOutput('s3://autre/x/synthese.xlsx', BUCKETS)).toBeUndefined();
    expect(locateOutput('s3://inconnu/a.html', BUCKETS)).toBeUndefined();
  });

  it('rend la section : nom, type, taille ; téléchargement et dossier pour une sortie située', async () => {
    stubFetch([{ match: /\/buckets$/u, body: BUCKETS }]);
    renderWithProviders(<RunOutputsSection tenantId="energie" run={RUN} />);
    expect(await screen.findByText('rapport.html')).toBeTruthy();
    expect(screen.getByText('synthese.xlsx')).toBeTruthy();
    expect(screen.getByText('listing.txt')).toBeTruthy();
    expect(screen.getByText('HTML')).toBeTruthy();
    // Non situable : l'URI reste lisible.
    expect(screen.getByText('s3://autre/x/synthese.xlsx')).toBeTruthy();
    const browse = await screen.findAllByTestId('run-output-browse');
    expect(browse).toHaveLength(1);
    expect(browse[0]!.getAttribute('href')).toBe(
      '/energie/buckets/bkt_energie?tab=files&path=rapports%2Frapport-energie%2Frun_1%2F',
    );
    expect(screen.getByRole('button', { name: /rapport\.html/u })).toBeTruthy();
  });

  it('n’existe pas pour un run qui ne déclare aucune sortie', () => {
    const { container } = renderWithProviders(
      <RunOutputsSection tenantId="energie" run={{ id: 'r' } as ContractRun} />,
    );
    expect(container.textContent).toBe('');
  });
});
