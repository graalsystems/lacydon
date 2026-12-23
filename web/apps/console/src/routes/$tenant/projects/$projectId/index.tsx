// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { OverviewPage } from '@/features/overview/overview-page';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * Overview of a project — `docs/porting/wave-1/project-overview.md`, act 2 of the demo.
 * It is the canonical URL of the project: the project list, the creation form and the
 * "Overview" navigation entry lead there. The project is named by the project selector.
 */
export const Route = createFileRoute('/$tenant/projects/$projectId/')({ component: ProjectOverviewRoute });

function ProjectOverviewRoute() {
  const { tenant, projectId } = Route.useParams();

  return (
    <ConsoleShell tenantId={tenant} projectId={projectId} activeItem="overview" crumbs={[]}>
      <OverviewPage tenantId={tenant} projectId={projectId} />
    </ConsoleShell>
  );
}
