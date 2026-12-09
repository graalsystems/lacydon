// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { DataStoreCreatePage } from '@/features/data/datastores/datastore-create-page';
import { ConsoleShell } from '@/features/shell/console-shell';

/** Nouveau magasin géré (ADR 0120) : moteur, placement, réplication bornée par la politique, coût. */
export const Route = createFileRoute('/$tenant/datastores/new')({
  validateSearch: (search: Record<string, unknown>): { project?: string } =>
    typeof search['project'] === 'string' && search['project'] ? { project: search['project'] } : {},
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
