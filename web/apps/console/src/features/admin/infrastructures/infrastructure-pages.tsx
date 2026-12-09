// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { CheckIcon, LockIcon, MinusIcon, PlusIcon, ServerIcon, ShieldAlertIcon } from 'lucide-react';
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  asPage,
  classifyError,
  errorDetail,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { usePlatformAdmin } from '@/auth/use-platform-admin';
import { Badge } from '@/components/ui/badge';
import { WorkloadIcon, workloadTech } from '@/components/ui/tech-icon';
import { DeleteAction } from '@/features/access/delete-action';
import { ResourceAccess } from '@/features/access/assignment-lists';
import { EphemeralMutations } from '@/features/access/ephemeral-mutations';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import { adminHref } from '../admin-href';
import { CapacityPanel } from '../quotas/quotas-page';
import { INFRASTRUCTURE_TABS, type InfrastructureTab } from '../shared/tabs';
import {
  createInfrastructure,
  deleteInfrastructure,
  infrastructureCapacityQuery,
  infrastructureKeys,
  infrastructurePublicIpsQuery,
  infrastructureQuery,
  infrastructureServicesQuery,
  infrastructuresFullQuery,
  instanceTypesFullQuery,
  instanceTypeSummary,
  patchInfrastructure,
  type ContractInfrastructureFull,
  type ContractInstanceTypeFull,
  type ContractServices,
  type InfrastructureInput,
} from './infrastructure-api';
import { InfrastructureCheckPanel } from './infrastructure-check';
import {
  infrastructureDefaults,
  infrastructureFields,
  infrastructureSchema,
  infrastructureServerError,
  infrastructureValuesOf,
  modeOf,
  toInfrastructureEditPayload,
  toInfrastructurePayload,
} from './infrastructure-forms';

/** Créer une infrastructure : `CommonActions.TENANT_ADMIN` (`InfrastructureManager#createInfrastructure`). */
const adminGuard = (tenantId: string) => ({
  permission: '/tenant/admin',
  resource: { type: 'tenant', id: tenantId },
});

/** Libellé d'un mode de connexion ; un mode inconnu (`frompod`) s'affiche tel quel. */
function useModeLabel() {
  const { t } = useTranslation();
  return (mode: string) =>
    mode === 'in-cluster'
      ? t('admin.infrastructures.inCluster')
      : mode === 'kubeconfig'
        ? t('admin.infrastructures.byKubeconfig')
        : mode;
}

/** Une infrastructure dont la cible est Kubernetes (seule à avoir des droits à vérifier). */
const isKubernetes = (infrastructure: ContractInfrastructureFull) =>
  (infrastructure.target?.type ?? infrastructure.type) === 'kubernetes';

/**
 * Fournisseur affiché par son logo (`infra-icon` du legacy) : `type` quand il nomme un fournisseur
 * (`aws`, `scaleway`…), sinon le `target.subtype` d'un cluster géré (`eks`, `aks`, `gke`).
 */
const providerOf = (infrastructure: ContractInfrastructureFull) =>
  workloadTech('infrastructure', infrastructure.type) ? infrastructure.type : infrastructure.target?.subtype;

/** Cible d'exécution lisible : « Kubernetes · dans le cluster » ; un kubeconfig n'est jamais montré. */
function TargetLabel({ infrastructure }: { infrastructure: ContractInfrastructureFull }) {
  const modeLabel = useModeLabel();
  const mode = infrastructure.target?.mode;
  return (
    <span className="inline-flex items-center gap-2">
      <WorkloadIcon
        kind="infrastructure"
        type={providerOf(infrastructure)}
        fallback={ServerIcon}
        className="size-3.5 text-muted-foreground"
      />
      <span>{infrastructure.type ?? infrastructure.target?.type ?? '—'}</span>
      {mode && <span className="text-muted-foreground">· {modeLabel(mode)}</span>}
    </span>
  );
}

/** Badge « Cluster non fiable » : seulement quand le serveur dit `trusted: false`. */
function UntrustedBadge({ infrastructure }: { infrastructure: ContractInfrastructureFull }) {
  const { t } = useTranslation();
  if (infrastructure.trusted !== false) return null;
  return (
    <Badge
      variant="warning"
      data-testid="infrastructure-untrusted"
      title={t('admin.infrastructures.trust.help')}
    >
      <ShieldAlertIcon aria-hidden />
      {t('admin.infrastructures.trust.untrusted')}
    </Badge>
  );
}

