// SPDX-License-Identifier: Apache-2.0
import type { JsonPatchOperation } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { DownloadIcon, MoveRightIcon, Trash2Icon } from 'lucide-react';
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  Can,
  classifyError,
  errorDetail,
  ResourceDetailPage,
  ResourceForm,
  ResourceState,
  type DetailTab,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatBytes, formatDate } from '@/features/data/format';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { saveBlob } from '@/lib/download';
import { stageFields, stageSchema } from '../ml-forms';
import {
  deleteModelVersion,
  downloadModelVersion,
  modelHref,
  modelKeys,
  modelQuery,
  modelVersionMetadataQuery,
  modelVersionsQuery,
  patchModelVersion,
  type ContractModelVersion,
  modelProject,
} from './model-api';
import {
  isModelStage,
  stageTransition,
  versionOrigin,
  versionStage,
  withStage,
  type ModelStage,
} from './model-stage';
import { ModelStageBadge } from './model-stage-badge';
import { VersionRunLink } from './model-detail-page';
import { isVersionTab, type VersionTab } from './model-tabs';

/**
 * Version de modèle — détail. Deux onglets : Résumé (étape, run d'origine, source — la version est
 * retrouvée dans `findVersionsForModel`, le contrat n'a pas de lecture unitaire) et Artefact
 * (`findModelVersionMetadata`, téléchargement par `downloadModel`). Deux gestes : changer d'étape
 * (`updateModelVersion`, JSON Patch sur `metadata.stage`) et supprimer (`deleteModelVersionById`).
 *
 * Contre le backend d'aujourd'hui (revue DM-08) : `PATCH` sans routeur (404), métadonnées et
 * téléchargement en `TENANT_CONFIGURATION_ERROR` tant que le stockage des modèles n'est pas
 * provisionné. L'écran suit le contrat ; le mock le sert.
 */
export function ModelVersionDetailPage({
  tenantId,
  modelId,
  versionId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  modelId: string;
  versionId: string;
  tab: VersionTab;
  onTabChange: (tab: VersionTab) => void;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const model = useQuery(modelQuery(tenantId, modelId));
  const versions = useQuery(modelVersionsQuery(tenantId, modelId));
  const [confirm, setConfirm] = useState(false);
  const [staging, setStaging] = useState(false);
  const version = versions.data?.items.find((candidate) => candidate.id === versionId);
  const label = t('ml.versions.label', { name: version?.name ?? versionId });

  const remove = useMutation({
    mutationFn: () => deleteModelVersion(modelId, versionId),
    onSuccess: async () => {
      toast.success(t('ml.versions.deleted', { name: label }));
      await navigate({ to: modelHref(tenantId, modelId), replace: true });
      queryClient.removeQueries({ queryKey: modelKeys.metadata(tenantId, modelId, versionId) });
      await queryClient.invalidateQueries({ queryKey: modelKeys.versions(tenantId, modelId) });
    },
    onError: (error) =>
      toast.error(
        t('ml.versions.deleteFailed', { detail: errorDetail(error) ?? t('ml.common.unknownDetail') }),
      ),
  });

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('ml.versions.detail.tabs.summary'),
      content: () => <SummaryTab tenantId={tenantId} version={version} versionId={versionId} />,
    },
    {
      id: 'artifact',
      label: t('ml.versions.detail.tabs.artifact'),
      content: () => <ArtifactTab tenantId={tenantId} modelId={modelId} versionId={versionId} />,
    },
  ];

  return (
    <>
      <ResourceDetailPage
        title={<span className="font-mono">{label}</span>}
        description={t('ml.versions.detail.subtitle', { model: model.data?.name ?? modelId })}
        status={version ? <ModelStageBadge stage={versionStage(version)} /> : undefined}
        backTo={modelHref(tenantId, modelId)}
        backLabel={model.data?.name ?? t('ml.models.title')}
        state={{
          isPending: versions.isPending,
          error: versions.error,
          found: !versions.isSuccess || Boolean(version),
        }}
        tabs={tabs}
        activeTab={tab}
        onTabChange={(next) => onTabChange(isVersionTab(next) ? next : 'summary')}
        actions={
          <>
            <Can
              permission="/experiment/edit"
              resource={{ type: 'project', id: modelProject(modelId) }}
              mode="disable"
            >
              <Button variant="outline" onClick={() => setStaging(true)} data-testid="version-stage">
                <MoveRightIcon />
                {t('ml.stages.change')}
              </Button>
            </Can>
            <Can
              permission="/experiment/delete"
              resource={{ type: 'project', id: modelProject(modelId) }}
              mode="disable"
            >
              <Button
                variant="outline"
                className="text-danger-text"
                onClick={() => setConfirm(true)}
                data-testid="version-delete"
              >
                <Trash2Icon />
                {t('ml.versions.delete')}
              </Button>
            </Can>
          </>
        }
        testId="model-version-detail"
      />
      {version && versions.data && (
        <StageDialog
          open={staging}
          onOpenChange={setStaging}
          tenantId={tenantId}
          modelId={modelId}
          version={version}
          versions={versions.data.items}
        />
      )}
      <ConfirmDialog
        open={confirm}
        onOpenChange={setConfirm}
        title={t('ml.versions.delete')}
        description={t('ml.versions.confirmDelete', { name: label, model: model.data?.name ?? modelId })}
        confirmLabel={t('ml.versions.delete')}
        pending={remove.isPending}
        onConfirm={() => remove.mutate(undefined, { onSettled: () => setConfirm(false) })}
        testId="version-delete-dialog"
      />
    </>
  );
}

