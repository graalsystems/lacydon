// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { DataStoresPage } from '@/features/data/datastores/datastores-page';
import { ConsoleShell } from '@/features/shell/console-shell';

/** Entrée « Stockage » de la navigation : les magasins gérés non SQL (ADR 0120). */
export const Route = createFileRoute('/$tenant/datastores/')({ component: DataStoresRoute });

function DataStoresRoute() {
  const { tenant } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell tenantId={tenant} activeItem="datastores" crumbs={[{ label: t('nav.items.datastores') }]}>
      <DataStoresPage tenantId={tenant} />
    </ConsoleShell>
  );
}
