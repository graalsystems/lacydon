// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { ConsoleShell } from '@/features/shell/console-shell';
import { ProjectResolver } from '@/features/shell/project-resolver';

/**
 * `/$tenant/experiments` — "Experiments" entry outside a project: redirects to
 * `/$tenant/projects/$projectId/experiments` (experiments are held by a project in the contract).
 */
export const Route = createFileRoute('/$tenant/experiments/')({ component: ExperimentsRoute });

function ExperimentsRoute() {
  const { tenant } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell tenantId={tenant} activeItem="experiments" crumbs={[{ label: t('nav.items.experiments') }]}>
      <ProjectResolver tenantId={tenant} section="experiments" />
    </ConsoleShell>
  );
}
