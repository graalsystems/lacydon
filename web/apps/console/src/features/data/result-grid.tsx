// SPDX-License-Identifier: Apache-2.0
import type { ReactNode } from 'react';
import { asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { cellText } from './warehouses/sql-query';

type Row = { index: number; cells: unknown[] };

/**
 * Des lignes rendues par le serveur (aperçu d'une connexion, d'une étape low-code) : colonnes
 * construites depuis la réponse, tableau par `ResourceListPage` comme le résultat d'une requête SQL
 * (`sql-query-page.tsx`) — aucune grille écrite à la main. Pagination en mémoire.
 */
export function ResultGrid({
  title,
  meta,
  columns,
  rows,
  empty,
  testId,
}: {
  title: string;
  meta?: ReactNode;
  columns: { name?: string | undefined; type?: string | undefined }[];
  rows: unknown[][];
  empty: { title: string; description?: string };
  testId: string;
}) {
  const listColumns: ListColumn<Row>[] = columns.map((column, index) => ({
    id: `c${index}`,
    header: column.name ?? `#${index + 1}`,
    sortValue: (row) => {
      const value = row.cells[index];
      return typeof value === 'number' || typeof value === 'string' ? value : cellText(value);
    },
    cell: (row) => <span className="font-mono text-xs">{cellText(row.cells[index])}</span>,
  }));
  return (
    <ResourceListPage<Row>
      title={title}
      {...(meta === undefined ? {} : { meta })}
      state={{ isPending: false, data: asPage(rows.map((cells, index) => ({ index, cells }))) }}
      columns={listColumns}
      rowKey={(row) => String(row.index)}
      pagination={{ mode: 'client', size: 50 }}
      empty={empty}
      testId={testId}
    />
  );
}
