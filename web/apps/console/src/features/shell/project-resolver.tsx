// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link, Navigate } from '@tanstack/react-router';
import { PlusIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { projectsQuery } from '@/api/queries';
import { Can, classifyError, errorDetail, ResourceState } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { pickProject, projectHref, recallProject, type ProjectSection } from './current-project';

/**
 * Navigation entry outside a project (`/$tenant/overview`, `/$tenant/jobs`, `/$tenant/workflows`):
 * it renders no project screen itself, it **redirects** to the project URL.
 *
 * Two defects of the "implicit first project" (27/09 review, CW-13) that it fixes:
 *   - on a tenant **without a project**, the old screen showed an endless skeleton
 *     (`isPending || !projectId`); here, an empty state that says what to do;
 *   - the chosen project appeared nowhere; here, it is in the URL and in the selector.
 */
export function ProjectResolver({ tenantId, section }: { tenantId: string; section: ProjectSection }) {
  const { t } = useTranslation();
  const projects = useQuery(projectsQuery(tenantId));

  if (projects.isPending) return <ResourceState kind="loading" rows={4} />;
  if (projects.error) {
    return (
      <ResourceState
        kind={classifyError(projects.error)}
        detail={errorDetail(projects.error)}
        error={projects.error}
      />
    );
  }

  const ids = projects.data.items.map((project) => project.id).filter((id): id is string => Boolean(id));
  const target = pickProject(ids, recallProject(tenantId));
  if (target) return <Navigate to={projectHref(tenantId, target, section)} replace />;

  const newProjectHref: string = `/${tenantId}/projects/new`;
  return (
    <div data-testid="tenant-empty">
      <ResourceState
        kind="empty"
        title={t('projects.emptyTenant.title')}
        description={t('projects.emptyTenant.description')}
        action={
          <Can permission="/project/create" resource={{ type: 'tenant', id: tenantId }} mode="disable">
            <Button asChild data-testid="tenant-empty-new-project">
              <Link to={newProjectHref}>
                <PlusIcon />
                {t('projects.new')}
              </Link>
            </Button>
          </Can>
        }
      />
    </div>
  );
}
