// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { classifyError, errorDetail, PageHeader, ResourceForm, ResourceState } from '@/components/patterns';
import { projectsQuery } from '@/api/queries';
import { modelCreateFields, modelCreateSchema, resourceDefaults, toCreatePayload } from '../ml-forms';
import { createModel, modelHref, modelKeys, modelsHref, type ContractModel } from './model-api';

/**
 * Modèle — création (`createModel`). Le registre est celui de MLflow (ADR 0042 §1) : un modèle
 * appartient à un PROJET, choisi ici parmi ceux que l'utilisateur lit, et le droit de créer est
 * `/experiment/edit` sur CE projet. Le formulaire ne pose donc pas de garde a priori (le projet n'est
 * pas encore choisi) : un refus du backend (403) s'affiche dans son bandeau.
 */
export function ModelCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const projects = useQuery(projectsQuery(tenantId));

  const create = useMutation({
    mutationFn: (payload: ContractModel) => createModel(payload),
    onSuccess: async (created) => {
      toast.success(t('ml.models.created', { name: created.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: modelKeys.all(tenantId) });
      await navigate({ to: created.id ? modelHref(tenantId, created.id) : modelsHref(tenantId) });
    },
  });

  const options = (projects.data?.items ?? [])
    .filter((project) => typeof project.id === 'string')
    .map((project) => ({ value: project.id as string, label: project.name ?? (project.id as string) }));

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('ml.models.newTitle')} description={t('ml.models.newSubtitle')} />
      {projects.isPending ? (
        <ResourceState kind="loading" rows={3} />
      ) : projects.error ? (
        <ResourceState
          kind={classifyError(projects.error)}
          detail={errorDetail(projects.error)}
          error={projects.error}
        />
      ) : (
        <ResourceForm
          mode="create"
          schema={modelCreateSchema}
          fields={modelCreateFields(t, options)}
          initialValues={{ ...resourceDefaults(), project_id: options.length === 1 ? options[0]!.value : '' }}
          toPayload={toCreatePayload}
          onCreate={(payload) => create.mutateAsync(payload as ContractModel)}
          onCancel={() => void navigate({ to: modelsHref(tenantId) })}
          testId="model-form"
        />
      )}
    </div>
  );
}
