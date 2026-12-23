// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { fireEvent, screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { renderWithProviders } from '@/test/render';
import { asPage, ResourceListPage, type ListColumn } from './resource-list-page';

type Row = { id: string; name: string; size: number };

const rows: Row[] = Array.from({ length: 23 }, (_, index) => ({
  id: `r${index}`,
  name: `resource-${String(index).padStart(2, '0')}`,
  size: (index * 7) % 23,
}));

const columns: ListColumn<Row>[] = [
  { id: 'name', header: 'Nom', cell: (row) => row.name, sortValue: (row) => row.name },
  { id: 'size', header: 'Taille', cell: (row) => row.size, sortValue: (row) => row.size },
];

const list = (props: Partial<Parameters<typeof ResourceListPage<Row>>[0]> = {}) =>
  renderWithProviders(
    <ResourceListPage<Row>
      title="Ressources"
      state={{ isPending: false, data: asPage(rows) }}
      columns={columns}
      rowKey={(row) => row.id}
      pagination={{ mode: 'client', size: 10 }}
      {...props}
    />,
  );

const names = () =>
  screen
    .getAllByRole('row')
    .slice(1)
    .map((row) => within(row).getAllByRole('cell')[0]?.textContent);

describe('ResourceListPage', () => {
  it('server filters: placed before the search, and always visible, even on an empty result', () => {
    const serverFilters = <button type="button">period</button>;
    const { rerender } = list({
      serverFilters,
      search: { text: (row) => row.name },
    });
    const slot = screen.getByTestId('resource-list-server-filters');
    expect(within(slot).getByRole('button', { name: 'period' })).toBeTruthy();
    // Before the search in document order.
    const search = screen.getByTestId('resource-list-search');
    expect(slot.compareDocumentPosition(search) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();

    // Empty result (server filter too strict): the search disappears, the server filters remain.
    rerender(
      <ResourceListPage<Row>
        title="Ressources"
        state={{ isPending: false, data: asPage([]) }}
        columns={columns}
        rowKey={(row) => row.id}
        serverFilters={serverFilters}
        search={{ text: (row) => row.name }}
      />,
    );
    expect(screen.getByTestId('resource-list-server-filters')).toBeTruthy();
    expect(screen.queryByTestId('resource-list-search')).toBeNull();
  });

  it('without server filters, no slot is rendered (backward compatible)', () => {
    list({ search: { text: (row) => row.name } });
    expect(screen.queryByTestId('resource-list-server-filters')).toBeNull();
    expect(screen.getByTestId('resource-list-search')).toBeTruthy();
  });

  it('shows a skeleton while loading, not an empty table', () => {
    list({ state: { isPending: true } });
    expect(screen.getByTestId('resource-loading')).toBeTruthy();
    expect(screen.queryByRole('table')).toBeNull();
  });

  it('paginates in memory: 10 rows, then the next page', () => {
    list();
    expect(names()).toHaveLength(10);
    expect(screen.getByTestId('resource-list-range').textContent).toContain('1');
    fireEvent.click(screen.getByTestId('resource-list-next'));
    expect(names()[0]).toBe('resource-10');
  });

  it('paginates server-side without re-slicing the received page', () => {
    const pages: number[] = [];
    list({
      state: { isPending: false, data: { items: rows.slice(0, 10), total: 23, page: 0, size: 10, pages: 3 } },
      pagination: { mode: 'server', page: 0, size: 10, onPageChange: (next) => pages.push(next) },
    });
    expect(names()).toHaveLength(10);
    fireEvent.click(screen.getByTestId('resource-list-next'));
    expect(pages).toEqual([1]);
  });

  it('sorts in memory on a header click, then reverses', () => {
    list();
    fireEvent.click(screen.getByTestId('resource-list-sort-size'));
    expect(names()[0]).toBe('resource-00');
    fireEvent.click(screen.getByTestId('resource-list-sort-size'));
    // size = (index × 7) % 23: the maximum (22) falls on index 13.
    expect(names()[0]).toBe('resource-13');
  });

  it('filters by search and offers to clear when nothing matches anymore', () => {
    list({ search: { text: (row) => row.name } });
    fireEvent.change(screen.getByTestId('resource-list-search'), { target: { value: 'resource-07' } });
    expect(names()).toEqual(['resource-07']);
    fireEvent.change(screen.getByTestId('resource-list-search'), { target: { value: 'zzz' } });
    expect(screen.getByTestId('resource-state-no-results')).toBeTruthy();
    fireEvent.click(screen.getByTestId('resource-list-clear-filters'));
    expect(names()).toHaveLength(10);
  });

  it('shows the empty state, distinct from “no results”', () => {
    list({ state: { isPending: false, data: asPage([]) } });
    expect(screen.getByTestId('resource-state-empty')).toBeTruthy();
  });

  it('a 501 feature_disabled becomes “feature unavailable”, not an error', () => {
    list({
      state: {
        isPending: false,
        error: new ApiError(501, { code: 'feature_disabled', reason: 'Disabled here.' }),
      },
    });
    expect(screen.getByTestId('resource-state-unavailable')).toBeTruthy();
    expect(screen.getByText('Disabled here.')).toBeTruthy();
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('a 403 becomes “access denied”', () => {
    list({ state: { isPending: false, error: new ApiError(403, { code: 'forbidden' }) } });
    expect(screen.getByTestId('resource-state-forbidden')).toBeTruthy();
  });

  it('a read 403 (ccfeabee): the translated text alone, never the English message of the contract', () => {
    const message = 'You need at one of the following action: /tenant/admin';
    list({ state: { isPending: false, error: new ApiError(403, { code: 'UNAUTHORIZED', message }) } });
    expect(screen.getByTestId('resource-state-forbidden')).toBeTruthy();
    expect(screen.queryByText(message)).toBeNull();
  });

  it('without the read permission, the list is not rendered at all', () => {
    list({ permission: { permission: '/project/read', resource: { type: 'tenant', id: 't1' } } });
    // Outside PermissionsProvider, `usePermission` refuses: that is the expected fail-closed.
    expect(screen.getByTestId('resource-state-forbidden')).toBeTruthy();
    expect(screen.queryByRole('table')).toBeNull();
  });
});
