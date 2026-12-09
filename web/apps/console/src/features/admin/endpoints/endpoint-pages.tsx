// SPDX-License-Identifier: Apache-2.0
import { queryOptions, useMutation, useQueries, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { BrainCircuitIcon, PlusIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { infrastructuresQuery, instanceTypesQuery, projectQuery } from '@/api/queries';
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
import { CodeBlock } from '@/components/ui/code-block';
import { DeleteAction } from '@/features/access/delete-action';
import { ResourceAccess } from '@/features/access/assignment-lists';
import { DefinitionList, DefinitionRow, LabelChips } from '@/features/data/definition';
import { listModels, modelVersionsQuery } from '@/features/ml/models/model-api';
import { formatRelative } from '@/lib/format';
import { adminHref } from '../admin-href';
import { LogEntriesTab } from '../shared/log-entries';
import { OwnerName } from '../shared/owner';
import { ResourceStatusBadge } from '../shared/status';
import { UsagePanel } from '@/features/usage/usage-panel';
import { instanceTypeOptionLabel } from '@/lib/instance-type-format';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { ENDPOINT_TABS, type EndpointTab } from '../shared/tabs';
import {
  createEndpoint,
  deleteEndpoint,
  endpointKeys,
  endpointLogsQuery,
  endpointQuery,
  endpointsQuery,
  ENDPOINTS_PAGE_SIZE,
  ENDPOINT_TYPES,
  inferEndpoint,
  patchEndpoint,
  type ContractEndpoint,
  type EndpointInput,
} from './endpoint-api';
import {
  endpointDefaults,
  endpointEditFields,
  endpointEditValues,
  endpointEditSchema,
  endpointFields,
  endpointSchema,
  INFER_EXAMPLE,
  inferFields,
  inferSchema,
  modelOption,
  parseInferPayload,
  toEndpointEditPayload,
  toEndpointPayload,
} from './endpoint-forms';
import { EntityRef } from '@/features/references/entity-ref';

/** `EndpointManager#createEndpoint` vérifie `ENDPOINT_CREATE` sur le PROJET. */
const createGuard = (projectId: string) => ({
  permission: '/endpoint/create',
  resource: { type: 'project', id: projectId },
});

function TypeLabel({ type }: { type: string | undefined }) {
  const { t } = useTranslation();
  const known = ENDPOINT_TYPES.find((value) => value === type);
  return (
    <span className="inline-flex items-center gap-2 whitespace-nowrap">
      <WorkloadIcon kind="endpoint" type={type} className="size-3.5 text-muted-foreground" />
      {known ? t(`admin.endpoints.types.${known}`) : (type ?? '—')}
    </span>
  );
}

/**
 * Endpoints de serving d'un projet (F7.4, ADR 0063). Un endpoint sert une version du registre de
 * modèles, appelée par graal-api (`proxy/infer`) ; l'onglet « Tester » envoie une requête
 * d'inférence sans quitter la console, la définition règle les répliques (0 = arrêté).
 */
export function EndpointsPage({
  tenantId,
  projectId,
  page,
  onPageChange,
}: {
  tenantId: string;
  projectId: string;
  page: number;
  onPageChange: (page: number) => void;
}) {
  const { t, i18n } = useTranslation();
  const endpoints = useQuery(endpointsQuery(tenantId, projectId, page));
  const project = useQuery(projectQuery(tenantId, projectId));
  const now = new Date();
  const columns: ListColumn<ContractEndpoint>[] = [
    {
      id: 'name',
      header: t('admin.endpoints.columns.name'),
      sortValue: (endpoint) => endpoint.name ?? '',
      cell: (endpoint) => (
        <span className="inline-flex items-center gap-2">
          <BrainCircuitIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="font-mono text-xs text-foreground">{endpoint.name ?? endpoint.id}</span>
        </span>
      ),
    },
    {
      id: 'type',
      header: t('admin.endpoints.columns.type'),
      cell: (endpoint) => <TypeLabel type={endpoint.type} />,
    },
    {
      id: 'model',
      header: t('admin.endpoints.columns.model'),
      cell: (endpoint) => (
        <ModelVersionRef tenantId={tenantId} modelId={endpoint.model_id} version={endpoint.model_version} />
      ),
    },
    {
      id: 'replicas',
      header: t('admin.endpoints.columns.replicas'),
      align: 'end',
      cell: (endpoint) => <span className="font-mono text-xs">{endpoint.replicas ?? '—'}</span>,
    },
    {
      id: 'status',
      header: t('admin.endpoints.columns.status'),
      cell: (endpoint) => <ResourceStatusBadge status={endpoint.status} />,
    },
    {
      id: 'instance',
      header: t('admin.endpoints.columns.instanceType'),
      cell: (endpoint) => (
        <span className="font-mono text-2xs text-muted-foreground">{endpoint.instance_type ?? '—'}</span>
      ),
    },
    {
      id: 'updated',
      header: t('admin.common.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (endpoint) => endpoint.updated ?? '',
      cell: (endpoint) => (
        <span className="text-muted-foreground">
          {endpoint.updated ? formatRelative(new Date(endpoint.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractEndpoint>
      title={t('admin.endpoints.title')}
      description={
        project.data?.name
          ? t('admin.endpoints.subtitle', { project: project.data.name })
          : t('admin.endpoints.subtitle', { context: 'unnamed' })
      }
      state={{ isPending: endpoints.isPending, error: endpoints.error, data: endpoints.data }}
      columns={columns}
      rowKey={(endpoint) => endpoint.id ?? ''}
      rowHref={(endpoint) => (endpoint.id ? adminHref.endpoint(tenantId, projectId, endpoint.id) : undefined)}
      search={{
        placeholder: t('admin.endpoints.searchPlaceholder'),
        text: (endpoint) => `${endpoint.name ?? ''} ${endpoint.description ?? ''}`,
      }}
      pagination={{ mode: 'server', page, size: ENDPOINTS_PAGE_SIZE, onPageChange }}
      primaryAction={{
        label: t('admin.endpoints.new'),
        icon: PlusIcon,
        to: adminHref.newEndpoint(tenantId, projectId),
        ...createGuard(projectId),
      }}
      empty={{ title: t('admin.endpoints.empty.title'), description: t('admin.endpoints.empty.description') }}
      testId="endpoints-list"
    />
  );
}

/** Les modèles du registre lus d'un bloc : la création n'en propose que ceux du projet. */
const registryModelsQuery = (tenantId: string) =>
  queryOptions({
    queryKey: [tenantId, 'models', 'serving-catalog'] as const,
    queryFn: ({ signal }) => listModels({ page: 0, size: 100 }, signal),
  });

function useEndpointCatalogs(tenantId: string, projectId: string) {
  const models = useQuery(registryModelsQuery(tenantId));
  // Les modèles de CE projet : `project_id` (ADR 0042), sinon l'identifiant `<projet>.<nom>` du registre.
  const projectModels = (models.data?.items ?? []).filter(
    (model): model is typeof model & { id: string } =>
      Boolean(model.id) &&
      ((model as { project_id?: string }).project_id === projectId ||
        Boolean(model.id?.startsWith(`${projectId}.`))),
  );
  const versions = useQueries({
    queries: projectModels.map((model) => modelVersionsQuery(tenantId, model.id)),
  });
  const instanceTypes = useQuery(instanceTypesQuery(tenantId));
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const versionsError = versions.find((query) => query.error)?.error;
  return {
    catalogs: {
      models: projectModels.flatMap((model, index) =>
        (versions[index]?.data?.items ?? [])
          .filter((version): version is typeof version & { id: string } => Boolean(version.id))
          .map((version): FieldOption => ({
            value: modelOption(model.id, version.id),
            label: `${model.name ?? model.id} · v${version.name ?? version.id}`,
          })),
      ),
      instanceTypes: (instanceTypes.data ?? [])
        .filter((type): type is typeof type & { id: string } => Boolean(type.id))
        .map((type): FieldOption => ({
          value: type.id,
          label: instanceTypeOptionLabel(type, type.id),
        })),
      infrastructures: (infrastructures.data ?? [])
        .filter((item): item is typeof item & { id: string } => Boolean(item.id))
        .map((item): FieldOption => ({ value: item.id, label: item.name ?? item.id })),
    },
    isPending:
      models.isPending ||
      versions.some((query) => query.isPending) ||
      instanceTypes.isPending ||
      infrastructures.isPending,
    error: models.error ?? versionsError ?? instanceTypes.error ?? infrastructures.error,
  };
}

export function EndpointCreatePage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { catalogs, isPending, error } = useEndpointCatalogs(tenantId, projectId);
  const create = useMutation({
    mutationFn: (payload: EndpointInput) => createEndpoint(projectId, payload),
    onSuccess: async (endpoint) => {
      toast.success(t('admin.endpoints.created', { name: endpoint.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: endpointKeys.all(tenantId, projectId) });
      await navigate({
        to: endpoint.id
          ? adminHref.endpoint(tenantId, projectId, endpoint.id)
          : adminHref.endpoints(tenantId, projectId),
      });
    },
  });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('admin.endpoints.newTitle')} description={t('admin.endpoints.newSubtitle')} />
      {isPending ? (
        <ResourceState kind="loading" rows={4} />
      ) : error ? (
        <ResourceState kind={classifyError(error)} detail={errorDetail(error)} error={error} />
      ) : (
        <ResourceForm
          mode="create"
          schema={endpointSchema(t, catalogs)}
          fields={endpointFields(t, catalogs)}
          initialValues={endpointDefaults(catalogs)}
          toPayload={toEndpointPayload}
          onCreate={(payload) => create.mutateAsync(payload as EndpointInput)}
          onCancel={() => void navigate({ to: adminHref.endpoints(tenantId, projectId) })}
          permission={createGuard(projectId)}
          testId="endpoint-form"
        />
      )}
    </div>
  );
}

/** « Tester » : une requête d'inférence, sa réponse brute. Le corps n'est pas gardé après l'envoi. */
function TestTab({ projectId, endpointId }: { projectId: string; endpointId: string }) {
  const { t } = useTranslation();
  const [response, setResponse] = useState<string | undefined>();
  return (
    <div className="max-w-3xl space-y-4" data-testid="endpoint-test">
      <p className="text-control text-muted-foreground">{t('admin.endpoints.test.hint')}</p>
      <ResourceForm
        mode="create"
        schema={inferSchema(t)}
        fields={inferFields(t)}
        initialValues={{ payload: INFER_EXAMPLE }}
        onCreate={async (values) => {
          const parsed = parseInferPayload((values as { payload: string }).payload);
          if (!parsed.ok) return;
          const result = await inferEndpoint(projectId, endpointId, parsed.payload);
          setResponse(JSON.stringify(result, null, 2));
        }}
        submitLabel={t('admin.endpoints.test.submit')}
        testId="endpoint-test-form"
      />
      {response !== undefined && (
        <CodeBlock
          label={t('admin.endpoints.test.response')}
          code={response}
          maxHeight="max-h-80"
          data-testid="endpoint-test-response"
        />
      )}
    </div>
  );
}

export function EndpointDetailPage({
  tenantId,
  projectId,
  endpointId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  endpointId: string;
  tab: EndpointTab;
  onTabChange: (tab: EndpointTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const endpoint = useQuery(endpointQuery(tenantId, projectId, endpointId));
  const name = endpoint.data?.name ?? endpointId;
  const resource = { type: 'endpoint', id: endpointId };
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchEndpoint>[2]) =>
      patchEndpoint(projectId, endpointId, operations),
    onSuccess: async () => {
      toast.success(t('admin.common.saved'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: endpointKeys.endpoint(tenantId, projectId, endpointId) }),
        queryClient.invalidateQueries({ queryKey: endpointKeys.all(tenantId, projectId) }),
      ]);
    },
  });
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('admin.endpoints.detail.tabs.summary'),
      content: () =>
        endpoint.data ? (
          <div className="max-w-3xl space-y-4">
            <DefinitionList testId="endpoint-summary">
              <DefinitionRow label={t('admin.endpoints.columns.type')}>
                <TypeLabel type={endpoint.data.type} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.endpoints.fields.model')}>
                <ModelVersionRef
                  tenantId={tenantId}
                  modelId={endpoint.data.model_id}
                  version={endpoint.data.model_version}
                />
              </DefinitionRow>
              <DefinitionRow label={t('admin.endpoints.fields.replicas')}>
                <span className="font-mono text-xs">{endpoint.data.replicas ?? '—'}</span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.endpoints.columns.instanceType')}>
                <span className="font-mono text-xs">{endpoint.data.instance_type ?? '—'}</span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.endpoints.fields.publicUrl')}>
                <span className="font-mono text-2xs text-muted-foreground">
                  {endpoint.data.public_url ?? '—'}
                </span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.endpoints.fields.owner')}>
                <OwnerName tenantId={tenantId} owner={endpoint.data.owner} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.labels')}>
                <LabelChips labels={endpoint.data.labels} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.updated')}>
                <span className="text-muted-foreground">
                  {endpoint.data.updated
                    ? formatRelative(new Date(endpoint.data.updated), new Date(), i18n.language)
                    : '—'}
                </span>
              </DefinitionRow>
            </DefinitionList>
            <p className="text-control text-muted-foreground">{endpoint.data.description || '—'}</p>
          </div>
        ) : null,
    },
    {
      id: 'usage',
      label: t('resourceUsage.tab'),
      content: () => <UsagePanel tenantId={tenantId} scope={{ kind: 'endpoint', projectId, endpointId }} />,
    },
    {
      id: 'logs',
      label: t('admin.endpoints.detail.tabs.logs'),
      content: () => (
        <LogEntriesTab
          query={endpointLogsQuery(tenantId, projectId, endpointId)}
          empty={t('admin.endpoints.detail.noLogs')}
          testId="endpoint-logs"
        />
      ),
    },
    {
      id: 'test',
      label: t('admin.endpoints.detail.tabs.test'),
      content: () => <TestTab projectId={projectId} endpointId={endpointId} />,
    },
    {
      id: 'definition',
      label: t('admin.endpoints.detail.tabs.definition'),
      permission: '/endpoint/edit',
      resource,
      content: () =>
        endpoint.data ? (
          <div className="max-w-3xl">
            <ResourceForm
              mode="edit"
              original={endpoint.data}
              schema={endpointEditSchema}
              fields={endpointEditFields(t)}
              initialValues={endpointEditValues(endpoint.data)}
              toPayload={(values) => toEndpointEditPayload(endpoint.data as Record<string, unknown>, values)}
              onPatch={(operations) => save.mutateAsync(operations)}
              testId="endpoint-definition"
            />
          </div>
        ) : null,
    },
    {
      id: 'access',
      label: t('admin.endpoints.detail.tabs.access'),
      content: () => (
        <ResourceAccess
          tenantId={tenantId}
          resource={resource}
          title={t('admin.common.accessTitle')}
          empty={{ title: t('admin.common.accessEmpty') }}
          testId="endpoint-access"
        />
      ),
    },
  ];
  return (
    <ResourceDetailPage
      title={<span className="font-mono">{name}</span>}
      status={<ResourceStatusBadge status={endpoint.data?.status} />}
      description={endpoint.data?.description ?? ''}
      backTo={adminHref.endpoints(tenantId, projectId)}
      backLabel={t('admin.endpoints.title')}
      state={{
        isPending: endpoint.isPending,
        error: endpoint.error,
        found: !endpoint.isSuccess || Boolean(endpoint.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(ENDPOINT_TABS.parse(next))}
      actions={
        <DeleteAction
          label={t('admin.endpoints.detail.delete')}
          confirm={t('admin.endpoints.detail.confirmDelete', { name })}
          deleted={t('admin.endpoints.detail.deleted', { name })}
          permission="/endpoint/delete"
          resource={resource}
          remove={() => deleteEndpoint(projectId, endpointId)}
          invalidate={[endpointKeys.all(tenantId, projectId)]}
          backTo={adminHref.endpoints(tenantId, projectId)}
          testId="endpoint-delete"
        />
      }
      testId="endpoint-detail"
    />
  );
}

/** Le modèle servi : son nom (lien vers le registre) et sa version. */
function ModelVersionRef({
  tenantId,
  modelId,
  version,
}: {
  tenantId: string;
  modelId: string | null | undefined;
  version: string | number | null | undefined;
}) {
  if (!modelId) return <span className="text-muted-foreground">—</span>;
  return (
    <span className="inline-flex items-baseline gap-1">
      <EntityRef tenantId={tenantId} kind="model" id={modelId} />
      <span className="font-mono text-xs text-muted-foreground">v{version ?? '?'}</span>
    </span>
  );
}
