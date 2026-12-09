// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { fireEvent, screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { renderWithProviders } from '@/test/render';
import { asPage, ResourceListPage, type ListColumn } from './resource-list-page';

type Row = { id: string; name: string; size: number };

const rows: Row[] = Array.from({ length: 23 }, (_, index) => ({
  id: `r${index}`,
  name: `ressource-${String(index).padStart(2, '0')}`,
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
  it('filtres serveur : placés avant la recherche, et toujours visibles, même sur un résultat vide', () => {
    const serverFilters = <button type="button">période</button>;
    const { rerender } = list({
      serverFilters,
      search: { text: (row) => row.name },
    });
    const slot = screen.getByTestId('resource-list-server-filters');
    expect(within(slot).getByRole('button', { name: 'période' })).toBeTruthy();
    // Avant la recherche dans l'ordre du document.
    const search = screen.getByTestId('resource-list-search');
    expect(slot.compareDocumentPosition(search) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();

    // Résultat vide (filtre serveur trop strict) : la recherche disparaît, les filtres serveur restent.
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

  it('sans filtres serveur, aucun emplacement n’est rendu (rétrocompatible)', () => {
    list({ search: { text: (row) => row.name } });
    expect(screen.queryByTestId('resource-list-server-filters')).toBeNull();
    expect(screen.getByTestId('resource-list-search')).toBeTruthy();
  });

  it('affiche un squelette pendant le chargement, pas un tableau vide', () => {
    list({ state: { isPending: true } });
    expect(screen.getByTestId('resource-loading')).toBeTruthy();
    expect(screen.queryByRole('table')).toBeNull();
  });

  it('pagine en mémoire : 10 lignes, puis la page suivante', () => {
    list();
    expect(names()).toHaveLength(10);
    expect(screen.getByTestId('resource-list-range').textContent).toContain('1');
    fireEvent.click(screen.getByTestId('resource-list-next'));
    expect(names()[0]).toBe('ressource-10');
  });

  it('pagine côté serveur sans re-trancher la page reçue', () => {
    const pages: number[] = [];
    list({
      state: { isPending: false, data: { items: rows.slice(0, 10), total: 23, page: 0, size: 10, pages: 3 } },
      pagination: { mode: 'server', page: 0, size: 10, onPageChange: (next) => pages.push(next) },
    });
    expect(names()).toHaveLength(10);
    fireEvent.click(screen.getByTestId('resource-list-next'));
    expect(pages).toEqual([1]);
  });

  it('trie en mémoire au clic sur l’en-tête, puis inverse', () => {
    list();
    fireEvent.click(screen.getByTestId('resource-list-sort-size'));
    expect(names()[0]).toBe('ressource-00');
    fireEvent.click(screen.getByTestId('resource-list-sort-size'));
    // taille = (index × 7) % 23 : le maximum (22) tombe sur l'index 13.
    expect(names()[0]).toBe('ressource-13');
  });

  it('filtre par recherche et propose d’effacer quand plus rien ne correspond', () => {
    list({ search: { text: (row) => row.name } });
    fireEvent.change(screen.getByTestId('resource-list-search'), { target: { value: 'ressource-07' } });
    expect(names()).toEqual(['ressource-07']);
    fireEvent.change(screen.getByTestId('resource-list-search'), { target: { value: 'zzz' } });
    expect(screen.getByTestId('resource-state-no-results')).toBeTruthy();
    fireEvent.click(screen.getByTestId('resource-list-clear-filters'));
    expect(names()).toHaveLength(10);
  });

  it('montre l’état vide, distinct de « aucun résultat »', () => {
    list({ state: { isPending: false, data: asPage([]) } });
    expect(screen.getByTestId('resource-state-empty')).toBeTruthy();
  });

  it('un 501 feature_disabled devient « fonction indisponible », pas une erreur', () => {
    list({
      state: {
        isPending: false,
        error: new ApiError(501, { code: 'feature_disabled', reason: 'Coupée ici.' }),
      },
    });
    expect(screen.getByTestId('resource-state-unavailable')).toBeTruthy();
    expect(screen.getByText('Coupée ici.')).toBeTruthy();
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('un 403 devient « accès refusé »', () => {
    list({ state: { isPending: false, error: new ApiError(403, { code: 'forbidden' }) } });
    expect(screen.getByTestId('resource-state-forbidden')).toBeTruthy();
  });

  it('un 403 de lecture (ccfeabee) : le texte traduit seul, jamais le message anglais du contrat', () => {
    const message = 'You need at one of the following action: /tenant/admin';
    list({ state: { isPending: false, error: new ApiError(403, { code: 'UNAUTHORIZED', message }) } });
    expect(screen.getByTestId('resource-state-forbidden')).toBeTruthy();
    expect(screen.queryByText(message)).toBeNull();
  });

  it('sans le droit de lecture, la liste n’est pas rendue du tout', () => {
    list({ permission: { permission: '/project/read', resource: { type: 'tenant', id: 't1' } } });
    // Hors PermissionsProvider, `usePermission` refuse : c'est l'échec fermé attendu.
    expect(screen.getByTestId('resource-state-forbidden')).toBeTruthy();
    expect(screen.queryByRole('table')).toBeNull();
  });
});
