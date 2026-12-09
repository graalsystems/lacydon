// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { CableIcon, PlusIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import type { ApiError } from '@graal/api';
import { identitiesQuery, infrastructuresQuery, instanceTypesQuery, projectsQuery } from '@/api/queries';
import {
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  type DetailTab,
  type FieldErrors,
  type ListColumn,
} from '@/components/patterns';
import { DeleteAction } from '@/features/access/delete-action';
import { ResourceAccess } from '@/features/access/assignment-lists';
import { bucketsQuery } from '@/features/data/buckets/bucket-api';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { usableInfrastructures } from '@/features/runs/infrastructure-choice';
import { formatRelative } from '@/lib/format';
import { adminHref } from '../admin-href';
import { OwnerName } from '../shared/owner';
import { BRIDGE_TABS, type BridgeTab } from '../shared/tabs';
import {
  bridgeKeys,
  bridgeQuery,
  bridgesQuery,
  BRIDGES_PAGE_SIZE,
  createBridge,
  deleteBridge,
  patchBridge,
  YARN_METADATA,
  type BridgeInput,
  type ContractBridge,
} from './bridge-api';
import { BridgeClientFiles } from './bridge-client-files';
import {
  bridgeDefaults,
  bridgeFields,
  bridgePatch,
  bridgeSchema,
  bridgeValuesOf,
  bucketOptions,
  identityOptions,
  infrastructureOptions,
  instanceTypeOptions,
  projectOptions,
  toBridgeEditPayload,
  toBridgePayload,
  type BridgeCatalogs,
} from './bridge-forms';
import { EntityRef } from '@/features/references/entity-ref';
import type { ReferenceKind } from '@/features/references/reference-kinds';

