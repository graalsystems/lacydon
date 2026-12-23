// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { ConsoleShell } from '@/features/shell/console-shell';
import { ProjectResolver } from '@/features/shell/project-resolver';

/**
 * `/$tenant/workflows` — entry outside a project: redirects to `/$tenant/projects/$projectId/workflows`.
 * It routes the "Workflows" navigation entry, inert until now for lack of a project.
 */
export const Route = createFileRoute('/$tenant/workflows/')({ component: WorkflowsRoute });

function WorkflowsRoute() {
  const { tenant } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell tenantId={tenant} activeItem="workflows" crumbs={[{ label: t('nav.items.workflows') }]}>
      <ProjectResolver tenantId={tenant} section="workflows" />
    </ConsoleShell>
  );
}
