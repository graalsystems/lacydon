// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  isDataReadRefusal,
  PageHeader,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type FieldSpec,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { formatNumber } from '@/lib/format';
import {
  cellText,
  DEFAULT_LIMIT,
  MAX_LIMIT,
  querySchema,
  runQuery,
  toQueryInput,
  type QueryInput,
  type QueryResult,
} from './sql-query';
import { warehouseQuery } from './warehouse-api';

/**
 * SQL warehouse — query (act 5 of the demo): `POST /datawarehouses/{id}/queries`, in the contract
 * since 2026-10-01 (ADR 0020 §5). No more `sqlQueries` flag: the screen is open.
 *
 * Input goes through `ResourceForm` (a text field, a limit); the result through
 * `ResourceListPage`, columns built from the response. No hand-written grid.
 * An engine absent from the installation answers 501: the pattern displays it as "feature unavailable".
 */
export function SqlQueryPage({
  tenantId,
  warehouseId,
  initialSql,
}: {
  tenantId: string;
  warehouseId: string;
  /** Prefilled query (`?sql=` of the route): displayed, never run without a click. */
  initialSql?: string;
}) {
  return <SqlQuery tenantId={tenantId} warehouseId={warehouseId} initialSql={initialSql ?? ''} />;
}

type Row = { index: number; cells: unknown[] };

function SqlQuery({
  tenantId,
  warehouseId,
  initialSql,
}: {
  tenantId: string;
  warehouseId: string;
  initialSql: string;
}) {
  const { t, i18n } = useTranslation();
  const warehouse = useQuery(warehouseQuery(tenantId, warehouseId));
  const [result, setResult] = useState<{ input: QueryInput; data: QueryResult } | null>(null);

  const fields: FieldSpec[] = [
    {
      name: 'sql',
      kind: 'textarea',
      label: t('data.sql.fields.sql'),
      description: t('data.sql.fields.sqlHelp'),
      required: true,
      rows: 6,
      wide: true,
      placeholder: 'SELECT region, avg(tmoy) FROM temperature_quotidienne GROUP BY region',
    },
    {
      name: 'limit',
      kind: 'number',
      label: t('data.sql.fields.limit'),
      required: true,
      min: 1,
      max: MAX_LIMIT,
    },
  ];

  const columns: ListColumn<Row>[] = (result?.data.columns ?? []).map((column, index) => ({
    id: `c${index}`,
    header: column.name ?? `#${index + 1}`,
    sortValue: (row) => {
      const value = row.cells[index];
      return typeof value === 'number' || typeof value === 'string' ? value : cellText(value);
    },
    cell: (row) => <span className="font-mono text-xs">{cellText(row.cells[index])}</span>,
  }));
  const rows: Row[] = (result?.data.rows ?? []).map((cells, index) => ({ index, cells }));

  return (
    <div className="space-y-6 py-5">
      <div className="mx-auto max-w-4xl space-y-6 px-6">
        <PageHeader
          title={t('data.sql.title')}
          description={t('data.sql.subtitle', {
            name: warehouse.data?.name ?? warehouseId,
            limit: formatNumber(MAX_LIMIT, i18n.language),
          })}
        />
        {warehouse.data?.options?.type === 'trino' ? (
          // ADR 0029 (v1): a Trino warehouse carries the WHOLE tenant, not a project.
          <p data-testid="sql-scope-tenant" className="text-sm text-muted-foreground">
            {t('data.sql.scopeTenant')}
          </p>
        ) : null}
        <ResourceForm
          mode="create"
          schema={querySchema}
          fields={fields}
          initialValues={{ sql: initialSql, limit: DEFAULT_LIMIT }}
          toPayload={toQueryInput}
          // A refusal to read a table must not look like a broken query.
          mapServerError={(error) =>
            isDataReadRefusal(error) ? { message: t('catalogAccess.refusal.query') } : {}
          }
          submitLabel={t('data.sql.run')}
          onCreate={async (payload) => {
            const input = payload as QueryInput;
            setResult({ input, data: await runQuery(warehouseId, input) });
          }}
          permission={{
            permission: '/datawarehouse/read',
            resource: { type: 'datawarehouse', id: warehouseId },
          }}
          testId="sql-query-form"
        />
      </div>
      {result ? (
        <ResourceListPage<Row>
          title={t('data.sql.result')}
          meta={
            <span
              className="inline-flex items-center gap-2 text-2xs text-muted-foreground"
              data-testid="sql-result-meta"
            >
              {t('data.sql.resultMeta', { count: rows.length, ms: result.data.elapsed_ms ?? 0 })}
              {result.data.truncated && (
                <Badge variant="warning">{t('data.sql.truncated', { limit: result.input.limit })}</Badge>
              )}
            </span>
          }
          state={{ isPending: false, data: asPage(rows) }}
          columns={columns}
          rowKey={(row) => String(row.index)}
          pagination={{ mode: 'client', size: 50 }}
          empty={{ title: t('data.sql.empty.title'), description: t('data.sql.empty.description') }}
          testId="sql-result"
        />
      ) : (
        <div className="px-6">
          <ResourceState
            kind="empty"
            title={t('data.sql.idle.title')}
            description={t('data.sql.idle.description')}
          />
        </div>
      )}
    </div>
  );
}
