// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { PlusIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { identitiesQuery, infrastructuresQuery, instanceTypesQuery } from '@/api/queries';
import {
  classifyError,
  errorDetail,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type FieldOption,
  type ListColumn,
} from '@/components/patterns';
import { DeleteAction } from '@/features/access/delete-action';
import { ResourceAccess } from '@/features/access/assignment-lists';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import { instanceTypeOptionLabel } from '@/lib/instance-type-format';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { adminHref } from '../admin-href';
import { OwnerName } from '../shared/owner';
import { ResourceStatusBadge } from '../shared/status';
import { STREAM_TABS, type StreamTab } from '../shared/tabs';
import {
  createStream,
  deleteStream,
  engineOf,
  patchStream,
  streamKeys,
  streamQuery,
  streamsQuery,
  type ContractStream,
  type StreamInput,
} from './stream-api';
import { withStreamReason } from './stream-errors';
import { StreamExploreTab } from './stream-explorer';
import {
  streamDefaults,
  streamEditFields,
  streamEditSchema,
  streamFields,
  streamSchema,
  streamValuesOf,
  toStreamEditPayload,
  toStreamPayload,
  type StreamCatalogs,
} from './stream-forms';
import { EntityRef } from '@/features/references/entity-ref';
import { PROJECT_LABEL } from '@/features/data/connections/connection-api';

const createGuard = (tenantId: string) => ({
  permission: '/stream/create',
  resource: { type: 'tenant', id: tenantId },
});

function Relative({ value }: { value: string | undefined }) {
  const { i18n } = useTranslation();
  return (
    <span className="text-muted-foreground">
      {value ? formatRelative(new Date(value), new Date(), i18n.language) : '—'}
    </span>
  );
}

function Engine({ stream }: { stream: ContractStream }) {
  const { t } = useTranslation();
  const engine = engineOf(stream);
  return (
    <span className="text-muted-foreground">
      {engine ? t(`admin.streams.engines.${engine}`) : (stream.type ?? '—')}
    </span>
  );
}

/** Le statut n'a de sens que pour un flux géré : un flux externe n'a pas de pod. */
function StreamStatus({ stream }: { stream: ContractStream }) {
  return stream.type === 'managed' ? (
    <ResourceStatusBadge status={stream.status} />
  ) : (
    <span className="text-muted-foreground">—</span>
  );
}

/**
 * Streams : flux d'évènements que des jobs produisent et consomment — les mesures poussées par les
 * appareils en périphérie, par exemple. Un flux GÉRÉ est un nœud Kafka (KRaft) ou un Pulsar
 * standalone que graal déploie dans `graal-run` ; un flux EXTERNE est déclaré (voir `stream-api.ts`).
 */
export function StreamsPage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const streams = useQuery(streamsQuery(tenantId));
  const columns: ListColumn<ContractStream>[] = [
    {
      id: 'name',
      header: t('admin.streams.columns.name'),
      sortValue: (stream) => stream.name ?? '',
      cell: (stream) => (
        <span className="inline-flex items-center gap-2">
          <WorkloadIcon kind="stream" type={engineOf(stream)} className="size-3.5 text-muted-foreground" />
          <span className="font-mono text-xs text-foreground">{stream.name ?? stream.id}</span>
        </span>
      ),
    },
    {
      id: 'engine',
      header: t('admin.streams.columns.engine'),
      sortValue: (stream) => engineOf(stream) ?? '',
      cell: (stream) => <Engine stream={stream} />,
    },
    {
      id: 'status',
      header: t('admin.streams.columns.status'),
      cell: (stream) => <StreamStatus stream={stream} />,
    },
    {
      id: 'description',
      header: t('admin.streams.columns.description'),
      cell: (stream) => (
        <span className="block max-w-96 truncate text-muted-foreground">{stream.description ?? '—'}</span>
      ),
    },
    {
      id: 'updated',
      header: t('admin.common.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (stream) => stream.updated ?? '',
      cell: (stream) => <Relative value={stream.updated} />,
    },
  ];
  return (
    <ResourceListPage<ContractStream>
      title={t('admin.streams.title')}
      description={t('admin.streams.subtitle')}
      state={{ isPending: streams.isPending, error: streams.error, data: streams.data }}
      columns={columns}
      rowKey={(stream) => stream.id ?? ''}
      rowHref={(stream) => (stream.id ? adminHref.stream(tenantId, stream.id) : undefined)}
      search={{
        placeholder: t('admin.streams.searchPlaceholder'),
        text: (stream) => `${stream.name ?? ''} ${stream.description ?? ''}`,
      }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 20 }}
      primaryAction={{
        label: t('admin.streams.new'),
        icon: PlusIcon,
        to: adminHref.newStream(tenantId),
        ...createGuard(tenantId),
      }}
      empty={{ title: t('admin.streams.empty.title'), description: t('admin.streams.empty.description') }}
      testId="streams-list"
    />
  );
}

