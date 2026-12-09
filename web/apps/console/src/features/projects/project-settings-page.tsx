// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { deleteProject, patchProject } from '@/api/contract';
import { projectQuery, queryKeys } from '@/api/queries';
import { classifyError, errorDetail, PageHeader, ResourceForm, ResourceState } from '@/components/patterns';
import { DeleteAction } from '@/features/access/delete-action';
import { ProjectColorSection } from './project-color';
import {
  projectSettingsFields,
  projectSettingsSchema,
  projectSettingsValues,
  toProjectSettingsPayload,
} from './project-settings';

/**
 * Réglages d'un projet (porting README #27, legacy `project/configuration`) : la définition en JSON
 * Patch (`PATCH /projects/{id}`, droit `/project/edit`) et la suppression (`DELETE /projects/{id}`,
 * droit `/project/delete`, confirmation explicite), puis retour à la liste des projets.
 *
 * Le formulaire et le bouton passent par les patterns (`ResourceForm`, `DeleteAction`) : droits,
 * états, refus et 501 y sont déjà traités. La couleur du projet (`badge`) a sa propre section, entre
 * les deux (`project-color.tsx`, 2026-11-06).
 */
export function ProjectSettingsPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const project = useQuery(projectQuery(tenantId, projectId));
  const resource = { type: 'project', id: projectId };

  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchProject>[1]) => patchProject(projectId, operations),
    onSuccess: async (saved) => {
      toast.success(t('projectSettings.saved'));
      queryClient.setQueryData(queryKeys.project(tenantId, projectId), saved);
      await queryClient.invalidateQueries({ queryKey: queryKeys.projects(tenantId) });
    },
  });

  if (project.isPending) return <ResourceState kind="loading" rows={4} />;
  if (project.error)
    return (
      <ResourceState
        kind={classifyError(project.error)}
        detail={errorDetail(project.error)}
        error={project.error}
      />
    );
  if (!project.data?.id) return <ResourceState kind="not-found" />;
  const data = project.data;
  const name = data.name ?? projectId;

  return (
    <div className="mx-auto max-w-3xl space-y-8 px-6 py-5" data-testid="project-settings">
      <PageHeader
        title={t('projectSettings.title')}
        description={t('projectSettings.subtitle', { project: name })}
      />
      <ResourceForm
        // Une nouvelle version du projet (après enregistrement) repart de ses valeurs.
        key={data.updated ?? ''}
        mode="edit"
        original={data}
        schema={projectSettingsSchema()}
        fields={projectSettingsFields(t)}
        initialValues={projectSettingsValues(data)}
        toPayload={(values) => toProjectSettingsPayload(data, values)}
        onPatch={(operations) => save.mutateAsync(operations)}
        permission={{ permission: '/project/edit', resource }}
        testId="project-settings-form"
      />
      <ProjectColorSection key={data.badge ?? ''} tenantId={tenantId} project={data} />
      <section
        aria-labelledby="project-danger-title"
        className="space-y-3 rounded-xl border border-danger/30 px-4 py-4"
        data-testid="project-danger"
      >
        <div className="space-y-1">
          <h2 id="project-danger-title" className="text-body font-semibold text-foreground">
            {t('projectSettings.danger.title')}
          </h2>
          <p className="text-control text-muted-foreground">{t('projectSettings.danger.description')}</p>
        </div>
        <DeleteAction
          label={t('projectSettings.delete')}
          confirm={t('projectSettings.confirmDelete', { name })}
          deleted={t('projectSettings.deleted', { name })}
          permission="/project/delete"
          resource={resource}
          remove={() => deleteProject(projectId)}
          invalidate={[queryKeys.projects(tenantId)]}
          backTo={`/${tenantId}/projects`}
          testId="project-delete"
        />
      </section>
    </div>
  );
}
