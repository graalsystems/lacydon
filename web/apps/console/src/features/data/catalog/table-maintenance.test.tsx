// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
import i18n from '@/i18n';
import { resetRuntimeEnv } from '@/lib/env';
import {
  createTestQueryClient,
  renderWithProviders,
  seedPermissions,
  stubFetch,
  type FetchRoute,
} from '@/test/render';
import type { TableMaintenance } from './catalog-api';
import { TableMaintenanceBlock } from './table-maintenance';

const PATH = { level: 'table', layer: 'iceberg', database: 't_x', table: 'orders' } as const;

const DONE: TableMaintenance = {
  id: 'm1',
  operations: ['optimize'],
  state: 'succeeded',
  requested_by: 'camille',
  requested_at: '2026-12-24T09:00:00Z',
  duration_ms: 12_000,
  before: { data_files: 200, average_file_size_bytes: 512, total_size_bytes: 102_400, snapshots: 200 },
  after: { data_files: 1, average_file_size_bytes: 4096, total_size_bytes: 4096, snapshots: 201 },
};

const render = (granted: string[], list: FetchRoute) => {
  stubFetch([list]);
  return renderWithProviders(
    <PermissionsProvider tenantId="energie-demo">
      <TableMaintenanceBlock tenantId="energie-demo" path={PATH} tableId="tbl_1" />
    </PermissionsProvider>,
    {
      client: seedPermissions(createTestQueryClient(), {
        tenantId: 'energie-demo',
        resource: { type: 'catalog', id: 'tbl_1' },
        granted,
      }),
    },
  );
};
const listing = (body: unknown, status = 200): FetchRoute => ({ match: /\/maintenance$/u, status, body });
const box = (operation: string) => screen.getByTestId(`table-maintenance-${operation}`) as HTMLButtonElement;
const run = () => screen.getByTestId('table-maintenance-run') as HTMLButtonElement;
const posts = () =>
  (fetch as unknown as { mock: { calls: [RequestInfo, RequestInit][] } }).mock.calls.filter(
    ([, init]) => init?.method === 'POST',
  );

describe.each([
  ['en', 'Maintenance', 'Merge small files', 'Succeeded', 'Destroy history or files?'],
  [
    'fr',
    'Maintenance',
    'Fusionner les petits fichiers',
    'Réussie',
    'Détruire de l’historique ou des fichiers ?',
  ],
])('table maintenance block (%s)', (language, title, optimize, succeeded, confirmTitle) => {
  let previous = 'en';
  beforeAll(async () => {
    previous = i18n.language;
    await i18n.changeLanguage(language);
  });
  afterAll(async () => {
    await i18n.changeLanguage(previous);
  });
  afterEach(() => {
    resetRuntimeEnv();
    vi.unstubAllGlobals();
  });

  it('shows the last ones with their figures before and after', async () => {
    render(['/catalog/edit'], listing([DONE]));
    expect(await screen.findByText(title)).toBeTruthy();
    const row = screen.getByTestId('table-maintenance-row');
    expect(row.textContent).toContain(succeeded);
    expect(row.textContent).toContain(optimize);
    expect(row.textContent).toContain('200 → 1');
    expect(row.textContent).toContain('200 → 201');
  });

  it('merging is asked at once and needs only /catalog/edit', async () => {
    render(['/catalog/edit'], listing([]));
    await screen.findByTestId('table-maintenance-none');
    expect(box('expire_snapshots').disabled).toBe(true);
    expect(box('remove_orphan_files').disabled).toBe(true);
    expect(run().disabled).toBe(true);
    fireEvent.click(box('optimize'));
    fireEvent.click(run());
    await waitFor(() => expect(posts()).toHaveLength(1));
    expect(JSON.parse(String(posts()[0]![1].body))).toEqual({ operations: ['optimize'] });
  });

  it('what destroys is confirmed first, and never keeps less than 7 days', async () => {
    render(['/catalog/delete'], listing([]));
    await screen.findByTestId('table-maintenance-none');
    expect(box('optimize').disabled).toBe(true);
    fireEvent.click(box('expire_snapshots'));
    const retention = screen.getByTestId('table-maintenance-retention');
    fireEvent.change(retention, { target: { value: '6' } });
    expect(run().disabled).toBe(true);
    fireEvent.change(retention, { target: { value: '10' } });
    fireEvent.click(run());
    expect(await screen.findByText(confirmTitle)).toBeTruthy();
    expect(posts()).toHaveLength(0);
  });

  it('one at a time: nothing is asked while one waits, and it says why it waits', async () => {
    render(
      ['/catalog/edit'],
      listing([{ id: 'm2', operations: ['optimize'], state: 'queued', waiting_for_engine: true }]),
    );
    await screen.findByTestId('table-maintenance-row');
    fireEvent.click(box('optimize'));
    expect(run().disabled).toBe(true);
    expect(screen.getByTestId('table-maintenance-cancel')).toBeTruthy();
  });

  it.each([501, 403])('is not shown when the server answers %i', async (status) => {
    const { client } = render(['/catalog/edit'], listing({ code: 'x' }, status));
    await waitFor(() => expect(client.isFetching()).toBe(0));
    expect(screen.queryByTestId('table-maintenance')).toBeNull();
  });
});
