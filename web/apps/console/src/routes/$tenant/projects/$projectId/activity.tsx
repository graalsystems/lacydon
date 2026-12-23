// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { ProjectActivityPage } from '@/features/social/project-activity-page';
import { ConsoleShell } from '@/features/shell/console-shell';

/** Activity of a project (#52): feed, reactions, comments, subscription. Entry: "Activity" of the overview. */
export const Route = createFileRoute('/$tenant/projects/$projectId/activity')({
  component: ProjectActivityRoute,
});

function ProjectActivityRoute() {
  const { tenant, projectId } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      projectId={projectId}
      activeItem="overview"
      crumbs={[{ label: t('social.page.title') }]}
    >
      <ProjectActivityPage tenantId={tenant} projectId={projectId} />
    </ConsoleShell>
  );
}