const createGuard = (tenantId: string) => ({
  permission: '/bridge/create',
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

function BridgeType({ type }: { type: string | undefined }) {
  const { t } = useTranslation();
  return (
    <span className="inline-flex items-center gap-2">
      <CableIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
      {type === 'yarn' ? t('admin.bridges.types.yarn') : (type ?? '—')}
    </span>
  );
}

/**
 * Bridges (lot L5) : le pont YARN de graal (ADR 0054). Un client Hadoop ou Spark non modifié y
 * soumet comme à un ResourceManager, pour qu'un `hadoop jar` existant vise graal sans changer son
 * code (argument de sortie de Cloudera/HDP). L'en-tête dit ce que la console sait : le pont n'est
 * joignable que si la plateforme a déployé son composant (`yarnBridge.enabled`).
 */
export function BridgesPage({
  tenantId,
  page,
  onPageChange,
}: {
  tenantId: string;
  page: number;
  onPageChange: (page: number) => void;
}) {
  const { t } = useTranslation();
  const bridges = useQuery(bridgesQuery(tenantId, page));
  const columns: ListColumn<ContractBridge>[] = [
    {
      id: 'description',
      header: t('admin.bridges.columns.description'),
      cell: (bridge) => <span className="text-foreground">{bridge.description || bridge.id}</span>,
    },
    {
      id: 'type',
      header: t('admin.bridges.columns.type'),
      cell: (bridge) => <BridgeType type={bridge.type} />,
    },
    {
      id: 'owner',
      header: t('admin.bridges.columns.owner'),
      cell: (bridge) => <OwnerName tenantId={tenantId} owner={bridge.owner} />,
    },
    {
      id: 'created',
      header: t('admin.common.created'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (bridge) => bridge.created ?? '',
      cell: (bridge) => <Relative value={bridge.created} />,
    },
  ];
  return (
    <ResourceListPage<ContractBridge>
      title={t('admin.bridges.title')}
      description={t('admin.bridges.subtitle')}
      state={{ isPending: bridges.isPending, error: bridges.error, data: bridges.data }}
      columns={columns}
      rowKey={(bridge) => bridge.id ?? ''}
      rowHref={(bridge) => (bridge.id ? adminHref.bridge(tenantId, bridge.id) : undefined)}
      pagination={{ mode: 'server', page, size: BRIDGES_PAGE_SIZE, onPageChange }}
      primaryAction={{
        label: t('admin.bridges.new'),
        icon: PlusIcon,
        to: adminHref.newBridge(tenantId),
        ...createGuard(tenantId),
      }}
      empty={{ title: t('admin.bridges.empty.title'), description: t('admin.bridges.empty.description') }}
      testId="bridges-list"
    />
  );
}

/** Les sélecteurs du pont YARN, alimentés par les listes que la console lit déjà ailleurs. */
function useBridgeCatalogs(tenantId: string): BridgeCatalogs {
  const { t } = useTranslation();
  const projects = useQuery(projectsQuery(tenantId));
  const identities = useQuery(identitiesQuery(tenantId));
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const buckets = useQuery(bucketsQuery(tenantId));
  const instanceTypes = useQuery(instanceTypesQuery(tenantId));
  return {
    projects: projectOptions(projects.data?.items),
    identities: identityOptions(identities.data),
    infrastructures: infrastructureOptions(usableInfrastructures(infrastructures.data)),
    buckets: bucketOptions(buckets.data),
    instanceTypes: instanceTypeOptions(t, instanceTypes.data),
  };
}

/**
 * `IDENTITY_NOT_USABLE` (400, `BridgeManager#checkYarnBridge`) vise un champ : l'identité. Les autres
 * refus (`INVALID_DEFINITION`, 403 sur le projet) restent dans le bandeau du formulaire.
 */
function useBridgeServerErrors() {
  const { t } = useTranslation();
  return (error: ApiError): { fields?: FieldErrors } =>
    error.code === 'IDENTITY_NOT_USABLE'
      ? { fields: { identityId: t('admin.bridges.errors.identityNotUsable') } }
      : {};
}

export function BridgeCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const catalogs = useBridgeCatalogs(tenantId);
  const serverErrors = useBridgeServerErrors();
  const create = useMutation({
    mutationFn: (payload: BridgeInput) => createBridge(payload),
    onSuccess: async (bridge) => {
      toast.success(t('admin.bridges.created'));
      await queryClient.invalidateQueries({ queryKey: bridgeKeys.all(tenantId) });
      await navigate({ to: bridge.id ? adminHref.bridge(tenantId, bridge.id) : adminHref.bridges(tenantId) });
    },
  });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('admin.bridges.newTitle')} description={t('admin.bridges.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={bridgeSchema(t)}
        fields={bridgeFields(t, catalogs)}
        initialValues={bridgeDefaults()}
        toPayload={toBridgePayload}
        onCreate={(payload) => create.mutateAsync(payload as BridgeInput)}
        onCancel={() => void navigate({ to: adminHref.bridges(tenantId) })}
        permission={createGuard(tenantId)}
        mapServerError={serverErrors}
        testId="bridge-form"
      />
    </div>
  );
}

/** Onglet Définition : description et métadonnées du pont, en JSON Patch (`updateBridge`). */
function BridgeDefinition({
  tenantId,
  bridge,
}: {
  tenantId: string;
  bridge: ContractBridge & { id: string };
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const catalogs = useBridgeCatalogs(tenantId);
  const serverErrors = useBridgeServerErrors();
  const values = bridgeValuesOf(bridge);
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchBridge>[1]) => patchBridge(bridge.id, operations),
    onSuccess: async () => {
      toast.success(t('admin.common.saved'));
      await queryClient.invalidateQueries({ queryKey: bridgeKeys.all(tenantId) });
      await queryClient.invalidateQueries({ queryKey: bridgeKeys.bridge(tenantId, bridge.id) });
    },
  });
  return (
    <div className="max-w-3xl">
      <ResourceForm
        mode="edit"
        original={bridge}
        schema={bridgeSchema(t)}
        fields={bridgeFields(t, catalogs, { mode: 'edit', current: values })}
        initialValues={values}
        toPayload={(next) => toBridgeEditPayload(bridge, next)}
        onPatch={(operations) => save.mutateAsync(bridgePatch(bridge, operations))}
        mapServerError={serverErrors}
        testId="bridge-definition"
      />
    </div>
  );
}

function MetadataValue({
  bridge,
  name,
  fallback,
  reference,
}: {
  bridge: ContractBridge;
  name: string;
  fallback?: string;
  /** La valeur est l'identifiant d'un objet de la console : son nom et un lien vers sa page. */
  reference?: { tenantId: string; kind: ReferenceKind };
}) {
  const value = bridge.metadata?.[name];
  const shown = typeof value === 'string' && value.trim() !== '' ? value : undefined;
  if (shown && reference) return <EntityRef tenantId={reference.tenantId} kind={reference.kind} id={shown} />;
  return shown ? (
    <span className="font-mono text-xs">{shown}</span>
  ) : (
    <span className="text-muted-foreground">{fallback ?? '—'}</span>
  );
}

