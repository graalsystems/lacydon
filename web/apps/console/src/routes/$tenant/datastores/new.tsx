// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { DataStoreCreatePage } from '@/features/data/datastores/datastore-create-page';
import { ConsoleShell } from '@/features/shell/console-shell';
import { searchText } from '@/lib/valid-search';

/** New managed store (ADR 0120): engine, placement, replication bounded by the policy, cost. */
export const Route = createFileRoute('/$tenant/datastores/new')({
  validateSearch: (search: Record<string, unknown>): { project?: string } => {
    const project = searchText(search['project']);
    return project ? { project } : {};
  },
  component: DataStoreCreateRoute,
});

function DataStoreCreateRoute() {
  const { tenant } = Route.useParams();
  const { project } = Route.useSearch();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="datastores"
      crumbs={[{ label: t('nav.items.datastores') }, { label: t('datastores.new') }]}
    >
      <DataStoreCreatePage tenantId={tenant} {...(project ? { projectId: project } : {})} />
    </ConsoleShell>
  );
}