/**
 * Changement d'étape : le formulaire `ResourceForm` (mode édition) produit le JSON Patch de la
 * version visée ; passer en `Production` peut archiver les autres versions en production
 * (`stageTransition`). L'interrupteur n'entre pas dans le patch : `toPayload` le note au passage.
 */
function StageDialog({
  open,
  onOpenChange,
  tenantId,
  modelId,
  version,
  versions,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  tenantId: string;
  modelId: string;
  version: ContractModelVersion;
  versions: readonly ContractModelVersion[];
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const choice = useRef<{ stage: ModelStage; archive: boolean }>({
    stage: versionStage(version),
    archive: true,
  });
  const versionId = version.id ?? '';
  const label = t('ml.versions.label', { name: version.name ?? versionId });

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent data-testid="version-stage-dialog">
        <DialogHeader>
          <DialogTitle>{t('ml.stages.changeTitle', { name: label })}</DialogTitle>
          <DialogDescription>{t('ml.stages.changeDescription')}</DialogDescription>
        </DialogHeader>
        <ResourceForm
          mode="edit"
          original={version}
          schema={stageSchema}
          fields={stageFields(t)}
          initialValues={{ stage: versionStage(version), archiveExisting: true }}
          toPayload={(values) => {
            const stage = isModelStage(values['stage']) ? values['stage'] : versionStage(version);
            choice.current = { stage, archive: values['archiveExisting'] !== false };
            return withStage(version, stage);
          }}
          onPatch={async (operations: JsonPatchOperation[]) => {
            await patchModelVersion(modelId, versionId, operations);
            // Les autres versions à archiver : tout sauf la première entrée, qui est la version visée.
            const others = stageTransition(
              versions,
              versionId,
              choice.current.stage,
              choice.current.archive,
            ).filter((patch) => patch.versionId !== versionId);
            for (const patch of others) await patchModelVersion(modelId, patch.versionId, patch.operations);
            toast.success(
              [
                t('ml.stages.changed', { name: label, stage: t(`ml.stages.values.${choice.current.stage}`) }),
                ...(others.length > 0 ? [t('ml.stages.archived', { count: others.length })] : []),
              ].join(' '),
            );
            await queryClient.invalidateQueries({ queryKey: modelKeys.versions(tenantId, modelId) });
            onOpenChange(false);
          }}
          submitLabel={t('ml.stages.submit')}
          onCancel={() => onOpenChange(false)}
          permission={{
            permission: '/experiment/edit',
            resource: { type: 'project', id: modelProject(modelId) },
          }}
          testId="version-stage-form"
        />
      </DialogContent>
    </Dialog>
  );
}

