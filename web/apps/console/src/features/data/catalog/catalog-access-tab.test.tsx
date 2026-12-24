// SPDX-License-Identifier: Apache-2.0
import { screen, waitFor, within } from '@testing-library/react';
import type { AnchorHTMLAttributes, ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
import i18n from '@/i18n';
import { resetRuntimeEnv } from '@/lib/env';
import { renderWithProviders, stubFetch, type FetchRoute } from '@/test/render';
import { CatalogAccessTab, type AccessPath } from './catalog-access-tab';

// No router in screen tests: a link renders its route pattern and its params.
vi.mock('@tanstack/react-router', () => ({
  Link: ({
    to,
    params,
    search,
    children,
    ...rest
  }: AnchorHTMLAttributes<HTMLAnchorElement> & {
    to: string;
    params?: Record<string, string>;
    search?: Record<string, string>;
    children?: ReactNode;
  }) => (
    <a
      {...rest}
      href={to.replace(/\$(\w+)/gu, (_, key: string) => params?.[key] ?? '') + (search?.['tab'] ?? '')}
    >
      {children}
    </a>
  ),
}));

const TENANT = 'energie-demo';
const TABLE: AccessPath = { level: 'table', layer: 'iceberg', database: 'sales', table: 'orders' };

const row = (id: string, resourceId: string, name: string) => ({
  assignment: { id, resource_type: 'catalog', resource_id: resourceId, principal_type: 'user' },
  role: { id: '0000-0000-0000-0049', name: 'Catalog Reader' },
  principal: { id: `usr_${name}`, firstname: name, lastname: 'Martin' },
});

const assignments = (resourceId: string, body: unknown, status = 200): FetchRoute => ({
  match: new RegExp(`/assignments\\?.*resource_id=${resourceId}`, 'u'),
  status,
  body,
});

/** `/permissions` answers for one resource: `shares` lists those where the caller may share. */
function routes(shares: string[], lists: FetchRoute[]): FetchRoute[] {
  return [
    { match: /\/me$/u, body: { id: 'usr_camille' } },
    ...shares.map((id) => ({
      match: new RegExp(`/permissions\\?.*resource_id=${id}`, 'u'),
      body: ['/catalog/*'],
    })),
    { match: /\/permissions/u, body: ['/catalog/read'] },
    ...lists,
    { match: /\/layers\/iceberg\/databases\/sales$/u, body: { id: 'db1', technical_name: 'sales' } },
    { match: /\/layers\/iceberg$/u, body: { id: 'ly1', technical_name: 'iceberg' } },
  ];
}

const render = () =>
  renderWithProviders(
    <PermissionsProvider tenantId={TENANT}>
      <CatalogAccessTab tenantId={TENANT} path={TABLE} entryId="tb1" />
    </PermissionsProvider>,
  );

afterEach(() => {
  delete window.__GRAAL_ENV__;
  resetRuntimeEnv();
  vi.unstubAllGlobals();
});

describe('Access tab of a catalogue entry', () => {
  it('the owner of the catalog may grant and revoke on a table; what comes from above is read-only', async () => {
    stubFetch(
      routes(
        ['ly1'],
        [
          assignments('tb1', [row('a1', 'tb1', 'Yanis')]),
          assignments('db1', [row('a2', 'db1', 'Claire')]),
          assignments('ly1', [row('a3', 'ly1', 'Camille')]),
        ],
      ),
    );
    render();

    expect(await screen.findByTestId('catalog-grant-open')).toBeTruthy();
    const own = screen.getByTestId('catalog-access-own');
    const revoke = await within(own).findByTestId('revoke-a1');
    await waitFor(() => expect(revoke.hasAttribute('disabled')).toBe(false));
    expect(within(own).queryByText(i18n.t('catalogAccess.ownOnly'))).toBeNull();

    const database = await screen.findByTestId('catalog-access-database');
    expect(await within(database).findByText(/Claire/u)).toBeTruthy();
    expect(within(database).getByText(i18n.t('catalogAccess.inherited.database', { name: 'sales' })));
    const layer = await screen.findByTestId('catalog-access-layer');
    expect(await within(layer).findByText(/Camille/u)).toBeTruthy();
    expect(screen.queryByTestId('revoke-a2')).toBeNull();
    expect(screen.queryByTestId('revoke-a3')).toBeNull();

    const link = within(screen.getByTestId('catalog-access-above')).getByRole('link');
    expect(link.getAttribute('href')).toBe(`/${TENANT}/catalog/iceberg/salesaccess`);
  });

  it('who may not share sees their own rights, and no button', async () => {
    stubFetch(
      routes(
        [],
        [
          assignments('tb1', [row('a1', 'tb1', 'Yanis')]),
          assignments('db1', []),
          assignments('ly1', [row('a3', 'ly1', 'Yanis')]),
        ],
      ),
    );
    render();

    const own = await screen.findByTestId('catalog-access-own');
    expect(await within(own).findByText(/Yanis/u)).toBeTruthy();
    expect(await within(own).findByText(i18n.t('catalogAccess.ownOnly'))).toBeTruthy();
    expect(await screen.findByTestId('catalog-access-layer')).toBeTruthy();
    // Nothing of theirs on the database: no empty section that would claim nobody has a right there.
    expect(screen.queryByTestId('catalog-access-database')).toBeNull();
    expect(screen.queryByTestId('catalog-grant-open')).toBeNull();
    expect(screen.queryByTestId('revoke-a1')).toBeNull();
  });

  it('a level whose assignments answer 403 shows nothing, not an error', async () => {
    const refusal = { code: 'UNAUTHORIZED', message: 'no' };
    stubFetch(
      routes(
        ['tb1'],
        [assignments('tb1', []), assignments('db1', refusal, 403), assignments('ly1', refusal, 403)],
      ),
    );
    render();

    expect(await screen.findByTestId('catalog-grant-open')).toBeTruthy();
    expect(await screen.findByText(i18n.t('catalogAccess.empty.table'))).toBeTruthy();
    await waitFor(() =>
      expect(
        vi.mocked(fetch).mock.calls.filter(([url]) => String(url).includes('ly1')).length,
      ).toBeGreaterThan(0),
    );
    expect(screen.queryByTestId('catalog-access-database')).toBeNull();
    expect(screen.queryByTestId('catalog-access-layer')).toBeNull();
    expect(screen.queryByTestId('resource-state-forbidden')).toBeNull();
  });
});
