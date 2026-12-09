// SPDX-License-Identifier: Apache-2.0
import type { ReactNode } from 'react';
import { ResourceListPage, type ListColumn } from '@/components/patterns';
import { cellText } from './warehouses/sql-query';

type Row = { index: number; cells: unknown[] };

/**
 * Des lignes lues PAGE PAR PAGE côté serveur (aperçu d'une table, d'un fichier) : `ResourceListPage` en
 * mode serveur. Le serveur ne rend pas de total, seulement `truncated` (« des lignes suivent ») : le
 * pied de page reçoit un total plancher (les lignes vues + 1 s'il en reste), jamais un faux compte exact.
 */
export function PagedPreview({
  title,
  meta,
  columns,
  rows,
  page,
  size,
  truncated,
  isPending,
  error,
  onPageChange,
  empty,
  testId,
}: {
  title: string;
  meta?: ReactNode;
  columns: { name?: string | undefined; type?: string | undefined }[];
  rows: unknown[][];
  page: number;
  size: number;
  truncated: boolean;
  isPending: boolean;
  error?: unknown;
  onPageChange: (page: number) => void;
  empty: { title: string; description?: string };
  testId: string;
}) {
  const listColumns: ListColumn<Row>[] = columns.map((column, index) => ({
    id: `c${index}`,
    header: column.name ?? `#${index + 1}`,
    cell: (row) => <span className="font-mono text-xs">{cellText(row.cells[index])}</span>,
  }));
  const items = rows.map((cells, index) => ({ index: page * size + index, cells }));
  const seen = page * size + items.length;
  return (
    <ResourceListPage<Row>
      title={title}
      {...(meta === undefined ? {} : { meta })}
      state={{
        isPending,
        error,
        data: {
          items,
          total: truncated ? seen + 1 : seen,
          page,
          size,
          pages: truncated ? page + 2 : page + 1,
        },
      }}
      columns={listColumns}
      rowKey={(row) => String(row.index)}
      pagination={{ mode: 'server', page, size, onPageChange }}
      empty={empty}
      testId={testId}
    />
  );
}
