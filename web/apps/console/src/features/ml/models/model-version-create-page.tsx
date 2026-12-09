// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { classifyError, errorDetail, PageHeader, ResourceForm, ResourceState } from '@/components/patterns';
import { experimentQuery, experimentRunQuery } from '../experiments/experiment-api';
import { toVersionPayload, versionDefaults, versionFields, versionSchema } from '../ml-forms';
import {
  createModelVersion,
  modelHref,
  modelKeys,
  modelQuery,
  modelVersionHref,
  modelVersionsQuery,
  type ContractModelVersion,
  modelProject,
} from './model-api';
import { nextVersionName, type VersionOrigin } from './model-stage';

/** Run d'origine passé dans l'URL par « Enregistrer une version » (détail d'un run). */
export type VersionOriginSearch = { run?: string; experiment?: string; project?: string };

/**
 * Version de modèle — création (`createModelVersion`, JSON au contrat ; la façade MLflow appelle la
 * même opération). Sans routeur au backend aujourd'hui (revue DM-08) : l'écran suit le contrat.
 *
 * Le numéro proposé est le suivant (comme la façade MLflow). Venue d'un run, la version porte son
 * run d'origine dans `metadata` et sa source par défaut est l'artefact du run (`artifact_uri` +
 * `model/`, la convention de `mlflow.sklearn.log_model`).
 */
export function ModelVersionCreatePage({
  tenantId,
  modelId,
  origin: search,
}: {
  tenantId: string;
  modelId: string;
  origin: VersionOriginSearch;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const model = useQuery(modelQuery(tenantId, modelId));
  const versions = useQuery(modelVersionsQuery(tenantId, modelId));
  const fromRun = Boolean(search.run && search.experiment && search.project);
  const run = useQuery({
    ...experimentRunQuery(tenantId, search.project ?? '', search.experiment ?? '', search.run ?? ''),
    enabled: fromRun,
  });
  const experiment = useQuery({
    ...experimentQuery(tenantId, search.project ?? '', search.experiment ?? ''),
    enabled: fromRun,
  });
  const origin: VersionOrigin = fromRun
    ? { runId: search.run!, experimentId: search.experiment!, projectId: search.project! }
    : {};

  const create = useMutation({
    mutationFn: (payload: ContractModelVersion) => createModelVersion(modelId, payload),
    onSuccess: async (created) => {
      toast.success(t('ml.versions.created', { name: created.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: modelKeys.versions(tenantId, modelId) });
      await navigate({
        to: created.id ? modelVersionHref(tenantId, modelId, created.id) : modelHref(tenantId, modelId),
      });
    },
  });

  const loading = versions.isPending || (fromRun && run.isPending);
  const failure = versions.error;
  const source = run.data?.artifact_uri ? `${run.data.artifact_uri.replace(/\/?$/u, '/')}model/` : '';

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader
        title={t('ml.versions.newTitle', { model: model.data?.name ?? modelId })}
        description={t('ml.versions.newSubtitle')}
      />
      {fromRun && (
        <p
          className="rounded-lg border bg-surface-1 px-3 py-2 text-control text-muted-foreground"
          data-testid="version-origin"
        >
          {t('ml.versions.fromRun', {
            run: run.data?.name ?? search.run ?? '',
            experiment: experiment.data?.name ?? search.experiment ?? '',
          })}
        </p>
      )}
      {loading ? (
        <ResourceState kind="loading" rows={3} />
      ) : failure ? (
        <ResourceState kind={classifyError(failure)} detail={errorDetail(failure)} error={failure} />
      ) : (
        <ResourceForm
          mode="create"
          schema={versionSchema}
          fields={versionFields(t)}
          initialValues={versionDefaults(nextVersionName(versions.data?.items ?? []), source)}
          toPayload={(values) => toVersionPayload(values, origin)}
          onCreate={(payload) => create.mutateAsync(payload as ContractModelVersion)}
          onCancel={() => void navigate({ to: modelHref(tenantId, modelId) })}
          permission={{
            permission: '/experiment/edit',
            resource: { type: 'project', id: modelProject(modelId) },
          }}
          testId="version-form"
        />
      )}
    </div>
  );
}
