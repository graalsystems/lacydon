// SPDX-License-Identifier: Apache-2.0
import { screen, waitFor, within } from '@testing-library/react';
import type { AnchorHTMLAttributes, ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { renderWithProviders, stubFetch } from '@/test/render';
import { ConnectionUsedBy } from './connection-used-by';

vi.mock('@tanstack/react-router', () => ({
  Link: ({
    to,
    children,
    ...rest
  }: AnchorHTMLAttributes<HTMLAnchorElement> & { to: string; children?: ReactNode }) => (
    <a {...rest} href={to}>
      {children}
    </a>
  ),
  useNavigate: () => () => undefined,
}));

afterEach(() => vi.unstubAllGlobals());

const JOBS = {
  content: [
    {
      id: 'job_a',
      name: 'consolidation',
      options: {
        type: 'python',
        connection_bindings: [{ connection_id: 'cnx_pg', role: 'source', prefix: 'SOURCE_PG' }],
      },
    },
    {
      id: 'job_b',
      name: 'export',
      options: {
        type: 'spark',
        connection_bindings: [
          { connection_id: 'cnx_s3', role: 'destination', prefix: 'LAKE' },
          { connection_id: 'cnx_pg', role: 'destination', prefix: 'DWH' },
        ],
      },
    },
    { id: 'job_c', name: 'sans-liaison', options: { type: 'bash' } },
  ],
  total: 3,
  totalElements: 3,
  totalPages: 1,
  number: 0,
  size: 200,
};

describe('« Utilisée par » d’une connexion (ADR 0109)', () => {
  it('les jobs qui la lient, par leur nom et un lien, avec rôle et préfixe — UNE requête, aucun détail', async () => {
    stubFetch([{ match: /\/projects\/prj_conso\/jobs/u, body: JOBS }]);
    renderWithProviders(
      <ConnectionUsedBy tenantId="energie-demo" projectId="prj_conso" connectionId="cnx_pg" />,
    );
    const table = await screen.findByTestId('connection-used-by');
    const link = await within(table).findByRole('link', { name: 'consolidation' });
    expect(link.getAttribute('href')).toBe('/energie-demo/projects/prj_conso/jobs/job_a');
    expect(await within(table).findByRole('link', { name: 'export' })).toBeTruthy();
    expect(table.textContent).toContain('SOURCE_PG');
    expect(table.textContent).toContain('DWH');
    expect(table.textContent).not.toContain('LAKE');
    expect(table.textContent).not.toContain('sans-liaison');
    const calls = vi.mocked(fetch).mock.calls.map(([input]) => String(input));
    expect(calls.filter((url) => /\/projects\/prj_conso\/jobs/u.test(url))).toHaveLength(1);
    expect(calls.filter((url) => /\/jobs\/job_/u.test(url))).toHaveLength(0);
  });

  it('aucun job ne la lie : l’état vide du pattern', async () => {
    stubFetch([{ match: /\/projects\/prj_conso\/jobs/u, body: JOBS }]);
    renderWithProviders(
      <ConnectionUsedBy tenantId="energie-demo" projectId="prj_conso" connectionId="cnx_sftp" />,
    );
    await waitFor(() => expect(screen.getByTestId('resource-state-empty')).toBeTruthy());
  });
});
