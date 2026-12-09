// SPDX-License-Identifier: Apache-2.0
import type { JsonPatchOperation } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { PlusIcon, Trash2Icon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  Can,
  errorDetail,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { DefinitionList, DefinitionRow, LabelChips } from '@/features/data/definition';
import { formatDate } from '@/features/data/format';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { formatRelative } from '@/lib/format';
import { experimentRunHref } from '../experiments/experiment-api';
import { resourceDefaults, resourceFields, resourceSchema, toEditPayload } from '../ml-forms';
import {
  deleteModel,
  modelKeys,
  modelQuery,
  modelsHref,
  modelVersionHref,
  modelVersionsQuery,
  patchModel,
  type ContractModel,
  type ContractModelVersion,
  modelProject,
} from './model-api';
import { hasRunLink, MODEL_STAGES, productionVersion, versionOrigin, versionStage } from './model-stage';
import { ModelStageBadge } from './model-stage-badge';
import { isModelTab, type ModelTab } from './model-tabs';
import { EntityName } from '@/features/references/entity-ref';

/**
 * Modèle — détail (net-new, porting README #83). Trois onglets : Versions (`findVersionsForModel`,
 * étape et run d'origine de chacune), Résumé (`findModelById`), Définition (`updateModel`, JSON
 * Patch — sans routeur au backend aujourd'hui, revue DM-08). L'en-tête dit quelle version est en
 * production : c'est la question qu'on pose à un registre.
 */
export function ModelDetailPage({
  tenantId,
  modelId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  modelId: string;
  tab: ModelTab;
  onTabChange: (tab: ModelTab) => void;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const model = useQuery(modelQuery(tenantId, modelId));
  const versions = useQuery(modelVersionsQuery(tenantId, modelId));
  const [confirm, setConfirm] = useState(false);
  const data = model.data;
  const name = data?.name ?? modelId;
  const production = productionVersion(versions.data?.items ?? []);

  const remove = useMutation({
    mutationFn: () => deleteModel(modelId),
    onSuccess: async () => {
      toast.success(t('ml.models.deleted', { name }));
      await navigate({ to: modelsHref(tenantId), replace: true });
      queryClient.removeQueries({ queryKey: modelKeys.model(tenantId, modelId) });
      await queryClient.invalidateQueries({ queryKey: modelKeys.all(tenantId) });
    },
    onError: (error) =>
      toast.error(
        t('ml.models.deleteFailed', { detail: errorDetail(error) ?? t('ml.common.unknownDetail') }),
      ),
  });

  const tabs: DetailTab[] = [
    {
      id: 'versions',
      label: t('ml.models.detail.tabs.versions'),
      content: () => <VersionsTab tenantId={tenantId} modelId={modelId} />,
    },
    {
      id: 'summary',
      label: t('ml.models.detail.tabs.summary'),
      content: () => (
        <SummaryTab
          tenantId={tenantId}
          modelId={modelId}
          model={data}
          versionCount={versions.data?.total}
          production={production}
        />
      ),
    },
    {
      id: 'definition',
      label: t('ml.models.detail.tabs.definition'),
      content: () => <DefinitionTab tenantId={tenantId} modelId={modelId} model={data} />,
    },
  ];

  return (
    <>
      <ResourceDetailPage
        title={<span className="font-mono">{name}</span>}
        description={data?.description ?? t('ml.models.detail.subtitle', { tenant: tenantId })}
        status={
          versions.isSuccess ? (
            <span className="text-2xs text-muted-foreground" data-testid="model-production">
              {production
                ? t('ml.models.detail.production', { version: production.name ?? production.id ?? '' })
                : t('ml.models.detail.noProduction')}
            </span>
          ) : undefined
        }
        backTo={modelsHref(tenantId)}
        backLabel={t('ml.models.title')}
        state={{
          isPending: model.isPending,
          error: model.error,
          found: !model.isSuccess || Boolean(data?.id),
        }}
        tabs={tabs}
        activeTab={tab}
        onTabChange={(next) => onTabChange(isModelTab(next) ? next : 'versions')}
        actions={
          <Can
            permission="/experiment/delete"
            resource={{ type: 'project', id: modelProject(modelId) }}
            mode="disable"
          >
            <Button
              variant="outline"
              className="text-danger-text"
              onClick={() => setConfirm(true)}
              data-testid="model-delete"
            >
              <Trash2Icon />
              {t('ml.models.delete')}
            </Button>
          </Can>
        }
        testId="model-detail"
      />
      <ConfirmDialog
        open={confirm}
        onOpenChange={setConfirm}
        title={t('ml.models.delete')}
        description={t('ml.models.confirmDelete', { name })}
        confirmLabel={t('ml.models.delete')}
        pending={remove.isPending}
        onConfirm={() => remove.mutate(undefined, { onSettled: () => setConfirm(false) })}
        testId="model-delete-dialog"
      />
    </>
  );
}

/**
 * Run d'origine d'une version : un lien vers son écran quand la version sait où il vit (projet,
 * expérience, run) ; l'onglet par défaut du run est celui des métriques.
 */
export function VersionRunLink({ tenantId, version }: { tenantId: string; version: ContractModelVersion }) {
  const origin = versionOrigin(version);
  if (hasRunLink(origin))
    return (
      <Link
        to={experimentRunHref(tenantId, origin.projectId, origin.experimentId, origin.runId)}
        className="text-xs text-foreground underline decoration-muted-foreground/60 underline-offset-2 hover:text-signal-text"
      >
        <EntityName
          tenantId={tenantId}
          kind="experimentRun"
          id={origin.runId}
          scope={{ projectId: origin.projectId, experimentId: origin.experimentId }}
          prefer="list"
        />
      </Link>
    );
  return <span className="font-mono text-xs text-muted-foreground">{origin.runId ?? '—'}</span>;
}

function VersionsTab({ tenantId, modelId }: { tenantId: string; modelId: string }) {
  const { t, i18n } = useTranslation();
  const versions = useQuery(modelVersionsQuery(tenantId, modelId));
  const now = new Date();

  const columns: ListColumn<ContractModelVersion>[] = [
    {
      id: 'name',
      header: t('ml.versions.columns.name'),
      sortValue: (version) => Number(version.name) || version.name || '',
      cell: (version) => (
        <span className="font-mono text-xs">{t('ml.versions.label', { name: version.name ?? '' })}</span>
      ),
    },
    {
      id: 'stage',
      header: t('ml.versions.columns.stage'),
      sortValue: (version) => MODEL_STAGES.indexOf(versionStage(version)),
      cell: (version) => <ModelStageBadge stage={versionStage(version)} />,
    },
    {
      id: 'run',
      header: t('ml.versions.columns.run'),
      cell: (version) => <VersionRunLink tenantId={tenantId} version={version} />,
    },
    {
      id: 'description',
      header: t('ml.versions.columns.description'),
      cell: (version) => (
        <span className="block max-w-80 truncate text-muted-foreground">{version.description ?? '—'}</span>
      ),
    },
    {
      id: 'created',
      header: t('ml.versions.columns.created'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (version) => version.created ?? '',
      cell: (version) => (
        <span className="text-muted-foreground">
          {version.created ? formatRelative(new Date(version.created), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractModelVersion>
      title={t('ml.versions.title')}
      description={t('ml.versions.description')}
      state={{ isPending: versions.isPending, error: versions.error, data: versions.data }}
      columns={columns}
      rowKey={(version) => version.id ?? version.name ?? ''}
      rowHref={(version) => (version.id ? modelVersionHref(tenantId, modelId, version.id) : undefined)}
      search={{
        placeholder: t('ml.versions.searchPlaceholder'),
        text: (version) => `${version.name ?? ''} ${version.description ?? ''}`,
      }}
      filters={[
        {
          id: 'stage',
          label: t('ml.versions.filters.stage'),
          options: MODEL_STAGES.map((stage) => ({ value: stage, label: t(`ml.stages.values.${stage}`) })),
          match: (version, value) => versionStage(version) === value,
        },
      ]}
      defaultSort={{ columnId: 'created', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      primaryAction={{
        label: t('ml.versions.new'),
        icon: PlusIcon,
        to: `/${tenantId}/models/${encodeURIComponent(modelId)}/versions/new`,
        permission: '/experiment/edit',
        resource: { type: 'project', id: modelProject(modelId) },
      }}
      empty={{ title: t('ml.versions.empty.title'), description: t('ml.versions.empty.description') }}
      testId="model-versions"
    />
  );
}

function SummaryTab({
  tenantId,
  modelId,
  model,
  versionCount,
  production,
}: {
  tenantId: string;
  modelId: string;
  model: ContractModel | undefined;
  versionCount: number | undefined;
  production: ContractModelVersion | undefined;
}) {
  const { t, i18n } = useTranslation();
  return (
    <DefinitionList testId="model-summary">
      <DefinitionRow label={t('ml.common.identifier')}>
        <span className="font-mono text-xs text-muted-foreground">{model?.id ?? modelId}</span>
      </DefinitionRow>
      <DefinitionRow label={t('ml.models.columns.name')}>
        <span className="font-mono text-xs">{model?.name ?? '—'}</span>
      </DefinitionRow>
      <DefinitionRow label={t('ml.models.detail.versionCount')}>{versionCount ?? '—'}</DefinitionRow>
      <DefinitionRow label={t('ml.models.detail.productionVersion')}>
        {production?.id ? (
          <Link
            to="/$tenant/models/$modelId/versions/$versionId"
            params={{ tenant: tenantId, modelId, versionId: production.id }}
            search={{ tab: 'summary' }}
            className="font-mono text-xs text-foreground hover:underline"
          >
            {t('ml.versions.label', { name: production.name ?? '' })}
          </Link>
        ) : (
          '—'
        )}
      </DefinitionRow>
      <DefinitionRow label={t('ml.common.labels')}>
        <LabelChips labels={model?.labels} />
      </DefinitionRow>
      <DefinitionRow label={t('ml.common.description')}>
        <span className="text-muted-foreground">{model?.description ?? '—'}</span>
      </DefinitionRow>
      <DefinitionRow label={t('ml.common.created')}>
        {formatDate(model?.created, i18n.language)}
      </DefinitionRow>
      <DefinitionRow label={t('ml.common.updated')}>
        {formatDate(model?.updated, i18n.language)}
      </DefinitionRow>
    </DefinitionList>
  );
}

function DefinitionTab({
  tenantId,
  modelId,
  model,
}: {
  tenantId: string;
  modelId: string;
  model: ContractModel | undefined;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  if (!model) return <ResourceState kind="loading" rows={3} />;
  return (
    <div className="max-w-3xl">
      <ResourceForm
        mode="edit"
        original={model}
        schema={resourceSchema}
        fields={resourceFields('model', t)}
        initialValues={resourceDefaults(model)}
        toPayload={(values) => toEditPayload(model, values)}
        onPatch={async (operations: JsonPatchOperation[]) => {
          await patchModel(modelId, operations);
          toast.success(t('ml.common.saved'));
          await queryClient.invalidateQueries({ queryKey: modelKeys.all(tenantId) });
        }}
        permission={{
          permission: '/experiment/edit',
          resource: { type: 'project', id: modelProject(modelId) },
        }}
        testId="model-definition-form"
      />
    </div>
  );
}
