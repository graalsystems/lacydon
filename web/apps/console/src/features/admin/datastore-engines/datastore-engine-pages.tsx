// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { RotateCcwIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  asPage,
  classifyError,
  problemDescription,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { usePlatformAdmin } from '@/auth/use-platform-admin';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatDate } from '@/features/data/format';
import {
  DATASTORE_ENGINES,
  datastoreEnginesQuery,
  datastoreKeys,
  deleteTenantEnginePolicy,
  isDataStoreEngine,
  setDefaultEnginePolicy,
  setTenantEnginePolicy,
  type ContractDataStoreEngine,
  type DataStoreEngineId,
} from '@/features/data/datastores/datastore-api';
import { unavailability } from '@/features/data/datastores/datastore-model';
import { EngineLabel } from '@/features/data/datastores/datastore-ui';
import { EntityRef } from '@/features/references/entity-ref';
import { adminHref } from '../admin-href';
import {
  isDataStoreEngineTab,
  policyFields,
  policySchema,
  policyValues,
  toPolicyInput,
  type DataStoreEngineTab,
  type PolicyScope,
} from './engine-policy';

/**
 * Politique des moteurs de magasins gérés (ADR 0120, décision D4) — écran de la PLATEFORME : comme la page
 * « Abonnement », il n'existe que pour l'administrateur de la plateforme (`usePlatformAdmin`, déduit de la
 * session, sans requête ; l'entrée de navigation porte `scope: 'platform'`). Le backend refuse de toute façon
 * (403 `UNAUTHORIZED`, administrateur du locataire compris).
 *
 * La liste lit `GET /datastore-engines` : la politique EFFECTIVE pour le locataire de l'URL (`scope` : sa ligne,
 * ou le défaut), la capacité de chaque moteur et sa disponibilité. Le détail d'un moteur écrit :
 *   - la politique PAR DÉFAUT (`PUT /datastore-engines/{engine}`) ;
 *   - la SURCHARGE du locataire de l'URL (`PUT /tenants/{tenantId}/datastore-engines/{engine}`), où s'atteste la
 *     licence Neo4j Enterprise (BYOL : référence, auteur et date posés par le serveur), et son retrait (`DELETE`).
 * Le contrat ne rend pas la politique par défaut à un locataire qui a sa propre ligne : son formulaire part
 * alors de la politique effective, ce que l'écran dit.
 */
function PlatformOnly({ children }: { children: React.ReactNode }) {
  const { isPlatformAdmin } = usePlatformAdmin();
  return isPlatformAdmin ? <>{children}</> : <ResourceState kind="forbidden" />;
}

const replicasOf = (engine: ContractDataStoreEngine) =>
  `${engine.min_replicas ?? '—'} · ${engine.default_replicas ?? '—'} · ${engine.max_replicas ?? '—'}`;

export function DataStoreEnginesPage({ tenantId }: { tenantId: string }) {
  return (
    <PlatformOnly>
      <EnginesList tenantId={tenantId} />
    </PlatformOnly>
  );
}

