// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  classifyError,
  errorDetail,
  PageHeader,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { adminHref } from '../admin-href';
import { UsageMeter } from '../shared/usage-meter';
import { QuotaScope } from './quota-scope';
import {
  capacityQuery,
  quotasQuery,
  toGibibytes,
  type ContractQuota,
  type ContractTargetInfo,
} from './quotas-api';

/**
 * Capacité d'une cible (tenant ou infrastructure) : nœuds, vCPU, mémoire — courant sur maximum,
 * trois jauges. Réutilisée par l'onglet Capacité du détail d'une infrastructure.
 */
export function CapacityPanel({ capacity, testId }: { capacity: ContractTargetInfo; testId: string }) {
  const { t } = useTranslation();
  const memoryCurrent = toGibibytes(capacity.total_memory?.current);
  const memoryMax = toGibibytes(capacity.total_memory?.max);
  return (
    <div className="space-y-3" data-testid={testId}>
      <div className="grid gap-4 sm:grid-cols-3">
        <div className="space-y-1">
          <p className="text-2xs text-muted-foreground">{t('admin.capacity.nodes')}</p>
          <UsageMeter
            label={t('admin.capacity.nodes')}
            current={capacity.total_nodes?.current ?? 0}
            limit={capacity.total_nodes?.max ?? 0}
          />
        </div>
        <div className="space-y-1">
          <p className="text-2xs text-muted-foreground">{t('admin.capacity.cpus')}</p>
          <UsageMeter
            label={t('admin.capacity.cpus')}
            current={capacity.total_cpus?.current ?? 0}
            limit={capacity.total_cpus?.max ?? 0}
            unit={t('admin.capacity.cpuUnit')}
          />
        </div>
        <div className="space-y-1">
          <p className="text-2xs text-muted-foreground">{t('admin.capacity.memory')}</p>
          {memoryCurrent !== undefined && memoryMax !== undefined ? (
            <UsageMeter
              label={t('admin.capacity.memory')}
              current={memoryCurrent}
              limit={memoryMax}
              unit="Gi"
            />
          ) : (
            <p className="font-mono text-2xs text-foreground">
              {capacity.total_memory?.current ?? '—'} / {capacity.total_memory?.max ?? '—'}
            </p>
          )}
        </div>
      </div>
      <p className="text-2xs text-muted-foreground">
        {t('admin.capacity.zones', {
          zones: (capacity.availability_zones ?? []).join(', ') || '—',
          min: capacity.total_nodes?.min ?? 0,
        })}
      </p>
    </div>
  );
}

function TenantCapacity({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const capacity = useQuery(capacityQuery(tenantId));
  return (
    <section className="space-y-3 rounded-xl border bg-surface-1 p-4">
      <h2 className="text-sm font-medium text-foreground">{t('admin.capacity.title')}</h2>
      {capacity.isPending ? (
        <ResourceState kind="loading" rows={1} />
      ) : capacity.error ? (
        <ResourceState
          kind={classifyError(capacity.error)}
          detail={errorDetail(capacity.error)}
          error={capacity.error}
        />
      ) : (
        <CapacityPanel capacity={capacity.data} testId="tenant-capacity" />
      )}
    </section>
  );
}

/**
 * Quotas et capacité (porting README #48). Chaque quota : compteur courant sur limite, en jauge ;
 * une ligne ouvre son détail, d'où l'on DEMANDE une augmentation (ticket `quota`). Au-dessus, la
 * capacité du tenant (`GET /capacity`).
 *
 * Les quotas sont appliqués au lancement (SEC-12) ; chaque jauge est le plafond EFFECTIF de l'organisation
 * (décision D6 : 8 vCPU / 16 Gio de runs en cours par défaut, relevés par l'administrateur de la plateforme
 * seul) contre l'usage courant, et la colonne « Portée » dit d'où vient le plafond.
 */
export function QuotasPage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const quotas = useQuery(quotasQuery(tenantId));

  const columns: ListColumn<ContractQuota>[] = [
    {
      id: 'name',
      header: t('admin.quotas.columns.name'),
      sortValue: (quota) => quota.name ?? quota.key ?? '',
      cell: (quota) => (
        <span className="min-w-0">
          <span className="block text-foreground">{quota.name ?? quota.key}</span>
          <span className="block font-mono text-2xs text-muted-foreground">{quota.key}</span>
        </span>
      ),
    },
    {
      id: 'description',
      header: t('admin.quotas.columns.description'),
      cell: (quota) => (
        <span className="block max-w-80 truncate text-muted-foreground">{quota.description ?? '—'}</span>
      ),
    },
    {
      id: 'scope',
      header: t('admin.quotas.columns.scope'),
      sortValue: (quota) => quota.scope ?? '',
      cell: (quota) => <QuotaScope scope={quota.scope} />,
    },
    {
      id: 'usage',
      header: t('admin.quotas.columns.usage'),
      sortValue: (quota) => (quota.limit ? (quota.current ?? 0) / quota.limit : 0),
      className: 'w-64',
      cell: (quota) => (
        <UsageMeter
          label={t('admin.quotas.meterLabel', { name: quota.name ?? quota.key ?? '' })}
          current={quota.current ?? 0}
          limit={quota.limit ?? 0}
          testId={`quota-meter-${quota.key ?? ''}`}
        />
      ),
    },
  ];

  return (
    <div className="space-y-2" data-testid="quotas-page">
      <div className="space-y-4 px-6 pt-5">
        <PageHeader title={t('admin.quotas.title')} description={t('admin.quotas.subtitle')} />
        <TenantCapacity tenantId={tenantId} />
      </div>
      <ResourceListPage<ContractQuota>
        title={t('admin.quotas.listTitle')}
        description={t('admin.quotas.enforcement')}
        state={{ isPending: quotas.isPending, error: quotas.error, data: asPage(quotas.data) }}
        columns={columns}
        rowKey={(quota) => quota.key ?? quota.id ?? ''}
        rowHref={(quota) => (quota.key ? adminHref.quota(tenantId, quota.key) : undefined)}
        search={{
          placeholder: t('admin.quotas.searchPlaceholder'),
          text: (quota) => `${quota.name ?? ''} ${quota.key ?? ''} ${quota.description ?? ''}`,
        }}
        defaultSort={{ columnId: 'usage', direction: 'desc' }}
        pagination={{ mode: 'client', size: 20 }}
        empty={{ title: t('admin.quotas.empty.title'), description: t('admin.quotas.empty.description') }}
        testId="quotas-list"
      />
    </div>
  );
}
