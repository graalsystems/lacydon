// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { WarehouseCreatePage } from '@/features/data/warehouses/warehouse-create-page';
import { ConsoleShell } from '@/features/shell/console-shell';

/** New SQL warehouse (porting README #74): dedicated Trino (ADR 0104), managed database or external database. */
export const Route = createFileRoute('/$tenant/sql/new')({ component: WarehouseCreateRoute });

function WarehouseCreateRoute() {
  const { tenant } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="sql"
      crumbs={[{ label: t('nav.items.sql') }, { label: t('warehouseManage.new') }]}
    >
      <WarehouseCreatePage tenantId={tenant} />
    </ConsoleShell>
  );
}