function SummaryTab({
  tenantId,
  version,
  versionId,
}: {
  tenantId: string;
  version: ContractModelVersion | undefined;
  versionId: string;
}) {
  const { t, i18n } = useTranslation();
  const origin = versionOrigin(version);
  return (
    <DefinitionList testId="version-summary">
      <DefinitionRow label={t('ml.stages.field')}>
        <ModelStageBadge stage={versionStage(version)} />
      </DefinitionRow>
      <DefinitionRow label={t('ml.versions.detail.run')}>
        {version && origin.runId ? (
          <VersionRunLink tenantId={tenantId} version={version} />
        ) : (
          <span className="text-muted-foreground">{t('ml.versions.detail.noRun')}</span>
        )}
      </DefinitionRow>
      <DefinitionRow label={t('ml.versions.detail.source')}>
        <span className="font-mono text-xs">{origin.source ?? '—'}</span>
      </DefinitionRow>
      <DefinitionRow label={t('ml.common.description')}>
        <span className="text-muted-foreground">{version?.description ?? '—'}</span>
      </DefinitionRow>
      <DefinitionRow label={t('ml.common.identifier')}>
        <span className="font-mono text-xs text-muted-foreground">{version?.id ?? versionId}</span>
      </DefinitionRow>
      <DefinitionRow label={t('ml.common.created')}>
        {formatDate(version?.created, i18n.language)}
      </DefinitionRow>
      <DefinitionRow label={t('ml.common.updated')}>
        {formatDate(version?.updated, i18n.language)}
      </DefinitionRow>
      {origin.projectId && origin.experimentId && (
        <DefinitionRow label={t('ml.versions.detail.experiment')}>
          <Link
            to="/$tenant/projects/$projectId/experiments/$experimentId"
            params={{ tenant: tenantId, projectId: origin.projectId, experimentId: origin.experimentId }}
            search={{ tab: 'runs' }}
            className="font-mono text-xs text-foreground hover:underline"
          >
            {origin.experimentId}
          </Link>
        </DefinitionRow>
      )}
    </DefinitionList>
  );
}

function ArtifactTab({
  tenantId,
  modelId,
  versionId,
}: {
  tenantId: string;
  modelId: string;
  versionId: string;
}) {
  const { t, i18n } = useTranslation();
  const metadata = useQuery(modelVersionMetadataQuery(tenantId, modelId, versionId));
  const download = useMutation({
    mutationFn: () => downloadModelVersion(modelId, versionId),
    onSuccess: (blob) => saveBlob(blob, metadata.data?.filename ?? `${versionId}.bin`),
    onError: (error) =>
      toast.error(
        t('ml.versions.artifact.downloadFailed', {
          detail: errorDetail(error) ?? t('ml.common.unknownDetail'),
        }),
      ),
  });

  if (metadata.isPending) return <ResourceState kind="loading" rows={3} />;
  if (metadata.error)
    return (
      <ResourceState
        kind={classifyError(metadata.error)}
        detail={errorDetail(metadata.error)}
        error={metadata.error}
      />
    );
  const data = metadata.data;
  return (
    <div className="space-y-4">
      <DefinitionList testId="version-artifact">
        <DefinitionRow label={t('ml.versions.artifact.filename')}>
          <span className="font-mono text-xs">{data.filename ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('ml.versions.artifact.size')}>
          {formatBytes(data.size, i18n.language)}
        </DefinitionRow>
        <DefinitionRow label={t('ml.versions.artifact.contentType')}>
          <span className="font-mono text-xs">{data.content_type ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('ml.versions.artifact.key')}>
          <span className="font-mono text-xs">{data.key ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('ml.versions.artifact.lastModified')}>
          {formatDate(data.last_modified, i18n.language)}
        </DefinitionRow>
      </DefinitionList>
      <Button
        variant="outline"
        onClick={() => download.mutate()}
        disabled={download.isPending}
        data-testid="version-download"
      >
        <DownloadIcon />
        {t('ml.versions.artifact.download', { name: data.filename ?? versionId })}
      </Button>
    </div>
  );
}
