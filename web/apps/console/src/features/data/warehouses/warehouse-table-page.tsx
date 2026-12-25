// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { ArrowLeftIcon, DatabaseZapIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  idleWarehouse,
  isDataReadRefusal,
  PageHeader,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { PagedPreview } from '../paged-preview';
import { runQuery, type QueryResult } from './sql-query';
import { parseTableName, qualifiedName, selectAllSql } from './table-identifier';
import { warehouseQuery } from './warehouse-api';

/** Rows per page of a table preview. */
export const TABLE_PREVIEW_SIZE = 50;

/**
 * A table of a warehouse: its columns (`SHOW COLUMNS FROM`) and a paginated preview (`SELECT *`, page of
 * 50 rows read on the server side with `page`/`limit`). Both go through `POST /datawarehouses/{id}/queries`,
 * read-only, under the warehouse read permission: no extra operation in the contract.
 * "Query" opens the prefilled SQL editor (`?sql=`), identifiers quoted according to the engine.
 */
export function WarehouseTablePage({
  tenantId,
  warehouseId,
  tableName,
}: {
  tenantId: string;
  warehouseId: string;
  tableName: string;
}) {
  const { t } = useTranslation();
  const [page, setPage] = useState(0);
  const warehouse = useQuery(warehouseQuery(tenantId, warehouseId));
  const engine = warehouse.data?.options?.type;
  // The engine says how many names stand in front of the table: both queries wait for the warehouse, and show
  // its failure when it has one.
  const waiting = warehouse.isSuccess ? undefined : warehouse;
  const ref = parseTableName(tableName, engine);

  // The names of "SHOW COLUMNS" are read by the server, which quotes them itself: always double quotes.
  const describe = `SHOW COLUMNS FROM ${qualifiedName(ref, undefined)}`;
  const columns = useQuery({
    queryKey: [tenantId, 'datawarehouse', warehouseId, 'table', tableName, 'columns', engine ?? ''],
    queryFn: () => runQuery(warehouseId, { sql: describe, limit: 1000 }),
    enabled: warehouse.isSuccess,
    staleTime: 30_000,
  });
  const select = `SELECT * FROM ${qualifiedName(ref, engine)}`;
  const preview = useQuery({
    queryKey: [tenantId, 'datawarehouse', warehouseId, 'table', tableName, 'preview', engine ?? '', page],
    queryFn: () => runQuery(warehouseId, { sql: select, limit: TABLE_PREVIEW_SIZE, page }),
    enabled: warehouse.isSuccess,
    staleTime: 30_000,
  });

  const raw = (columns.data as QueryResult | undefined)?.rows ?? [];
  type Described = { name: string; type: string; extra: string };
  const rows: Described[] = raw.map((cells) => ({
    name: String(cells[0] ?? ''),
    type: String(cells[1] ?? ''),
    extra: [cells[2], cells[3]]
      .filter((value) => value !== null && value !== undefined && value !== '')
      .join(' · '),
  }));
  const columnList: ListColumn<Described>[] = [
    {
      id: 'name',
      header: t('data.warehouses.table.columns.name'),
      cell: (column) => <span className="font-mono text-xs">{column.name}</span>,
    },
    {
      id: 'type',
      header: t('data.warehouses.table.columns.type'),
      cell: (column) => (
        <Badge variant="secondary" className="font-mono">
          {column.type || '—'}
        </Badge>
      ),
    },
    {
      id: 'extra',
      header: t('data.warehouses.table.columns.extra'),
      cell: (column) => <span className="text-muted-foreground">{column.extra || '—'}</span>,
    },
  ];

  const data = preview.data;
  // One state for the page: its two panels ask the same engine.
  const idle = [columns.error, preview.error].find((error) => idleWarehouse(error));
  if (idle || isDataReadRefusal(columns.error) || isDataReadRefusal(preview.error))
    return (
      <div className="space-y-6 py-5" data-testid="warehouse-table">
        <div className="px-6">
          <PageHeader title={<span className="font-mono text-xl">{tableName}</span>} />
        </div>
        {idle ? (
          <ResourceState kind="busy" error={idle} />
        ) : (
          <ResourceState
            kind="forbidden"
            title={t('catalogAccess.refusal.title')}
            description={t('catalogAccess.refusal.table')}
          />
        )}
      </div>
    );
  return (
    <div className="space-y-6 py-5" data-testid="warehouse-table">
      <div className="px-6">
        <PageHeader
          title={<span className="font-mono text-xl">{tableName}</span>}
          description={t('data.warehouses.table.subtitle', { name: tableName })}
          actions={
            <>
              <Button asChild variant="outline" data-testid="warehouse-table-back">
                <Link
                  to="/$tenant/sql/$warehouseId"
                  params={{ tenant: tenantId, warehouseId }}
                  search={{ tab: 'tables' }}
                >
                  <ArrowLeftIcon />
                  {t('data.warehouses.table.back')}
                </Link>
              </Button>
              <Button asChild data-testid="warehouse-table-query">
                <Link
                  to="/$tenant/sql/$warehouseId/query"
                  params={{ tenant: tenantId, warehouseId }}
                  search={{ sql: selectAllSql(ref, engine, 100) }}
                >
                  <DatabaseZapIcon />
                  {t('data.warehouses.table.query')}
                </Link>
              </Button>
            </>
          }
        />
      </div>
      <ResourceListPage<Described>
        title={t('data.warehouses.table.columnsTitle')}
        state={{
          isPending: (waiting ?? columns).isPending,
          error: (waiting ?? columns).error,
          data: asPage(rows),
        }}
        columns={columnList}
        rowKey={(column) => column.name}
        pagination={{ mode: 'client', size: 50 }}
        empty={{
          title: t('data.warehouses.table.columnsEmpty.title'),
          description: t('data.warehouses.table.columnsEmpty.description'),
        }}
        testId="warehouse-table-columns"
      />
      <PagedPreview
        title={t('data.warehouses.table.previewTitle')}
        meta={
          data ? (
            <span
              className="inline-flex items-center gap-2 text-2xs text-muted-foreground"
              data-testid="warehouse-table-preview-meta"
            >
              {t('data.warehouses.table.previewMeta', {
                count: data.rows.length,
                ms: data.elapsed_ms ?? 0,
                page: page + 1,
              })}
              {data.truncated && <Badge variant="warning">{t('data.warehouses.table.more')}</Badge>}
            </span>
          ) : undefined
        }
        columns={data?.columns ?? []}
        rows={data?.rows ?? []}
        page={page}
        size={TABLE_PREVIEW_SIZE}
        truncated={Boolean(data?.truncated)}
        isPending={(waiting ?? preview).isPending}
        error={(waiting ?? preview).error}
        onPageChange={setPage}
        empty={{
          title: t('data.warehouses.table.previewEmpty.title'),
          description: t('data.warehouses.table.previewEmpty.description'),
        }}
        testId="warehouse-table-preview"
      />
    </div>
  );
}
