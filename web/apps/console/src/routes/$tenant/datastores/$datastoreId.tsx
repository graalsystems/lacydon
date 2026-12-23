// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { DataStoreDetailPage } from '@/features/data/datastores/datastore-detail-page';
import { isDataStoreTab, type DataStoreTab } from '@/features/data/datastores/datastore-tabs';
import { EntityName } from '@/features/references/entity-ref';
import { ConsoleShell } from '@/features/shell/console-shell';

/** Detail of a managed store (ADR 0120); the active tab lives in the URL (`?tab=scale`). */
export const Route = createFileRoute('/$tenant/datastores/$datastoreId')({
  validateSearch: (search: Record<string, unknown>): { tab: DataStoreTab } => ({
    tab: isDataStoreTab(search['tab']) ? search['tab'] : 'summary',
  }),
  component: DataStoreRoute,
});

function DataStoreRoute() {
  const { tenant, datastoreId } = Route.useParams();
  const { tab } = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="datastores"
      crumbs={[
        { label: t('nav.items.datastores') },
        { label: <EntityName tenantId={tenant} kind="datastore" id={datastoreId} /> },
      ]}
    >
      <DataStoreDetailPage
        tenantId={tenant}
        datastoreId={datastoreId}
        tab={tab}
        onTabChange={(next) => void navigate({ search: { tab: next }, replace: true })}
      />
    </ConsoleShell>
  );
}
