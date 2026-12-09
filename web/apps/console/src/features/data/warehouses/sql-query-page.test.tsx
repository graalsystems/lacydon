// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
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
 * L'entrepôt et le droit `/datawarehouse/read` sont mis en cache AVANT le rendu : formulaire et
 * bouton « Requêter » sont armés au premier rendu, sans attendre la chaîne `/datawarehouses/{id}`,
 * `/me` → `/permissions` contre l'échéance d'horloge d'un `waitFor`.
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

describe('écran SQL — POST /datawarehouses/{id}/queries (ADR 0020 §5)', () => {
  afterEach(() => {
    delete window.__GRAAL_ENV__;
    resetRuntimeEnv();
    vi.unstubAllGlobals();
  });

  it('un entrepôt Trino affiche sa portée : tout le locataire (ADR 0029)', async () => {
    stubFetch(ROUTES);
    render();
    expect(screen.getByTestId('sql-scope-tenant')).toBeTruthy();
  });

  it('la requête part en POST …/queries et le résultat s’affiche en colonnes', async () => {
    stubFetch(ROUTES);
    render();
    // `#field-<nom>` : crochet stable des patterns, indépendant de la langue du navigateur de test.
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
});
