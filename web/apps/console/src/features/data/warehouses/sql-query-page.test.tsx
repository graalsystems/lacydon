// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
import i18n from '@/i18n';
import { resetRuntimeEnv } from '@/lib/env';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { SqlQueryPage } from './sql-query-page';
import { warehouseQuery } from './warehouse-api';

const WAREHOUSE = 'dwh_trino_conso';
const TRINO = { id: WAREHOUSE, name: 'trino-conso', options: { type: 'trino' } };
const ROUTES = [
  { match: /\/me$/u, body: { id: 'usr_camille' } },
  { match: /\/permissions/u, body: ['/datawarehouse/read'] },
  {
    match: /\/queries$/u,
    body: {
      columns: [{ name: 'region' }, { name: 'tmoy' }],
      rows: [['Bretagne', 12.4]],
      truncated: false,
      elapsed_ms: 42,
    },
  },
  {
    match: new RegExp(`/datawarehouses/${WAREHOUSE}$`, 'u'),
    body: TRINO,
  },
];

/**
 * The warehouse and the `/datawarehouse/read` permission are cached BEFORE rendering: form and
 * "Query" button are armed at the first render, without waiting for the chain `/datawarehouses/{id}`,
 * `/me` → `/permissions` against the clock deadline of a `waitFor`.
 */
function loadedClient() {
  const client = seedPermissions(createTestQueryClient(), {
    tenantId: 'energie-demo',
    resource: { type: 'datawarehouse', id: WAREHOUSE },
    granted: ['/datawarehouse/read'],
  });
  client.setQueryData(warehouseQuery('energie-demo', WAREHOUSE).queryKey, TRINO);
  return client;
}

const render = () =>
  renderWithProviders(
    <PermissionsProvider tenantId="energie-demo">
      <SqlQueryPage tenantId="energie-demo" warehouseId={WAREHOUSE} />
    </PermissionsProvider>,
    { client: loadedClient() },
  );

describe('SQL screen — POST /datawarehouses/{id}/queries (ADR 0020 §5)', () => {
  afterEach(() => {
    delete window.__GRAAL_ENV__;
    resetRuntimeEnv();
    vi.unstubAllGlobals();
  });

  it('a Trino warehouse shows its scope: the whole tenant (ADR 0029)', async () => {
    stubFetch(ROUTES);
    render();
    expect(screen.getByTestId('sql-scope-tenant')).toBeTruthy();
  });

  it('the query is sent as POST …/queries and the result is shown in columns', async () => {
    stubFetch(ROUTES);
    render();
    // `#field-<name>`: stable hook of the patterns, independent of the test browser's language.
    screen.getByTestId('sql-query-form');
    const sql = document.getElementById('field-sql') as HTMLTextAreaElement;
    fireEvent.change(sql, { target: { value: 'SELECT region, tmoy FROM curated.conso_temperature;' } });
    expect((screen.getByTestId('sql-query-form-submit') as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(screen.getByTestId('sql-query-form-submit'));
    expect(await screen.findByText('Bretagne')).toBeTruthy();
    expect(screen.getByTestId('sql-result-meta').textContent).toMatch(/^1 \S+ \S+ 42 ms/u);

    const calls = (fetch as unknown as { mock: { calls: [RequestInfo | URL, RequestInit | undefined][] } })
      .mock.calls;
    const post = calls.find(([url]) => String(url).endsWith('/queries'));
    expect(post?.[1]?.method).toBe('POST');
    expect(JSON.parse(String(post?.[1]?.body))).toEqual({
      sql: 'SELECT region, tmoy FROM curated.conso_temperature',
      limit: 100,
    });
  });

  it('a refusal to read a table says so, not that the query is broken', async () => {
    stubFetch([
      {
        match: /\/queries$/u,
        status: 403,
        body: { code: 'UNAUTHORIZED', message: 'You are not authorized' },
      },
      ...ROUTES.filter((route) => !route.match.test('/queries')),
    ]);
    const { container } = render();
    fireEvent.change(container.querySelector('#field-sql')!, { target: { value: 'SELECT * FROM orders' } });
    fireEvent.click(screen.getByTestId('sql-query-form-submit'));

    const banner = await screen.findByTestId('sql-query-form-error');
    expect(banner.getAttribute('data-kind')).toBe('forbidden');
    expect(banner.textContent).toContain(i18n.t('catalogAccess.refusal.query'));
  });

  it('a stopped warehouse says what to do, not that something went wrong', async () => {
    stubFetch([
      {
        match: /\/queries$/u,
        status: 409,
        body: { code: 'DATAWAREHOUSE_STOPPED', message: 'Data Warehouse dwh_trino_conso is stopped' },
      },
      ...ROUTES.filter((route) => !route.match.test('/queries')),
    ]);
    const { container } = render();
    fireEvent.change(container.querySelector('#field-sql')!, { target: { value: 'SELECT 1' } });
    fireEvent.click(screen.getByTestId('sql-query-form-submit'));

    const banner = await screen.findByTestId('sql-query-form-error');
    expect(banner.getAttribute('data-kind')).toBe('busy');
    expect(banner.textContent).toContain(i18n.t('patterns.warehouse.stopped.title'));
    expect(banner.textContent).toContain(i18n.t('patterns.warehouse.stopped.description'));
  });
});
