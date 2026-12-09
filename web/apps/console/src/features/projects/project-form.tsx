// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import { createProject, type ContractProject } from '@/api/contract';
import { queryKeys } from '@/api/queries';
import {
  labelsField,
  labelsPayload,
  labelsSchema,
  PageHeader,
  ResourceForm,
  type FieldSpec,
  type FormValues,
} from '@/components/patterns';
import { PROJECT_BADGES } from './badges';

/**
 * Écran de référence n°1 bis — **un formulaire de création**.
 * Brief : `docs/porting/vague-1/projets-liste.md` (route `/new/project`).
 *
 * Trois pièges du legacy traités ici, et c'est le modèle à suivre :
 *   - `badge` est requis côté produit (couleur du projet dans la navigation) ;
 *   - après création, on **invalide** `queryKeys.projects` avant de naviguer — le legacy appelait
 *     `sidebarService.forceRefreshProjects()` ;
 *   - la cible de navigation est `/$tenant/projects/$projectId`, pas le raccourci mono-projet.
 */
const schema = z.object({
  name: z.custom<string>(
    (value) => typeof value === 'string' && /^[a-z0-9][a-z0-9-]{1,62}$/u.test(value),
    'invalidName',
  ),
  badge: z.custom<string>((value) => typeof value === 'string' && value.length > 0, 'required'),
  labels: labelsSchema,
});

export function ProjectForm({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();

  const create = useMutation({
    mutationFn: (payload: unknown) => createProject(payload as Parameters<typeof createProject>[0]),
    onSuccess: async (project: ContractProject) => {
      toast.success(t('projects.created', { name: project.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: queryKeys.projects(tenantId) });
      if (project.id) await navigate({ to: `/${tenantId}/projects/${project.id}` });
    },
  });

  const fields: FieldSpec[] = [
    {
      name: 'name',
      kind: 'text',
      label: t('projects.fields.name'),
      description: t('projects.fields.nameHelp'),
      required: true,
      placeholder: 'conso-energie',
    },
    { name: 'description', kind: 'text', label: t('projects.fields.description') },
    {
      name: 'badge',
      kind: 'select',
      label: t('projects.fields.badge'),
      description: t('projects.fields.badgeHelp'),
      required: true,
      options: PROJECT_BADGES.map((badge) => ({ value: badge.value, label: t(badge.labelKey) })),
    },
    labelsField(t, t('projects.fields.labels')),
  ];

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('projects.newTitle')} description={t('projects.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: '', description: '', badge: 'primary', labels: {} } satisfies FormValues}
        toPayload={toPayload}
        onCreate={(payload) => create.mutateAsync(payload)}
        onCancel={() => void navigate({ to: `/${tenantId}/projects` })}
        permission={{ permission: '/project/create', resource: { type: 'tenant', id: tenantId } }}
        testId="project-form"
      />
    </div>
  );
}

function toPayload(values: FormValues) {
  const labels = labelsPayload(values['labels']);
  const description = typeof values['description'] === 'string' ? values['description'].trim() : '';
  return {
    name: String(values['name'] ?? '').trim(),
    badge: String(values['badge'] ?? ''),
    ...(description ? { description } : {}),
    ...(labels ? { labels } : {}),
  };
}
