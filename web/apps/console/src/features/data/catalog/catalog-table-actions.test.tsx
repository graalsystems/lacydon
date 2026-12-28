// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import type { AnchorHTMLAttributes, ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { renderWithProviders, stubFetch } from '@/test/render';
import type { ContractCatalogTable } from './catalog-api';
import { TableActions } from './catalog-table-actions';

// No router in screen tests: a link renders its route pattern and its params.
vi.mock('@tanstack/react-router', () => ({
  Link: ({
    to,
    params,
    search: _,
    children,
    ...rest
  }: AnchorHTMLAttributes<HTMLAnchorElement> & {
    to: string;
    params?: Record<string, string>;
    search?: unknown;
    children?: ReactNode;
  }) => (
    <a {...rest} href={to.replace(/\$(\w+)/gu, (_match, key: string) => params?.[key] ?? '')}>
      {children}
    </a>
  ),
}));

afterEach(() => vi.unstubAllGlobals());

const TABLE = {
  qualified_name: 'iceberg.sales.orders',
  engine: { catalog: 'iceberg', namespace: 'sales', name: 'orders' },
} as ContractCatalogTable;

/** A dedicated engine: on an infrastructure, with the host the server set. */
const trino = (id: string, status: string, created: string) => ({
  id,
  type: 'managed',
  infrastructure_id: 'inf_1',
  status,
  created,
  options: { type: 'trino', host: `${id}.graal-dw.svc` },
});

/** A schema of the platform's former Trino: older than any dedicated engine, and always `running`. */
const SCHEMA = {
  id: 'dwh_schema',
  type: 'managed',
  status: 'running',
  created: '2026-08-01T08:00:00Z',
  options: { type: 'trino' },
};
const EXTERNAL = {
  id: 'dwh_external',
  type: 'external',
  status: 'running',
  created: '2026-07-01T08:00:00Z',
  options: { type: 'trino', host: 'trino.example.org' },
};

/** The list as the API gives it: newest first, the organization's engine after a page of more recent warehouses. */
function show(engines: object[]) {
  const newer = Array.from({ length: 100 }, (_, n) => ({ id: `dwh_${n}`, options: { type: 'postgresql' } }));
  const page = (number: number, content: object[]) => ({
    match: new RegExp(`/datawarehouses\\?.*page=${number}\\b`, 'u'),
    body: { content, number, size: 100, total: newer.length + engines.length, pages: 2 },
  });
  stubFetch([page(0, newer), page(1, engines)]);
  renderWithProviders(
    <TableActions
      tenantId="energie-demo"
      path={{ level: 'table', layer: 'iceberg', database: 'sales', table: 'orders' }}
      table={TABLE}
    />,
  );
}

describe('“Query” on a table of the catalog', () => {
  it('opens the organization’s Trino: the oldest one that runs, wherever it is in the list', async () => {
    show([
      trino('dwh_new', 'starting', '2026-12-28T08:00:00Z'),
      trino('dwh_second', 'running', '2026-11-02T08:00:00.5Z'),
      trino('dwh_engine', 'running', '2026-10-15T08:00:00Z'),
      trino('dwh_first', 'stopped', '2026-10-01T08:00:00Z'),
      SCHEMA,
      EXTERNAL,
    ]);
    expect((await screen.findByRole('link')).getAttribute('href')).toBe('/energie-demo/sql/dwh_engine/query');
  });

  it('opens the oldest one when none runs: its page says so', async () => {
    show([
      trino('dwh_new', 'stopped', '2026-12-28T08:00:00Z'),
      trino('dwh_first', 'stopped', '2026-10-01T08:00:00Z'),
      SCHEMA,
    ]);
    expect((await screen.findByRole('link')).getAttribute('href')).toBe('/energie-demo/sql/dwh_first/query');
  });

  it('opens another Trino of the list when the organization has no engine of its own', async () => {
    show([SCHEMA]);
    expect((await screen.findByRole('link')).getAttribute('href')).toBe('/energie-demo/sql/dwh_schema/query');
  });
});