/**
 * Sélecteurs du formulaire : types d'instance (« G4 — 2 vCPU · 8Gi »), infrastructures et identités du
 * tenant. Les identités sont listées comme dans l'assistant de création d'un job (`job-wizard.tsx`) :
 * `identitiesQuery`, les verrouillées écartées.
 */
function useStreamCatalogs(tenantId: string) {
  const instanceTypes = useQuery(instanceTypesQuery(tenantId));
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const identities = useQuery(identitiesQuery(tenantId));
  const catalogs: StreamCatalogs = {
    instanceTypes: (instanceTypes.data ?? [])
      .filter((type): type is typeof type & { id: string } => Boolean(type.id))
      .map((type): FieldOption => ({
        value: type.id,
        label: instanceTypeOptionLabel(type, type.id),
      })),
    infrastructures: (infrastructures.data ?? [])
      .filter((item): item is typeof item & { id: string } => Boolean(item.id))
      .map((item): FieldOption => ({ value: item.id, label: item.name ?? item.id })),
    identities: (identities.data ?? [])
      .filter((item): item is typeof item & { id: string } => Boolean(item.id) && item.locked !== true)
      .map((item): FieldOption => ({ value: item.id, label: item.name ?? item.id })),
  };
  return {
    catalogs,
    isPending: instanceTypes.isPending || infrastructures.isPending || identities.isPending,
    error: instanceTypes.error ?? infrastructures.error ?? identities.error,
  };
}

export function StreamCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { catalogs, isPending, error } = useStreamCatalogs(tenantId);
  const create = useMutation({
    // Un refus du serveur (clé de configuration réservée, type d'instance inconnu) arrive au bandeau
    // du formulaire avec sa raison TRADUITE, au lieu du `message` anglais du contrat.
    mutationFn: (payload: StreamInput) =>
      createStream(payload).catch((failure: unknown) => {
        throw withStreamReason(t, failure);
      }),
    // Le mot de passe d'un flux externe ne reste pas 5 min dans le cache des mutations.
    gcTime: 0,
    onSuccess: async (stream) => {
      toast.success(t('admin.streams.created', { name: stream.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: streamKeys.streams(tenantId) });
      await navigate({ to: stream.id ? adminHref.stream(tenantId, stream.id) : adminHref.streams(tenantId) });
    },
  });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('admin.streams.newTitle')} description={t('admin.streams.newSubtitle')} />
      {isPending ? (
        <ResourceState kind="loading" rows={4} />
      ) : error ? (
        <ResourceState kind={classifyError(error)} detail={errorDetail(error)} />
      ) : (
        <ResourceForm
          mode="create"
          schema={streamSchema(t, catalogs)}
          fields={streamFields(t, catalogs)}
          initialValues={streamDefaults(catalogs)}
          toPayload={toStreamPayload}
          onCreate={(payload) => create.mutateAsync(payload as StreamInput)}
          onCancel={() => void navigate({ to: adminHref.streams(tenantId) })}
          permission={createGuard(tenantId)}
          testId="stream-form"
        />
      )}
    </div>
  );
}

