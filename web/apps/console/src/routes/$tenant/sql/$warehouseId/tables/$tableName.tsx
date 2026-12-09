// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { WarehouseTablePage } from '@/features/data/warehouses/warehouse-table-page';
import { EntityName } from '@/features/references/entity-ref';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * Une table d'un entrepôt : colonnes et aperçu paginé, par `POST /datawarehouses/{id}/queries`.
 * `tableName` est `schéma.table` (entrepôt sans schéma déclaré) ou le nom seul.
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
