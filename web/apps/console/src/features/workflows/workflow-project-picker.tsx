// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link, Navigate } from '@tanstack/react-router';
import { FolderIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { projectsQuery } from '@/api/queries';
import { classifyError, errorDetail, PageHeader, ResourceState } from '@/components/patterns';
import { recallProject, rememberedOrOnlyProject } from '@/features/shell/current-project';
import { ProjectResolver } from '@/features/shell/project-resolver';

/**
 * `/$tenant/workflows/editor` — « Nouveau workflow » hors d'un projet (palette ⌘K) : un workflow vit dans
 * un projet, l'éditeur s'ouvre donc dans le dernier projet ouvert, ou dans le seul ; sinon on le choisit.
 */
export function WorkflowProjectPicker({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const projects = useQuery(projectsQuery(tenantId));

  if (projects.isPending) return <ResourceState kind="loading" rows={4} />;
  if (projects.error)
    return (
      <ResourceState
        kind={classifyError(projects.error)}
        detail={errorDetail(projects.error)}
        error={projects.error}
      />
    );

  const items = projects.data.items.filter((project): project is typeof project & { id: string } =>
    Boolean(project.id),
  );
  // Aucun projet : l'état vide du locataire, qui propose d'en créer un.
  if (items.length === 0) return <ProjectResolver tenantId={tenantId} section="workflows" />;
  const target = rememberedOrOnlyProject(
    items.map((project) => project.id),
    recallProject(tenantId),
  );
  const targetHref: string = `/${tenantId}/projects/${target}/workflows/editor`;
  if (target) return <Navigate to={targetHref} replace />;

  return (
    <div className="space-y-4" data-testid="workflow-project-picker">
      <PageHeader title={t('workflowEditor.picker.title')} description={t('workflowEditor.picker.help')} />
      <ul className="grid gap-2 sm:grid-cols-2 lg:grid-cols-3">
        {items.map((project) => {
          const href: string = `/${tenantId}/projects/${project.id}/workflows/editor`;
          return (
            <li key={project.id}>
              <Link
                to={href}
                className="flex items-start gap-3 rounded-xl border bg-surface-1 px-4 py-3 hover:bg-surface-2"
                data-testid={`workflow-project-${project.id}`}
              >
                <FolderIcon className="mt-0.5 size-4 text-muted-foreground" aria-hidden />
                <span className="min-w-0">
                  <span className="block truncate text-control font-medium text-foreground">
                    {project.name ?? project.id}
                  </span>
                  <span className="block truncate text-2xs text-muted-foreground">
                    {project.description ?? project.id}
                  </span>
                </span>
              </Link>
            </li>
          );
        })}
      </ul>
    </div>
  );
}
