// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { SqlQueryPage } from '@/features/data/warehouses/sql-query-page';
import { ConsoleShell } from '@/features/shell/console-shell';
import { EntityName } from '@/features/references/entity-ref';
import { searchText } from '@/lib/valid-search';

/**
 * SQL query on a warehouse — `POST /datawarehouses/{id}/queries` (ADR 0020 §5). `?sql=` prefills
 * the query ("Query in the SQL editor" of a catalog table); nothing is sent without a click.
 */
export const Route = createFileRoute('/$tenant/sql/$warehouseId/query')({
  validateSearch: (search: Record<string, unknown>): { sql?: string } => {
    const sql = searchText(search['sql']).slice(0, 10_000);
    return sql.trim() ? { sql } : {};
  },
  component: SqlQueryRoute,
});

function SqlQueryRoute() {
  const { tenant, warehouseId } = Route.useParams();
  const { sql } = Route.useSearch();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="sql"
      crumbs={[
        { label: t('nav.items.sql') },
        { label: <EntityName tenantId={tenant} kind="warehouse" id={warehouseId} /> },
        { label: t('data.sql.title') },
      ]}
    >
      <SqlQueryPage tenantId={tenant} warehouseId={warehouseId} {...(sql ? { initialSql: sql } : {})} />
    </ConsoleShell>
  );
}
