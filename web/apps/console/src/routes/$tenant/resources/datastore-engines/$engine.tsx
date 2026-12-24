// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { DataStoreEnginePage } from '@/features/admin/datastore-engines/datastore-engine-pages';
import {
  isDataStoreEngineTab,
  type DataStoreEngineTab,
} from '@/features/admin/datastore-engines/engine-policy';
import { ConsoleShell } from '@/features/shell/console-shell';

/** Policy of ONE engine (ADR 0120, D4): platform default and override of the URL's tenant. */
export const Route = createFileRoute('/$tenant/resources/datastore-engines/$engine')({
  validateSearch: (search: Record<string, unknown>): { tab: DataStoreEngineTab } => ({
    tab: isDataStoreEngineTab(search['tab']) ? search['tab'] : 'summary',
  }),
  component: EngineRoute,
});

function EngineRoute() {
  const { tenant, engine } = Route.useParams();
  const { tab } = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="datastoreEngines"
      crumbs={[
        { label: t('nav.items.datastoreEngines') },
        { label: t(`datastores.engines.${engine}`, { defaultValue: engine }) },
      ]}
    >
      <DataStoreEnginePage
        tenantId={tenant}
        engine={engine}
        tab={tab}
        onTabChange={(next) => void navigate({ search: { tab: next }, replace: true })}
      />
    </ConsoleShell>
  );
}
