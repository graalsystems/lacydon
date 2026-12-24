// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { ConsoleShell } from '@/features/shell/console-shell';
import { ProjectResolver } from '@/features/shell/project-resolver';

/**
 * `/$tenant/overview` — entry point after sign-in. The overview is that of a PROJECT:
 * this route redirects to `/$tenant/projects/$projectId` (last opened project, otherwise the
 * first), or shows the empty state of a tenant that has no project yet.
 */
export const Route = createFileRoute('/$tenant/overview')({ component: OverviewRoute });

function OverviewRoute() {
  const { tenant } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell tenantId={tenant} activeItem="overview" crumbs={[{ label: t('nav.items.overview') }]}>
      <ProjectResolver tenantId={tenant} section="overview" />
    </ConsoleShell>
  );
}