/** Avant l'envoi, à qui n'est pas admin plateforme : ce que coûte un kubeconfig, un namespace ou un contexte. */
function UntrustedWarning() {
  const { t } = useTranslation();
  const { isPlatformAdmin } = usePlatformAdmin();
  if (isPlatformAdmin) return null;
  return (
    <p
      role="note"
      data-testid="infrastructure-untrusted-warning"
      className="mt-4 rounded-lg border border-warning/30 bg-warning-subtle px-3 py-2 text-control text-warning-text"
    >
      {t('admin.infrastructures.trust.warning')}
    </p>
  );
}

/**
 * Infrastructures d'exécution du tenant (`GET /infrastructures`, tableau nu, filtré par
 * `/infrastructure/read`). Une infrastructure GLOBALE (livrée par le chantier 12) est vue par tous
 * les tenants ; c'est elle que prend un run quand elle est seule.
 */
export function InfrastructuresPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const infrastructures = useQuery(infrastructuresFullQuery(tenantId));
  const now = new Date();
  const columns: ListColumn<ContractInfrastructureFull>[] = [
    {
      id: 'name',
      header: t('admin.infrastructures.columns.name'),
      sortValue: (item) => item.name ?? '',
      cell: (item) => (
        <span className="inline-flex items-center gap-2">
          <span className="font-mono text-xs text-foreground">{item.name ?? item.id}</span>
          {item.locked && (
            <LockIcon className="size-3 text-muted-foreground" aria-label={t('admin.common.locked')} />
          )}
        </span>
      ),
    },
    {
      id: 'target',
      header: t('admin.infrastructures.columns.target'),
      cell: (item) => <TargetLabel infrastructure={item} />,
    },
    {
      id: 'location',
      header: t('admin.infrastructures.columns.location'),
      sortValue: (item) => item.location ?? '',
      cell: (item) => (
        <span className="text-muted-foreground">
          {[item.location, item.country].filter(Boolean).join(' · ') || '—'}
        </span>
      ),
    },
    {
      id: 'types',
      header: t('admin.infrastructures.columns.instanceTypes'),
      align: 'end',
      sortValue: (item) => item.allowed_instance_types?.length ?? 0,
      cell: (item) => <span className="tabular-nums">{item.allowed_instance_types?.length ?? 0}</span>,
    },
    {
      id: 'updated',
      header: t('admin.common.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (item) => item.updated ?? '',
      cell: (item) => (
        <span className="text-muted-foreground">
          {item.updated ? formatRelative(new Date(item.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractInfrastructureFull>
      title={t('admin.infrastructures.title')}
      description={t('admin.infrastructures.subtitle')}
      state={{
        isPending: infrastructures.isPending,
        error: infrastructures.error,
        data: asPage(infrastructures.data),
      }}
      columns={columns}
      rowKey={(item) => item.id ?? ''}
      rowHref={(item) => (item.id ? adminHref.infrastructure(tenantId, item.id) : undefined)}
      search={{
        placeholder: t('admin.infrastructures.searchPlaceholder'),
        text: (item) => `${item.name ?? ''} ${item.description ?? ''} ${item.location ?? ''}`,
      }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 20 }}
      primaryAction={{
        label: t('admin.infrastructures.new'),
        icon: PlusIcon,
        to: adminHref.newInfrastructure(tenantId),
        ...adminGuard(tenantId),
      }}
      empty={{
        title: t('admin.infrastructures.empty.title'),
        description: t('admin.infrastructures.empty.description'),
      }}
      testId="infrastructures-list"
    />
  );
}

export function InfrastructureCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const catalog = useQuery(instanceTypesFullQuery(tenantId));
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader
        title={t('admin.infrastructures.newTitle')}
        description={t('admin.infrastructures.newSubtitle')}
      />
      <p
        className="rounded-lg border bg-surface-2 px-3 py-2 text-control text-muted-foreground"
        data-testid="infrastructure-connection-hint"
      >
        {t('admin.infrastructures.connectionHint')}
      </p>
      {catalog.isPending ? (
        <ResourceState kind="loading" rows={4} />
      ) : catalog.error ? (
        <ResourceState
          kind={classifyError(catalog.error)}
          detail={errorDetail(catalog.error)}
          error={catalog.error}
        />
      ) : (
        // Le kubeconfig saisi ne doit pas survivre au formulaire dans le cache des mutations.
        <EphemeralMutations>
          <InfrastructureCreateForm tenantId={tenantId} types={catalog.data ?? []} />
        </EphemeralMutations>
      )}
    </div>
  );
}

function InfrastructureCreateForm({
  tenantId,
  types,
}: {
  tenantId: string;
  types: readonly ContractInstanceTypeFull[];
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const create = useMutation({
    mutationFn: (payload: InfrastructureInput) => createInfrastructure(payload),
    onSuccess: async (infrastructure) => {
      toast.success(t('admin.infrastructures.created', { name: infrastructure.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: infrastructureKeys.list(tenantId) });
      await navigate({
        to: infrastructure.id
          ? adminHref.infrastructure(tenantId, infrastructure.id)
          : adminHref.infrastructures(tenantId),
      });
    },
  });
  return (
    <ResourceForm
      mode="create"
      schema={infrastructureSchema(t, types)}
      fields={infrastructureFields(t, types, { mode: 'create' })}
      initialValues={infrastructureDefaults(types)}
      toPayload={(values) => toInfrastructurePayload(values, types)}
      onCreate={(payload) => create.mutateAsync(payload as InfrastructureInput)}
      onCancel={() => void navigate({ to: adminHref.infrastructures(tenantId) })}
      mapServerError={(error: ApiError) => infrastructureServerError(t, error)}
      permission={adminGuard(tenantId)}
      testId="infrastructure-form"
    >
      <UntrustedWarning />
    </ResourceForm>
  );
}

const SERVICE_KEYS = ['scheduler', 'logging', 'workflow', 'nvidia'] as const;

function Flag({ on }: { on: boolean }) {
  const { t } = useTranslation();
  return on ? (
    <span className="inline-flex items-center gap-1 text-success-text">
      <CheckIcon className="size-3.5" aria-hidden />
      {t('admin.common.yes')}
    </span>
  ) : (
    <span className="inline-flex items-center gap-1 text-muted-foreground">
      <MinusIcon className="size-3.5" aria-hidden />
      {t('admin.common.no')}
    </span>
  );
}

function ServicesTab({ services }: { services: ContractServices }) {
  const { t } = useTranslation();
  const runtimes = Object.entries(services.runtimes ?? {}).filter(([, value]) => typeof value === 'boolean');
  return (
    <div className="max-w-3xl space-y-6">
      <DefinitionList testId="infrastructure-services">
        {SERVICE_KEYS.map((key) => (
          <DefinitionRow key={key} label={t(`admin.infrastructures.services.${key}`)}>
            <Flag on={services[key] === true} />
          </DefinitionRow>
        ))}
      </DefinitionList>
      {runtimes.length > 0 && (
        <section className="space-y-2">
          <h3 className="text-sm font-medium text-foreground">
            {t('admin.infrastructures.services.runtimes')}
          </h3>
          <DefinitionList>
            {runtimes.map(([name, value]) => (
              <DefinitionRow key={name} label={name}>
                <Flag on={value === true} />
              </DefinitionRow>
            ))}
          </DefinitionList>
        </section>
      )}
    </div>
  );
}

function QueryTab<T>({
  query,
  render,
}: {
  query: { isPending: boolean; error: unknown; data: T | undefined };
  render: (data: T) => ReactNode;
}) {
  if (query.isPending) return <ResourceState kind="loading" rows={3} />;
  if (query.error)
    return (
      <ResourceState
        kind={classifyError(query.error)}
        detail={errorDetail(query.error)}
        error={query.error}
      />
    );
  return query.data === undefined ? null : <>{render(query.data)}</>;
}

function CapacityTab({ tenantId, id }: { tenantId: string; id: string }) {
  const { t } = useTranslation();
  const capacity = useQuery(infrastructureCapacityQuery(tenantId, id));
  const ips = useQuery(infrastructurePublicIpsQuery(tenantId, id));
  return (
    <div className="max-w-3xl space-y-6">
      <QueryTab
        query={capacity}
        render={(data) => <CapacityPanel capacity={data} testId="infrastructure-capacity" />}
      />
      <section className="space-y-2">
        <h3 className="text-sm font-medium text-foreground">{t('admin.infrastructures.publicIps')}</h3>
        <QueryTab
          query={ips}
          render={(data) => (
            <p className="font-mono text-xs text-foreground" data-testid="infrastructure-public-ips">
              {data.length > 0 ? data.join(', ') : '—'}
            </p>
          )}
        />
      </section>
    </div>
  );
}

function InstanceTypesTab({ tenantId, allowed }: { tenantId: string; allowed: readonly string[] }) {
  const { t, i18n } = useTranslation();
  const catalog = useQuery(instanceTypesFullQuery(tenantId));
  return (
    <QueryTab
      query={catalog}
      render={(types) => (
        <ul className="max-w-3xl divide-y rounded-lg border" data-testid="infrastructure-instance-types">
          {types
            .filter((type) => type.id && allowed.includes(type.id))
            .map((type) => (
              <li key={type.id} className="flex items-center justify-between gap-4 px-3 py-2 text-control">
                <Link
                  to={adminHref.instanceType(tenantId, type.id ?? '')}
                  className="font-mono text-xs text-primary-text hover:underline"
                >
                  {type.id}
                </Link>
                <span className="text-muted-foreground">{instanceTypeSummary(type, i18n.language)}</span>
              </li>
            ))}
          {allowed.length === 0 && (
            <li className="px-3 py-2 text-muted-foreground">{t('admin.infrastructures.noInstanceType')}</li>
          )}
        </ul>
      )}
    />
  );
}

function DefinitionTab({
  tenantId,
  infrastructure,
}: {
  tenantId: string;
  infrastructure: ContractInfrastructureFull;
}) {
  const catalog = useQuery(instanceTypesFullQuery(tenantId));
  return (
    <QueryTab
      query={catalog}
      render={(types) => (
        // Un nouveau kubeconfig part dans un JSON Patch : pas de trace dans le cache des mutations.
        <EphemeralMutations>
          <DefinitionForm tenantId={tenantId} infrastructure={infrastructure} types={types} />
        </EphemeralMutations>
      )}
    />
  );
}

function DefinitionForm({
  tenantId,
  infrastructure,
  types,
}: {
  tenantId: string;
  infrastructure: ContractInfrastructureFull;
  types: readonly ContractInstanceTypeFull[];
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const id = infrastructure.id ?? '';
  const currentMode = modeOf(infrastructure.target);
  const options = { currentMode, storedKubeconfig: currentMode === 'kubeconfig' };
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchInfrastructure>[1]) =>
      patchInfrastructure(id, operations),
    onSuccess: async () => {
      toast.success(t('admin.common.saved'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: infrastructureKeys.detail(tenantId, id) }),
        queryClient.invalidateQueries({ queryKey: infrastructureKeys.list(tenantId) }),
      ]);
    },
  });
  return (
    <div className="max-w-3xl">
      <ResourceForm
        mode="edit"
        original={infrastructure}
        schema={infrastructureSchema(t, types, options)}
        fields={infrastructureFields(t, types, { ...options, mode: 'edit' })}
        initialValues={infrastructureValuesOf(infrastructure, types)}
        toPayload={(values) =>
          toInfrastructureEditPayload(infrastructure as Record<string, unknown>, values, types)
        }
        onPatch={(operations) => save.mutateAsync(operations)}
        mapServerError={(error: ApiError) => infrastructureServerError(t, error)}
        testId="infrastructure-definition"
      >
        <UntrustedWarning />
      </ResourceForm>
    </div>
  );
}

