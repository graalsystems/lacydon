// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { OpenWorkspaceRedirect } from '@/features/admin/workspaces/workspace-open';
import { ConsoleShell } from '@/features/shell/console-shell';
import { EntityName } from '@/features/references/entity-ref';

/** Ouvre l'espace dans cet onglet : la cible du renvoi de l'hôte d'un espace (navigation sans session). */
export const Route = createFileRoute('/$tenant/workspaces/$workspaceId_/open')({
  component: OpenWorkspaceRoute,
});

function OpenWorkspaceRoute() {
  const { tenant, workspaceId } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="jupyter"
      crumbs={[
        { label: t('admin.workspaces.title') },
        { label: <EntityName tenantId={tenant} kind="workspace" id={workspaceId} /> },
      ]}
    >
      <OpenWorkspaceRedirect tenantId={tenant} workspaceId={workspaceId} />
    </ConsoleShell>
  );
}