function EnginesList({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const engines = useQuery(datastoreEnginesQuery(tenantId));
  const rows = (engines.data ?? [])
    .slice()
    .sort(
      (a, b) =>
        DATASTORE_ENGINES.indexOf(a.engine as DataStoreEngineId) -
        DATASTORE_ENGINES.indexOf(b.engine as DataStoreEngineId),
    );
  const columns: ListColumn<ContractDataStoreEngine>[] = [
    {
      id: 'engine',
      header: t('datastores.policy.columns.engine'),
      sortValue: (engine) => engine.engine ?? '',
      cell: (engine) => <EngineLabel engine={engine.engine} />,
    },
    {
      id: 'availability',
      header: t('datastores.policy.columns.availability'),
      cell: (engine) => <Availability engine={engine} />,
    },
    {
      id: 'replicas',
      header: t('datastores.policy.columns.replicas'),
      align: 'end',
      cell: (engine) => <span className="font-mono text-xs tabular-nums">{replicasOf(engine)}</span>,
    },
    {
      id: 'copies',
      header: t('datastores.policy.columns.copies'),
      align: 'end',
      cell: (engine) => <span className="tabular-nums">{engine.max_copies ?? '—'}</span>,
    },
    {
      id: 'capability',
      header: t('datastores.policy.columns.capability'),
      cell: (engine) => (
        <span className="text-muted-foreground">
          {t('datastores.policy.capabilityShort', {
            max: engine.capability?.max_replicas ?? '—',
            copies: engine.capability?.copies ? (engine.capability.max_copies ?? '—') : 1,
          })}
        </span>
      ),
    },
    {
      id: 'editions',
      header: t('datastores.policy.columns.editions'),
      cell: (engine) => (
        <span className="text-muted-foreground">
          {(engine.editions ?? [])
            .map((edition) => t(`datastores.editions.${edition}`, { defaultValue: edition }))
            .join(', ') || '—'}
        </span>
      ),
    },
    {
      id: 'scope',
      header: t('datastores.policy.columns.scope'),
      cell: (engine) => (
        <Badge
          variant={engine.scope === 'tenant' ? 'info' : 'secondary'}
          data-testid={`engine-scope-${engine.engine}`}
        >
          {t(`datastores.policy.scopes.${engine.scope === 'tenant' ? 'tenant' : 'default'}`)}
        </Badge>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractDataStoreEngine>
      title={t('datastores.policy.title')}
      description={t('datastores.policy.subtitle', { tenant: tenantId })}
      state={{ isPending: engines.isPending, error: engines.error, data: asPage(rows) }}
      columns={columns}
      rowKey={(engine) => engine.engine ?? ''}
      rowHref={(engine) => (engine.engine ? adminHref.datastoreEngine(tenantId, engine.engine) : undefined)}
      pagination={{ mode: 'client', size: 20 }}
      testId="datastore-engines-list"
    />
  );
}

function Availability({ engine }: { engine: ContractDataStoreEngine }) {
  const { t } = useTranslation();
  const why = unavailability(engine);
  return why ? (
    <Badge variant="warning" title={engine.unavailable_reason ?? ''}>
      {t(`datastores.policy.availability.${why}`)}
    </Badge>
  ) : (
    <Badge variant="success">{t('datastores.policy.availability.available')}</Badge>
  );
}

export function DataStoreEnginePage({
  tenantId,
  engine,
  tab,
  onTabChange,
}: {
  tenantId: string;
  engine: string;
  tab: DataStoreEngineTab;
  onTabChange: (tab: DataStoreEngineTab) => void;
}) {
  return (
    <PlatformOnly>
      <EngineDetail tenantId={tenantId} engine={engine} tab={tab} onTabChange={onTabChange} />
    </PlatformOnly>
  );
}

function EngineDetail({
  tenantId,
  engine,
  tab,
  onTabChange,
}: {
  tenantId: string;
  engine: string;
  tab: DataStoreEngineTab;
  onTabChange: (tab: DataStoreEngineTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const engines = useQuery(datastoreEnginesQuery(tenantId));
  const policy = engines.data?.find((item) => item.engine === engine);
  const known = isDataStoreEngine(engine) ? engine : undefined;

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('datastores.policy.tabs.summary'),
      content: () =>
        policy ? (
          <div className="space-y-4">
            <DefinitionList testId="datastore-engine-summary">
              <DefinitionRow label={t('datastores.policy.columns.availability')}>
                <Availability engine={policy} />
              </DefinitionRow>
              {policy.unavailable_reason && (
                <DefinitionRow label={t('datastores.policy.reason')}>
                  <span className="font-mono text-xs">{policy.unavailable_reason}</span>
                </DefinitionRow>
              )}
              <DefinitionRow label={t('datastores.policy.columns.scope')}>
                {t(`datastores.policy.scopes.${policy.scope === 'tenant' ? 'tenant' : 'default'}`)}
              </DefinitionRow>
              <DefinitionRow label={t('datastores.policy.columns.replicas')}>
                <span className="font-mono text-xs">{replicasOf(policy)}</span>
              </DefinitionRow>
              <DefinitionRow label={t('datastores.policy.columns.copies')}>
                {policy.max_copies ?? '—'}
              </DefinitionRow>
              <DefinitionRow label={t('datastores.policy.capability.maxReplicas')}>
                {policy.capability?.max_replicas ?? '—'}
              </DefinitionRow>
              <DefinitionRow label={t('datastores.policy.capability.forbidden')}>
                {(policy.capability?.forbidden_replicas ?? []).join(', ') || '—'}
              </DefinitionRow>
              <DefinitionRow label={t('datastores.policy.capability.copies')}>
                {policy.capability?.copies
                  ? t('datastores.policy.capability.copiesUpTo', { max: policy.capability.max_copies ?? '—' })
                  : t('datastores.policy.capability.noCopies')}
              </DefinitionRow>
              <DefinitionRow label={t('datastores.policy.capability.scaleDown')}>
                {t(
                  policy.capability?.scale_down
                    ? 'datastores.policy.capability.yes'
                    : 'datastores.policy.capability.no',
                )}
              </DefinitionRow>
              {engine === 'neo4j' && (
                <>
                  <DefinitionRow label={t('datastores.policy.columns.editions')}>
                    {(policy.editions ?? [])
                      .map((edition) => t(`datastores.editions.${edition}`, { defaultValue: edition }))
                      .join(', ') || '—'}
                  </DefinitionRow>
                  <DefinitionRow label={t('datastores.policy.licence.reference')}>
                    <span className="font-mono text-xs" data-testid="datastore-engine-licence">
                      {policy.licence_reference ?? t('datastores.policy.licence.none')}
                    </span>
                  </DefinitionRow>
                  <DefinitionRow label={t('datastores.policy.licence.attestedBy')}>
                    <EntityRef tenantId={tenantId} kind="principal" id={policy.licence_attested_by} />
                  </DefinitionRow>
                  <DefinitionRow label={t('datastores.policy.licence.attestedAt')}>
                    {formatDate(policy.licence_attested_at, i18n.language)}
                  </DefinitionRow>
                </>
              )}
              <DefinitionRow label={t('datastores.detail.updated')}>
                {formatDate(policy.updated, i18n.language)}
              </DefinitionRow>
            </DefinitionList>
            {engine === 'neo4j' && (
              <p className="max-w-2xl text-2xs text-muted-foreground">
                {t('datastores.policy.licence.help')}
              </p>
            )}
          </div>
        ) : null,
    },
    {
      id: 'tenant',
      label: t('datastores.policy.tabs.tenant', { tenant: tenantId }),
      content: () =>
        policy && known ? (
          <PolicyForm tenantId={tenantId} engine={known} scope="tenant" policy={policy} />
        ) : null,
    },
    {
      id: 'default',
      label: t('datastores.policy.tabs.default'),
      content: () =>
        policy && known ? (
          <PolicyForm tenantId={tenantId} engine={known} scope="default" policy={policy} />
        ) : null,
    },
  ];

  return (
    <ResourceDetailPage
      title={<EngineLabel engine={engine} />}
      description={t('datastores.policy.detailSubtitle', { tenant: tenantId })}
      backTo={adminHref.datastoreEngines(tenantId)}
      backLabel={t('datastores.policy.title')}
      state={{
        isPending: engines.isPending,
        error: engines.error,
        found: !engines.isSuccess || Boolean(policy),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(isDataStoreEngineTab(next) ? next : 'summary')}
      testId="datastore-engine-detail"
    />
  );
}

function PolicyForm({
  tenantId,
  engine,
  scope,
  policy,
}: {
  tenantId: string;
  engine: DataStoreEngineId;
  scope: PolicyScope;
  policy: ContractDataStoreEngine;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const capability = policy.capability;
  const save = async (payload: unknown) => {
    const input = payload as ReturnType<typeof toPolicyInput>;
    if (scope === 'tenant') await setTenantEnginePolicy(tenantId, engine, input);
    else await setDefaultEnginePolicy(engine, input);
    toast.success(
      t(scope === 'tenant' ? 'datastores.policy.savedTenant' : 'datastores.policy.savedDefault', {
        tenant: tenantId,
      }),
    );
    await queryClient.invalidateQueries({ queryKey: datastoreKeys.engines(tenantId) });
  };
  const inherited = scope === 'tenant' ? policy.scope !== 'tenant' : policy.scope === 'tenant';
  return (
    <div className="max-w-3xl space-y-3">
      <p className="text-2xs text-muted-foreground" data-testid={`policy-${scope}-note`}>
        {t(`datastores.policy.notes.${scope}${inherited ? 'Inherited' : ''}`, { tenant: tenantId })}
      </p>
      <ResourceForm
        key={`${scope}-${policy.updated ?? ''}-${policy.scope ?? ''}`}
        mode="create"
        schema={policySchema(t, engine, scope, capability)}
        fields={policyFields(t, engine, scope, capability)}
        initialValues={policyValues(policy, scope)}
        toPayload={(values) => toPolicyInput(engine, scope, values)}
        onCreate={save}
        submitLabel={t(scope === 'tenant' ? 'datastores.policy.saveTenant' : 'datastores.policy.saveDefault')}
        testId={`policy-${scope}`}
      />
      {scope === 'tenant' && policy.scope === 'tenant' && (
        <ResetTenantPolicy tenantId={tenantId} engine={engine} />
      )}
    </div>
  );
}

function ResetTenantPolicy({ tenantId, engine }: { tenantId: string; engine: DataStoreEngineId }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const reset = useMutation({
    mutationFn: () => deleteTenantEnginePolicy(tenantId, engine),
    onSuccess: async () => {
      toast.success(t('datastores.policy.resetDone', { tenant: tenantId }));
      await queryClient.invalidateQueries({ queryKey: datastoreKeys.engines(tenantId) });
    },
    onError: (error) => {
      const kind = classifyError(error);
      toast.error(t('datastores.policy.resetFailed'), { description: problemDescription(t, kind, error) });
    },
  });
  return (
    <div className="flex items-center gap-3 border-t pt-3">
      <Button
        variant="outline"
        onClick={() => reset.mutate()}
        disabled={reset.isPending}
        data-testid="policy-tenant-reset"
      >
        {reset.isPending ? <Spinner /> : <RotateCcwIcon />}
        {t('datastores.policy.reset')}
      </Button>
      <span className="text-2xs text-muted-foreground">{t('datastores.policy.resetHelp')}</span>
    </div>
  );
}