function StreamSummary({ tenantId, stream }: { tenantId: string; stream: ContractStream }) {
  const { t } = useTranslation();
  const managed = stream.type === 'managed';
  return (
    <div className="max-w-3xl space-y-4">
      <DefinitionList testId="stream-summary">
        <DefinitionRow label={t('admin.streams.columns.engine')}>
          <Engine stream={stream} />
        </DefinitionRow>
        {managed ? (
          <>
            <DefinitionRow label={t('admin.streams.columns.status')}>
              <ResourceStatusBadge status={stream.status} />
            </DefinitionRow>
            <DefinitionRow label={t('admin.streams.detail.version')}>
              <span className="font-mono text-xs">{stream.version ?? '—'}</span>
            </DefinitionRow>
            <DefinitionRow label={t('admin.streams.detail.address')}>
              {stream.public_url ? (
                <code className="font-mono text-xs text-foreground" data-testid="stream-address">
                  {stream.public_url}
                </code>
              ) : (
                <span className="text-muted-foreground">—</span>
              )}
            </DefinitionRow>
            <DefinitionRow label={t('admin.streams.fields.instanceType')}>
              <span className="font-mono text-xs">
                {stream.options?.broker_instance_type ?? stream.options?.instance_type ?? '—'}
              </span>
            </DefinitionRow>
            <DefinitionRow label={t('admin.streams.fields.infrastructure')}>
              <EntityRef tenantId={tenantId} kind="infrastructure" id={stream.infrastructure_id} />
            </DefinitionRow>
            {/* ADR 0108 : la connexion que graal a créée pour ce flux géré, dans son projet. */}
            <DefinitionRow label={t('managedWarehouse.dataConnection')}>
              <span data-testid="stream-connection">
                <EntityRef
                  tenantId={tenantId}
                  kind="connection"
                  id={stream.connection_id}
                  scope={{ projectId: stream.labels?.[PROJECT_LABEL] }}
                  empty={t('managedWarehouse.noDataConnection')}
                />
              </span>
            </DefinitionRow>
          </>
        ) : (
          <DefinitionRow label={t('admin.streams.fields.username')}>
            <span className="font-mono text-xs">{stream.username ?? '—'}</span>
          </DefinitionRow>
        )}
        <DefinitionRow label={t('admin.streams.fields.identity')}>
          <EntityRef tenantId={tenantId} kind="identity" id={stream.identity_id} />
        </DefinitionRow>
        <DefinitionRow label={t('admin.streams.detail.owner')}>
          <OwnerName tenantId={tenantId} owner={stream.owner} />
        </DefinitionRow>
        <DefinitionRow label={t('admin.common.created')}>
          <Relative value={stream.created} />
        </DefinitionRow>
        <DefinitionRow label={t('admin.common.updated')}>
          <Relative value={stream.updated} />
        </DefinitionRow>
        <DefinitionRow label={t('admin.common.identifier')}>
          <span className="font-mono text-xs text-muted-foreground">{stream.id}</span>
        </DefinitionRow>
      </DefinitionList>
      <p className="text-control text-muted-foreground">{stream.description || '—'}</p>
      {managed ? (
        <p className="rounded-lg border bg-surface-2 px-3 py-2 text-control text-muted-foreground">
          {t('admin.streams.detail.managedNote')}
        </p>
      ) : null}
    </div>
  );
}

export function StreamDetailPage({
  tenantId,
  streamId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  streamId: string;
  tab: StreamTab;
  onTabChange: (tab: StreamTab) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const stream = useQuery(streamQuery(tenantId, streamId));
  const name = stream.data?.name ?? streamId;
  const resource = { type: 'stream', id: streamId };
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchStream>[1]) => patchStream(streamId, operations),
    onSuccess: async () => {
      toast.success(t('admin.common.saved'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: streamKeys.stream(tenantId, streamId) }),
        queryClient.invalidateQueries({ queryKey: streamKeys.streams(tenantId) }),
      ]);
    },
  });
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('admin.streams.detail.tabs.summary'),
      content: () => (stream.data ? <StreamSummary tenantId={tenantId} stream={stream.data} /> : null),
    },
    {
      id: 'explore',
      label: t('admin.streams.detail.tabs.explore'),
      permission: '/stream/read',
      resource,
      content: () =>
        stream.data ? (
          <StreamExploreTab
            tenantId={tenantId}
            streamId={streamId}
            // Un flux externe n'a pas d'état lu : il se sonde directement.
            running={stream.data.type === 'external' || stream.data.status === 'running'}
          />
        ) : null,
    },
    {
      id: 'definition',
      label: t('admin.streams.detail.tabs.definition'),
      permission: '/stream/edit',
      resource,
      content: () =>
        stream.data ? (
          <div className="max-w-3xl">
            <ResourceForm
              mode="edit"
              original={stream.data}
              schema={streamEditSchema(t)}
              fields={streamEditFields(t)}
              initialValues={streamValuesOf(stream.data)}
              toPayload={(values) => toStreamEditPayload(stream.data as Record<string, unknown>, values)}
              onPatch={(operations) => save.mutateAsync(operations)}
              testId="stream-definition"
            />
          </div>
        ) : null,
    },
    {
      id: 'access',
      label: t('admin.streams.detail.tabs.access'),
      content: () => (
        <ResourceAccess
          tenantId={tenantId}
          resource={resource}
          title={t('admin.common.accessTitle')}
          empty={{ title: t('admin.common.accessEmpty') }}
          testId="stream-access"
        />
      ),
    },
  ];
  return (
    <ResourceDetailPage
      title={<span className="font-mono">{name}</span>}
      description={stream.data?.description ?? ''}
      backTo={adminHref.streams(tenantId)}
      backLabel={t('admin.streams.title')}
      state={{
        isPending: stream.isPending,
        error: stream.error,
        found: !stream.isSuccess || Boolean(stream.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(STREAM_TABS.parse(next))}
      actions={
        <DeleteAction
          label={t('admin.streams.detail.delete')}
          confirm={t('admin.streams.detail.confirmDelete', { name })}
          deleted={t('admin.streams.detail.deleted', { name })}
          permission="/stream/delete"
          resource={resource}
          remove={() => deleteStream(streamId)}
          invalidate={[streamKeys.streams(tenantId)]}
          backTo={adminHref.streams(tenantId)}
          testId="stream-delete"
        />
      }
      testId="stream-detail"
    />
  );
}
