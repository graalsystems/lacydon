// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { ConsoleShell } from '@/features/shell/console-shell';
import { ProjectResolver } from '@/features/shell/project-resolver';

/**
 * `/$tenant/triggers` — "Triggers" entry outside a project: redirects to
 * `/$tenant/projects/$projectId/triggers` (a trigger is held by a project in the contract).
 */
export const Route = createFileRoute('/$tenant/triggers/')({ component: TriggersRoute });

function TriggersRoute() {
  const { tenant } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell tenantId={tenant} activeItem="triggers" crumbs={[{ label: t('nav.items.triggers') }]}>
      <ProjectResolver tenantId={tenant} section="triggers" />
    </ConsoleShell>
  );
}
