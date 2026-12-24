// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { WarehouseTablePage } from '@/features/data/warehouses/warehouse-table-page';
import { EntityName } from '@/features/references/entity-ref';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * A table of a warehouse: columns and paginated preview, via `POST /datawarehouses/{id}/queries`.
 * `tableName` is the name `GET /datawarehouses/{id}/tables` gives: `catalog.schema.table`, `schema.table` or the
 * name alone (table-identifier.ts).
 */
export const Route = createFileRoute('/$tenant/sql/$warehouseId/tables/$tableName')({
  component: WarehouseTableRoute,
});

function WarehouseTableRoute() {
  const { tenant, warehouseId, tableName } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="sql"
      crumbs={[
        { label: t('nav.items.sql') },
        { label: <EntityName tenantId={tenant} kind="warehouse" id={warehouseId} /> },
        { label: tableName },
      ]}
    >
      <WarehouseTablePage tenantId={tenant} warehouseId={warehouseId} tableName={tableName} />
    </ConsoleShell>
  );
}
