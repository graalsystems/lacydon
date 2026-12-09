// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { projectQuery } from '@/api/queries';
import { PageHeader, ResourceForm } from '@/components/patterns';
import { resourceDefaults, resourceFields, resourceSchema, toCreatePayload } from '../ml-forms';
import {
  createExperiment,
  experimentHref,
  experimentKeys,
  experimentsHref,
  type ContractExperiment,
} from './experiment-api';

/**
 * Expérience — création (porting README #80). Le formulaire legacy n'avait été vérifié que par son
 * existence (brief `experiences.md`, « Ce que je n'ai pas lu ») : celui-ci porte ce que le contrat
 * accepte d'un humain — nom, description, étiquettes. Le propriétaire et le projet sont posés par le
 * backend. La création ouvre l'expérience créée.
 */
export function ExperimentCreatePage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const project = useQuery(projectQuery(tenantId, projectId));

  const create = useMutation({
    mutationFn: (payload: ContractExperiment) => createExperiment(projectId, payload),
    onSuccess: async (created) => {
      toast.success(t('ml.experiments.created', { name: created.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: experimentKeys.all(tenantId, projectId) });
      await navigate({
        to: created.id
          ? experimentHref(tenantId, projectId, created.id)
          : experimentsHref(tenantId, projectId),
      });
    },
  });

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader
        title={t('ml.experiments.newTitle')}
        description={
          project.data?.name
            ? t('ml.experiments.newSubtitle', { project: project.data.name })
            : t('ml.experiments.newSubtitle', { context: 'unnamed' })
        }
      />
      <ResourceForm
        mode="create"
        schema={resourceSchema}
        fields={resourceFields('experiment', t)}
        initialValues={resourceDefaults()}
        toPayload={toCreatePayload}
        onCreate={(payload) => create.mutateAsync(payload as ContractExperiment)}
        onCancel={() => void navigate({ to: experimentsHref(tenantId, projectId) })}
        permission={{ permission: '/experiment/create', resource: { type: 'project', id: projectId } }}
        testId="experiment-form"
      />
    </div>
  );
}
