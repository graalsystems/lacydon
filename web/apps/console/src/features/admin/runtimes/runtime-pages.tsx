// SPDX-License-Identifier: Apache-2.0
import { queryOptions, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { HammerIcon, PackageIcon, PlusIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import { infrastructuresQuery, projectsQuery } from '@/api/queries';
import {
  asPage,
  Can,
  classifyError,
  errorDetail,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type FieldSpec,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { DeleteAction } from '@/features/access/delete-action';
import { DefinitionList, DefinitionRow, LabelChips } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import { adminHref } from '../admin-href';
import { LogEntriesTab } from '../shared/log-entries';
import { OwnerName } from '../shared/owner';
import { ResourceStatusBadge } from '../shared/status';
import { RUNTIME_TABS, type RuntimeTab } from '../shared/tabs';
import {
  buildImage,
  getBuildLogs,
  buildQuery,
  buildsQuery,
  createRuntime,
  createRuntimeVersion,
  FINAL_BUILD_STATUSES,
  deleteRuntime,
  runtimeKeys,
  runtimeQuery,
  runtimesQuery,
  runtimeVersionQuery,
  runtimeVersionsQuery,
  startBuild,
  versionDependenciesQuery,
  type ContractBuild,
  type ContractDependency,
  type ContractRuntime,
  type ContractRuntimeVersion,
  type RuntimeInput,
  type RuntimeVersionInput,
} from './runtime-api';
import {
  runtimeDefaults,
  runtimeFields,
  runtimeSchema,
  toRuntimePayload,
  toVersionPayload,
  versionDefaults,
  versionFields,
  versionSchema,
} from './runtime-forms';

/**
 * Créer, construire, supprimer un runtime de l'organisation : administrateur du locataire (`/tenant/admin`,
 * `RuntimeManager`, ADR 0097). Le catalogue de la plateforme reste à l'administrateur de la plateforme.
 */
const adminGuard = (tenantId: string) => ({
  permission: '/tenant/admin',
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

/**
 * Runtimes (porting README #39) : les environnements d'exécution des jobs, avec leurs versions
 * (images) et les dépendances de chaque version. La graine du backend est vide (revue RT-17) ; le
 * mock porte les 4 runtimes du périmètre, versions alignées sur les images `runtime-images/`.
 */
export function RuntimesPage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const runtimes = useQuery(runtimesQuery(tenantId));
  const columns: ListColumn<ContractRuntime>[] = [
    {
      id: 'name',
      header: t('admin.runtimes.columns.name'),
      sortValue: (runtime) => runtime.name ?? '',
      cell: (runtime) => (
        <span className="inline-flex items-center gap-2">
          <PackageIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="text-foreground">{runtime.name ?? runtime.id}</span>
        </span>
      ),
    },
    {
      id: 'technical',
      header: t('admin.runtimes.columns.technicalName'),
      sortValue: (runtime) => runtime.technical_name ?? '',
      cell: (runtime) => (
        <span className="font-mono text-xs text-muted-foreground">{runtime.technical_name ?? '—'}</span>
      ),
    },
    {
      id: 'scope',
      header: t('admin.runtimes.columns.scope'),
      sortValue: (runtime) => runtime.scope ?? '',
      cell: (runtime) => (
        <span className="text-muted-foreground">
          {runtime.scope === 'tenant'
            ? t('admin.runtimes.scopes.tenant')
            : t('admin.runtimes.scopes.platform')}
        </span>
      ),
    },
    {
      id: 'status',
      header: t('admin.runtimes.columns.status'),
      sortValue: (runtime) => runtime.status ?? '',
      cell: (runtime) => <ResourceStatusBadge status={runtime.status} />,
    },
    {
      id: 'enabled',
      header: t('admin.runtimes.columns.enabled'),
      cell: (runtime) => (
        <span className="text-muted-foreground">
          {runtime.enabled ? t('admin.common.yes') : t('admin.common.no')}
        </span>
      ),
    },
    {
      id: 'updated',
      header: t('admin.common.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (runtime) => runtime.updated ?? '',
      cell: (runtime) => <Relative value={runtime.updated} />,
    },
  ];
  return (
    <ResourceListPage<ContractRuntime>
      title={t('admin.runtimes.title')}
      description={t('admin.runtimes.subtitle')}
      state={{ isPending: runtimes.isPending, error: runtimes.error, data: asPage(runtimes.data) }}
      columns={columns}
      rowKey={(runtime) => runtime.id ?? ''}
      rowHref={(runtime) => (runtime.id ? adminHref.runtime(tenantId, runtime.id) : undefined)}
      search={{
        placeholder: t('admin.runtimes.searchPlaceholder'),
        text: (runtime) =>
          `${runtime.name ?? ''} ${runtime.technical_name ?? ''} ${runtime.description ?? ''}`,
      }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 20 }}
      primaryAction={{
        label: t('admin.runtimes.new'),
        icon: PlusIcon,
        to: adminHref.newRuntime(tenantId),
        ...adminGuard(tenantId),
      }}
      empty={{ title: t('admin.runtimes.empty.title'), description: t('admin.runtimes.empty.description') }}
      testId="runtimes-list"
    />
  );
}

export function RuntimeCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const create = useMutation({
    mutationFn: (payload: RuntimeInput) => createRuntime(payload),
    onSuccess: async (runtime) => {
      toast.success(t('admin.runtimes.created', { name: runtime.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: runtimeKeys.runtimes(tenantId) });
      await navigate({
        to: runtime.id ? adminHref.runtime(tenantId, runtime.id) : adminHref.runtimes(tenantId),
      });
    },
  });
  const projects = useQuery(projectsQuery(tenantId));
  const projectOptions = (projects.data?.items ?? [])
    .filter((item) => item.id)
    .map((item) => ({ value: item.id as string, label: item.name ?? (item.id as string) }));
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('admin.runtimes.newTitle')} description={t('admin.runtimes.newSubtitle')} />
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
          schema={runtimeSchema(t)}
          fields={runtimeFields(t, projectOptions)}
          initialValues={runtimeDefaults(projectOptions[0]?.value ?? '')}
          toPayload={toRuntimePayload}
          onCreate={(payload) => create.mutateAsync(payload as RuntimeInput)}
          onCancel={() => void navigate({ to: adminHref.runtimes(tenantId) })}
          permission={adminGuard(tenantId)}
          testId="runtime-form"
        />
      )}
    </div>
  );
}

