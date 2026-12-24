// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { resetRuntimeEnv } from '@/lib/env';
import { renderWithProviders, stubFetch } from '@/test/render';
import { TablePreviewTab } from './catalog-table-tabs';

const table = {
  id: 'tb1',
  technical_name: 'orders',
  engine: { catalog: 'iceberg', namespace: 'sales', name: 'orders' },
};

afterEach(() => {
  delete window.__GRAAL_ENV__;
  resetRuntimeEnv();
  vi.unstubAllGlobals();
});

describe('table preview — no right to read', () => {
  it('says who to ask instead of showing an error', async () => {
    stubFetch([
      {
        match: /\/preview/u,
        status: 403,
        body: { code: 'UNAUTHORIZED', message: 'You need: /catalog/read on catalog tb1' },
      },
    ]);
    renderWithProviders(
      <TablePreviewTab
        tenantId="energie-demo"
        path={{ level: 'table', layer: 'iceberg', database: 'sales', table: 'orders' }}
        table={table}
      />,
    );

    expect(await screen.findByText(i18n.t('catalogAccess.refusal.table'))).toBeTruthy();
    expect(screen.getByTestId('resource-state-forbidden')).toBeTruthy();
  });
});