export function BridgeDetailPage({
  tenantId,
  bridgeId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  bridgeId: string;
  tab: BridgeTab;
  onTabChange: (tab: BridgeTab) => void;
}) {
  const { t } = useTranslation();
  const bridge = useQuery(bridgeQuery(tenantId, bridgeId));
  const name = bridge.data?.description || bridgeId;
  const resource = { type: 'bridge', id: bridgeId };
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('admin.bridges.detail.tabs.summary'),
      content: () =>
        bridge.data ? (
          <div className="max-w-3xl space-y-4">
            <DefinitionList testId="bridge-summary">
              <DefinitionRow label={t('admin.bridges.columns.type')}>
                <BridgeType type={bridge.data.type} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.bridges.columns.owner')}>
                <OwnerName tenantId={tenantId} owner={bridge.data.owner} />
              </DefinitionRow>
              {bridge.data.type === 'yarn' && (
                <>
                  <DefinitionRow label={t('admin.bridges.fields.project')}>
                    <MetadataValue
                      bridge={bridge.data}
                      name={YARN_METADATA.project}
                      reference={{ tenantId, kind: 'project' }}
                    />
                  </DefinitionRow>
                  <DefinitionRow label={t('admin.bridges.fields.identity')}>
                    <MetadataValue
                      bridge={bridge.data}
                      name={YARN_METADATA.identity}
                      reference={{ tenantId, kind: 'identity' }}
                    />
                  </DefinitionRow>
                  <DefinitionRow label={t('admin.bridges.fields.infrastructure')}>
                    <MetadataValue
                      bridge={bridge.data}
                      name={YARN_METADATA.infrastructure}
                      reference={{ tenantId, kind: 'infrastructure' }}
                    />
                  </DefinitionRow>
                  <DefinitionRow label={t('admin.bridges.fields.bucket')}>
                    <MetadataValue bridge={bridge.data} name={YARN_METADATA.bucket} />
                  </DefinitionRow>
                  <DefinitionRow label={t('admin.bridges.fields.mode')}>
                    <MetadataValue
                      bridge={bridge.data}
                      name={YARN_METADATA.mode}
                      fallback={t('admin.bridges.modes.default')}
                    />
                  </DefinitionRow>
                  <DefinitionRow label={t('admin.bridges.fields.instanceType')}>
                    <MetadataValue
                      bridge={bridge.data}
                      name={YARN_METADATA.instanceType}
                      fallback={t('admin.bridges.instanceTypes.auto')}
                    />
                  </DefinitionRow>
                  <DefinitionRow label={t('admin.bridges.fields.s3Endpoint')}>
                    <MetadataValue bridge={bridge.data} name={YARN_METADATA.s3Endpoint} />
                  </DefinitionRow>
                </>
              )}
              <DefinitionRow label={t('admin.common.created')}>
                <Relative value={bridge.data.created} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.identifier')}>
                <span className="font-mono text-xs text-muted-foreground">{bridge.data.id}</span>
              </DefinitionRow>
            </DefinitionList>
            <p className="rounded-lg border bg-surface-2 px-3 py-2 text-control text-muted-foreground">
              {t('admin.bridges.detail.status')}
            </p>
          </div>
        ) : null,
    },
    {
      id: 'definition',
      label: t('admin.bridges.detail.tabs.definition'),
      permission: '/bridge/edit',
      resource,
      content: () =>
        bridge.data?.id ? (
          <BridgeDefinition tenantId={tenantId} bridge={{ ...bridge.data, id: bridge.data.id }} />
        ) : null,
    },
    {
      id: 'configuration',
      label: t('admin.bridges.detail.tabs.configuration'),
      content: () => (bridge.data ? <BridgeClientFiles bridge={bridge.data} /> : null),
    },
    {
      id: 'access',
      label: t('admin.bridges.detail.tabs.access'),
      content: () => (
        <ResourceAccess
          tenantId={tenantId}
          resource={resource}
          title={t('admin.common.accessTitle')}
          empty={{ title: t('admin.common.accessEmpty') }}
          testId="bridge-access"
        />
      ),
    },
  ];
  return (
    <ResourceDetailPage
      title={name}
      description={<span className="font-mono">{bridgeId}</span>}
      backTo={adminHref.bridges(tenantId)}
      backLabel={t('admin.bridges.title')}
      state={{
        isPending: bridge.isPending,
        error: bridge.error,
        found: !bridge.isSuccess || Boolean(bridge.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(BRIDGE_TABS.parse(next))}
      actions={
        bridge.data?.locked ? undefined : (
          <DeleteAction
            label={t('admin.bridges.detail.delete')}
            confirm={t('admin.bridges.detail.confirmDelete', { name })}
            deleted={t('admin.bridges.detail.deleted', { name })}
            permission="/bridge/delete"
            resource={resource}
            remove={() => deleteBridge(bridgeId)}
            invalidate={[bridgeKeys.all(tenantId)]}
            backTo={adminHref.bridges(tenantId)}
            testId="bridge-delete"
          />
        )
      }
      testId="bridge-detail"
    />
  );
}