/** Nouvelle version d'un runtime de l'organisation : ses paquets pip, épinglés (ADR 0097). */
export function RuntimeVersionCreatePage({ tenantId, runtimeId }: { tenantId: string; runtimeId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const create = useMutation({
    mutationFn: (payload: RuntimeVersionInput) => createRuntimeVersion(runtimeId, payload),
    onSuccess: async (version) => {
      toast.success(t('admin.runtimes.versions.created', { name: version.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: runtimeKeys.versions(tenantId, runtimeId) });
      await navigate({
        to: version.id
          ? adminHref.runtimeVersion(tenantId, runtimeId, version.id)
          : adminHref.runtime(tenantId, runtimeId),
      });
    },
  });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader
        title={t('admin.runtimes.versions.newTitle')}
        description={t('admin.runtimes.versions.newSubtitle')}
      />
      <ResourceForm
        mode="create"
        schema={versionSchema(t)}
        fields={versionFields(t)}
        initialValues={versionDefaults()}
        toPayload={toVersionPayload}
        onCreate={(payload) => create.mutateAsync(payload as RuntimeVersionInput)}
        onCancel={() => void navigate({ to: adminHref.runtime(tenantId, runtimeId) })}
        permission={adminGuard(tenantId)}
        testId="runtime-version-form"
      />
    </div>
  );
}

const required = z.custom<string>((value) => typeof value === 'string' && value.trim() !== '', 'required');
const buildSchema = z.object({ version_id: required, infrastructure_id: required });
type BuildInput = { versionId: string; infrastructureId: string };

/**
 * Construire une version (ADR 0097) : `PATCH …/builds?version_id=&infrastructure_id=`, puis le suivi de la
 * construction (statut relu, journal).
 */
export function RuntimeBuildCreatePage({ tenantId, runtimeId }: { tenantId: string; runtimeId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const versions = useQuery(runtimeVersionsQuery(tenantId, runtimeId));
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const start = useMutation({
    mutationFn: (input: BuildInput) => startBuild(runtimeId, input),
    onSuccess: async (started) => {
      toast.success(t('admin.runtimes.builds.started', { name: started.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: runtimeKeys.builds(tenantId, runtimeId) });
      await navigate({
        to: started.id
          ? adminHref.runtimeBuild(tenantId, runtimeId, started.id)
          : adminHref.runtime(tenantId, runtimeId),
      });
    },
  });
  const pending = versions.isPending || infrastructures.isPending;
  const failure = versions.error ?? infrastructures.error;
  const versionOptions = [...(versions.data ?? [])]
    .filter((item) => item.id)
    .sort((a, b) => (b.created ?? '').localeCompare(a.created ?? ''))
    .map((item) => ({ value: item.id as string, label: item.name ?? (item.id as string) }));
  const infraOptions = (infrastructures.data ?? [])
    .filter((item) => item.id)
    .map((item) => ({ value: item.id as string, label: item.name ?? (item.id as string) }));
  const fields: FieldSpec[] = [
    {
      name: 'version_id',
      kind: 'select',
      label: t('admin.runtimes.builds.fields.version'),
      required: true,
      options: versionOptions,
    },
    {
      name: 'infrastructure_id',
      kind: 'select',
      label: t('admin.runtimes.builds.fields.infrastructure'),
      required: true,
      options: infraOptions,
    },
  ];
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader
        title={t('admin.runtimes.builds.newTitle')}
        description={t('admin.runtimes.builds.newSubtitle')}
      />
      {pending ? (
        <ResourceState kind="loading" rows={2} />
      ) : failure ? (
        <ResourceState kind={classifyError(failure)} detail={errorDetail(failure)} error={failure} />
      ) : (
        <ResourceForm
          mode="create"
          schema={buildSchema}
          fields={fields}
          initialValues={{
            version_id: versionOptions[0]?.value ?? '',
            infrastructure_id: infraOptions[0]?.value ?? '',
          }}
          toPayload={(values) => ({
            versionId: String(values['version_id'] ?? ''),
            infrastructureId: String(values['infrastructure_id'] ?? ''),
          })}
          onCreate={(payload) => start.mutateAsync(payload as BuildInput)}
          onCancel={() => void navigate({ to: adminHref.runtime(tenantId, runtimeId) })}
          permission={adminGuard(tenantId)}
          testId="runtime-build-form"
        />
      )}
    </div>
  );
}

function VersionsTab({
  tenantId,
  runtimeId,
  owned,
}: {
  tenantId: string;
  runtimeId: string;
  owned: boolean;
}) {
  const { t } = useTranslation();
  const versions = useQuery(runtimeVersionsQuery(tenantId, runtimeId));
  const columns: ListColumn<ContractRuntimeVersion>[] = [
    {
      id: 'name',
      header: t('admin.runtimes.versions.columns.name'),
      sortValue: (version) => version.name ?? '',
      cell: (version) => (
        <span className="font-mono text-xs text-foreground">{version.name ?? version.id}</span>
      ),
    },
    {
      id: 'image',
      header: t('admin.runtimes.versions.columns.image'),
      cell: (version) => (
        <span className="font-mono text-xs text-muted-foreground">{version.technical_name ?? '—'}</span>
      ),
    },
    {
      id: 'built',
      header: t('admin.runtimes.versions.columns.built'),
      cell: (version) => (
        <span className="font-mono text-xs text-muted-foreground" title={version.image}>
          {version.image ? `…@${version.image.split('@')[1]?.slice(0, 19) ?? ''}` : '—'}
        </span>
      ),
    },
    {
      id: 'created',
      header: t('admin.common.created'),
      align: 'end',
      sortValue: (version) => version.created ?? '',
      cell: (version) => <Relative value={version.created} />,
    },
  ];
  return (
    <ResourceListPage<ContractRuntimeVersion>
      title={t('admin.runtimes.versions.title')}
      state={{ isPending: versions.isPending, error: versions.error, data: asPage(versions.data) }}
      columns={columns}
      rowKey={(version) => version.id ?? ''}
      rowHref={(version) =>
        version.id ? adminHref.runtimeVersion(tenantId, runtimeId, version.id) : undefined
      }
      defaultSort={{ columnId: 'name', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      {...(owned
        ? {
            primaryAction: {
              label: t('admin.runtimes.versions.new'),
              icon: PlusIcon,
              to: adminHref.newRuntimeVersion(tenantId, runtimeId),
              ...adminGuard(tenantId),
            },
          }
        : {})}
      empty={{ title: t('admin.runtimes.versions.empty') }}
      testId="runtime-versions"
    />
  );
}

function BuildsTab({ tenantId, runtimeId, owned }: { tenantId: string; runtimeId: string; owned: boolean }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const builds = useQuery(buildsQuery(tenantId, runtimeId));
  const columns: ListColumn<ContractBuild>[] = [
    {
      id: 'name',
      header: t('admin.runtimes.builds.columns.name'),
      sortValue: (item) => item.created ?? '',
      cell: (item) => <span className="font-mono text-xs text-foreground">{item.name ?? item.id}</span>,
    },
    {
      id: 'status',
      header: t('admin.runtimes.columns.status'),
      cell: (item) => <ResourceStatusBadge status={item.status} />,
    },
    {
      id: 'initiator',
      header: t('admin.runtimes.builds.columns.initiator'),
      cell: (item) => <OwnerName tenantId={tenantId} owner={item.initiator} />,
    },
    {
      id: 'created',
      header: t('admin.common.created'),
      align: 'end',
      sortValue: (item) => item.created ?? '',
      cell: (item) => <Relative value={item.created} />,
    },
  ];
  return (
    <div className="space-y-3">
      <p className="px-6 text-control text-muted-foreground">
        {owned ? t('admin.runtimes.builds.warning') : t('admin.runtimes.builds.catalog')}
      </p>
      <ResourceListPage<ContractBuild>
        title={t('admin.runtimes.builds.title')}
        state={{ isPending: builds.isPending, error: builds.error, data: asPage(builds.data) }}
        columns={columns}
        rowKey={(item) => item.id ?? ''}
        rowHref={(item) => (item.id ? adminHref.runtimeBuild(tenantId, runtimeId, item.id) : undefined)}
        defaultSort={{ columnId: 'created', direction: 'desc' }}
        pagination={{ mode: 'client', size: 20 }}
        secondaryActions={
          owned ? (
            <Can {...adminGuard(tenantId)} mode="disable">
              <Button
                size="sm"
                onClick={() => void navigate({ to: adminHref.newRuntimeBuild(tenantId, runtimeId) })}
                data-testid="runtime-build"
              >
                <HammerIcon />
                {t('admin.runtimes.builds.start')}
              </Button>
            </Can>
          ) : undefined
        }
        empty={{ title: t('admin.runtimes.builds.empty') }}
        testId="runtime-builds"
      />
    </div>
  );
}

export function RuntimeDetailPage({
  tenantId,
  runtimeId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  runtimeId: string;
  tab: RuntimeTab;
  onTabChange: (tab: RuntimeTab) => void;
}) {
  const { t } = useTranslation();
  const runtime = useQuery(runtimeQuery(tenantId, runtimeId));
  const name = runtime.data?.name ?? runtimeId;
  const owned = runtime.data?.scope === 'tenant';
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('admin.runtimes.detail.tabs.summary'),
      content: () =>
        runtime.data ? (
          <div className="max-w-3xl space-y-6">
            <DefinitionList testId="runtime-summary">
              <DefinitionRow label={t('admin.runtimes.columns.technicalName')}>
                <span className="font-mono text-xs">{runtime.data.technical_name ?? '—'}</span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.runtimes.columns.scope')}>
                {owned ? t('admin.runtimes.scopes.tenant') : t('admin.runtimes.scopes.platform')}
              </DefinitionRow>
              {runtime.data.base && (
                <DefinitionRow label={t('admin.runtimes.fields.base')}>
                  <span className="font-mono text-xs">{runtime.data.base}</span>
                </DefinitionRow>
              )}
              <DefinitionRow label={t('admin.runtimes.columns.status')}>
                <ResourceStatusBadge status={runtime.data.status} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.runtimes.columns.enabled')}>
                {runtime.data.enabled ? t('admin.common.yes') : t('admin.common.no')}
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.labels')}>
                <LabelChips labels={runtime.data.labels} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.updated')}>
                <Relative value={runtime.data.updated} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.identifier')}>
                <span className="font-mono text-xs text-muted-foreground">{runtime.data.id}</span>
              </DefinitionRow>
            </DefinitionList>
            <p className="text-control text-muted-foreground">{runtime.data.description || '—'}</p>
            {runtime.data.dockerfile && (
              <CodeBlock label={t('admin.runtimes.fields.dockerfile')} code={runtime.data.dockerfile} />
            )}
          </div>
        ) : null,
    },
    {
      id: 'versions',
      label: t('admin.runtimes.detail.tabs.versions'),
      content: () => <VersionsTab tenantId={tenantId} runtimeId={runtimeId} owned={owned} />,
    },
    {
      id: 'builds',
      label: t('admin.runtimes.detail.tabs.builds'),
      content: () => <BuildsTab tenantId={tenantId} runtimeId={runtimeId} owned={owned} />,
    },
  ];
  return (
    <ResourceDetailPage
      title={name}
      status={<ResourceStatusBadge status={runtime.data?.status} />}
      description={
        runtime.data?.technical_name ? <span className="font-mono">{runtime.data.technical_name}</span> : ''
      }
      backTo={adminHref.runtimes(tenantId)}
      backLabel={t('admin.runtimes.title')}
      state={{
        isPending: runtime.isPending,
        error: runtime.error,
        found: !runtime.isSuccess || Boolean(runtime.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(RUNTIME_TABS.parse(next))}
      actions={
        <DeleteAction
          label={t('admin.runtimes.detail.delete')}
          confirm={t('admin.runtimes.detail.confirmDelete', { name })}
          deleted={t('admin.runtimes.detail.deleted', { name })}
          {...adminGuard(tenantId)}
          remove={() => deleteRuntime(runtimeId)}
          invalidate={[runtimeKeys.runtimes(tenantId)]}
          backTo={adminHref.runtimes(tenantId)}
          testId="runtime-delete"
        />
      }
      testId="runtime-detail"
    />
  );
}

/** Version d'un runtime (porting README #43) : l'image et ses dépendances. */
export function RuntimeVersionPage({
  tenantId,
  runtimeId,
  versionId,
}: {
  tenantId: string;
  runtimeId: string;
  versionId: string;
}) {
  const { t } = useTranslation();
  const version = useQuery(runtimeVersionQuery(tenantId, runtimeId, versionId));
  const dependencies = useQuery(versionDependenciesQuery(tenantId, runtimeId, versionId));
  const columns: ListColumn<ContractDependency>[] = [
    {
      id: 'reference',
      header: t('admin.runtimes.dependencies.reference'),
      sortValue: (dependency) => dependency.reference ?? '',
      cell: (dependency) => <span className="font-mono text-xs text-foreground">{dependency.reference}</span>,
    },
    {
      id: 'version',
      header: t('admin.runtimes.dependencies.version'),
      align: 'end',
      cell: (dependency) => (
        <span className="font-mono text-xs text-muted-foreground">{dependency.version ?? '—'}</span>
      ),
    },
  ];
  return (
    <ResourceDetailPage
      title={<span className="font-mono">{version.data?.name ?? versionId}</span>}
      description={
        version.data?.technical_name ? <span className="font-mono">{version.data.technical_name}</span> : ''
      }
      backTo={adminHref.runtime(tenantId, runtimeId)}
      backLabel={t('admin.runtimes.detail.tabs.versions')}
      state={{
        isPending: version.isPending,
        error: version.error,
        found: !version.isSuccess || Boolean(version.data?.id),
      }}
      tabs={[
        {
          id: 'dependencies',
          label: t('admin.runtimes.dependencies.title'),
          content: () => (
            <div className="space-y-4">
              <BuiltImage image={version.data?.image} help={t('admin.runtimes.versions.imageHelp')} />
              <ResourceListPage<ContractDependency>
                title={t('admin.runtimes.dependencies.title')}
                description={version.data?.description ?? ''}
                state={{
                  isPending: dependencies.isPending,
                  error: dependencies.error,
                  data: asPage(dependencies.data),
                }}
                columns={columns}
                rowKey={(dependency) => dependency.id ?? dependency.reference ?? ''}
                search={{ text: (dependency) => dependency.reference ?? '' }}
                defaultSort={{ columnId: 'reference', direction: 'asc' }}
                pagination={{ mode: 'client', size: 50 }}
                empty={{ title: t('admin.runtimes.dependencies.empty') }}
                testId="runtime-dependencies"
              />
            </div>
          ),
        },
      ]}
      activeTab="dependencies"
      onTabChange={() => undefined}
      testId="runtime-version-detail"
    />
  );
}

/** Construction d'un runtime (porting README #42) : statut et journal. */
export function RuntimeBuildPage({
  tenantId,
  runtimeId,
  buildId,
}: {
  tenantId: string;
  runtimeId: string;
  buildId: string;
}) {
  const { t } = useTranslation();
  const build = useQuery(buildQuery(tenantId, runtimeId, buildId));
  const running = !FINAL_BUILD_STATUSES.has(String(build.data?.status ?? '').toLowerCase());
  return (
    <ResourceDetailPage
      title={<span className="font-mono">{build.data?.name ?? buildId}</span>}
      status={<ResourceStatusBadge status={build.data?.status} />}
      description={build.data?.description ?? ''}
      backTo={adminHref.runtime(tenantId, runtimeId)}
      backLabel={t('admin.runtimes.detail.tabs.builds')}
      state={{
        isPending: build.isPending,
        error: build.error,
        found: !build.isSuccess || Boolean(build.data?.id),
      }}
      tabs={[
        {
          id: 'logs',
          label: t('admin.runtimes.builds.logs'),
          content: () => (
            <div className="space-y-4">
              <BuiltImage
                image={buildImage(build.data)}
                help={
                  buildImage(build.data)
                    ? t('admin.runtimes.versions.imageHelp')
                    : t('admin.runtimes.builds.noImage')
                }
              />
              <LogEntriesTab
                query={queryOptions({
                  // Le statut dans la clé : la fin de la construction relit le journal une dernière fois.
                  queryKey: [
                    ...runtimeKeys.buildLogs(tenantId, runtimeId, buildId),
                    String(build.data?.status ?? ''),
                  ],
                  queryFn: ({ signal }) => getBuildLogs(runtimeId, buildId, signal),
                  refetchInterval: running ? 3000 : false,
                })}
                empty={t('admin.runtimes.builds.noLogs')}
                testId="runtime-build-logs"
              />
            </div>
          ),
        },
      ]}
      activeTab="logs"
      onTabChange={() => undefined}
      testId="runtime-build-detail"
    />
  );
}

/** L'image construite, épinglée par digest, copiable ; sinon l'explication de son absence. */
function BuiltImage({ image, help }: { image: string | undefined; help: string }) {
  const { t } = useTranslation();
  return (
    <div className="max-w-4xl space-y-1" data-testid="runtime-built-image">
      {image ? (
        <CodeBlock label={t('admin.runtimes.versions.image')} code={image} />
      ) : (
        <p className="text-control text-muted-foreground">{t('admin.runtimes.versions.notBuilt')}</p>
      )}
      <p className="text-control text-muted-foreground">{help}</p>
    </div>
  );
}