export function InfrastructureDetailPage({
  tenantId,
  infrastructureId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  infrastructureId: string;
  tab: InfrastructureTab;
  onTabChange: (tab: InfrastructureTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const infrastructure = useQuery(infrastructureQuery(tenantId, infrastructureId));
  const services = useQuery({
    ...infrastructureServicesQuery(tenantId, infrastructureId),
    enabled: tab === 'services',
  });
  const name = infrastructure.data?.name ?? infrastructureId;
  const resource = { type: 'infrastructure', id: infrastructureId };

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('admin.infrastructures.detail.tabs.summary'),
      content: () =>
        infrastructure.data ? (
          <div className="space-y-4">
            {infrastructure.data.trusted === false && (
              <p
                id="infrastructure-untrusted-help"
                role="note"
                data-testid="infrastructure-untrusted-help"
                className="max-w-3xl rounded-lg border border-warning/30 bg-warning-subtle px-3 py-2 text-control text-warning-text"
              >
                {t('admin.infrastructures.trust.help')}
              </p>
            )}
            <DefinitionList testId="infrastructure-summary">
              <DefinitionRow label={t('admin.infrastructures.columns.target')}>
                <TargetLabel infrastructure={infrastructure.data} />
              </DefinitionRow>
              {isKubernetes(infrastructure.data) && (
                <DefinitionRow label={t('admin.infrastructures.fields.namespace')}>
                  {infrastructure.data.target?.namespace ? (
                    <span className="font-mono text-xs">{infrastructure.data.target.namespace}</span>
                  ) : (
                    <span className="text-muted-foreground">
                      {t('admin.infrastructures.platformNamespace')}
                    </span>
                  )}
                </DefinitionRow>
              )}
              {infrastructure.data.target?.mode === 'kubeconfig' && (
                <DefinitionRow label={t('admin.infrastructures.fields.context')}>
                  <span className="font-mono text-xs">
                    {infrastructure.data.target.context || t('admin.infrastructures.currentContext')}
                  </span>
                </DefinitionRow>
              )}
              <DefinitionRow label={t('admin.infrastructures.columns.location')}>
                {[infrastructure.data.location, infrastructure.data.country].filter(Boolean).join(' · ') ||
                  '—'}
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.description')}>
                <span className="text-muted-foreground">{infrastructure.data.description ?? '—'}</span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.identifier')}>
                <span className="font-mono text-xs text-muted-foreground">{infrastructure.data.id}</span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.created')}>
                <span className="text-muted-foreground">
                  {infrastructure.data.created
                    ? formatRelative(new Date(infrastructure.data.created), new Date(), i18n.language)
                    : '—'}
                </span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.locked')}>
                {infrastructure.data.locked ? t('admin.common.yes') : t('admin.common.no')}
              </DefinitionRow>
              {infrastructure.data.trusted !== undefined && (
                <DefinitionRow label={t('admin.infrastructures.trust.label')}>
                  {infrastructure.data.trusted ? (
                    <span className="text-success-text">{t('admin.infrastructures.trust.trusted')}</span>
                  ) : (
                    <span className="text-warning-text">{t('admin.infrastructures.trust.untrusted')}</span>
                  )}
                </DefinitionRow>
              )}
            </DefinitionList>
          </div>
        ) : null,
    },
    {
      id: 'capacity',
      label: t('admin.infrastructures.detail.tabs.capacity'),
      content: () => <CapacityTab tenantId={tenantId} id={infrastructureId} />,
    },
    {
      id: 'services',
      label: t('admin.infrastructures.detail.tabs.services'),
      content: () => <QueryTab query={services} render={(data) => <ServicesTab services={data} />} />,
    },
    {
      id: 'instanceTypes',
      label: t('admin.infrastructures.detail.tabs.instanceTypes'),
      badge: <Badge variant="secondary">{infrastructure.data?.allowed_instance_types?.length ?? 0}</Badge>,
      content: () => (
        <InstanceTypesTab tenantId={tenantId} allowed={infrastructure.data?.allowed_instance_types ?? []} />
      ),
    },
    ...(infrastructure.data && isKubernetes(infrastructure.data)
      ? [
          {
            id: 'check',
            label: t('admin.infrastructures.detail.tabs.check'),
            content: () => (
              <InfrastructureCheckPanel
                infrastructureId={infrastructureId}
                mode={modeOf(infrastructure.data?.target)}
              />
            ),
          } satisfies DetailTab,
        ]
      : []),
    {
      id: 'definition',
      label: t('admin.infrastructures.detail.tabs.definition'),
      permission: '/infrastructure/edit',
      resource,
      content: () =>
        infrastructure.data ? (
          <DefinitionTab tenantId={tenantId} infrastructure={infrastructure.data} />
        ) : null,
    },
    {
      id: 'access',
      label: t('admin.infrastructures.detail.tabs.access'),
      content: () => (
        <ResourceAccess
          tenantId={tenantId}
          resource={resource}
          title={t('admin.common.accessTitle')}
          description={t('admin.infrastructures.detail.accessHint')}
          empty={{ title: t('admin.common.accessEmpty') }}
          testId="infrastructure-access"
        />
      ),
    },
  ];
  return (
    <ResourceDetailPage
      title={<span className="font-mono">{name}</span>}
      status={infrastructure.data ? <UntrustedBadge infrastructure={infrastructure.data} /> : undefined}
      description={infrastructure.data?.description ?? ''}
      backTo={adminHref.infrastructures(tenantId)}
      backLabel={t('admin.infrastructures.title')}
      state={{
        isPending: infrastructure.isPending,
        error: infrastructure.error,
        found: !infrastructure.isSuccess || Boolean(infrastructure.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(INFRASTRUCTURE_TABS.parse(next))}
      actions={
        infrastructure.data?.locked ? undefined : (
          <DeleteAction
            label={t('admin.infrastructures.detail.delete')}
            confirm={t('admin.infrastructures.detail.confirmDelete', { name })}
            deleted={t('admin.infrastructures.detail.deleted', { name })}
            permission="/infrastructure/delete"
            resource={resource}
            remove={() => deleteInfrastructure(infrastructureId)}
            invalidate={[infrastructureKeys.list(tenantId)]}
            backTo={adminHref.infrastructures(tenantId)}
            testId="infrastructure-delete"
          />
        )
      }
      testId="infrastructure-detail"
    />
  );
}
