// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { CpuIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  ResourceDetailPage,
  ResourceListPage,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatCpus, formatDataSize, formatGpus, parseDataSize } from '@/lib/instance-type-format';
import { adminHref } from '../admin-href';
import {
  infrastructuresFullQuery,
  instanceTypeQuery,
  instanceTypesFullQuery,
  instanceTypeSummary,
  type ContractInstanceTypeFull,
} from '../infrastructures/infrastructure-api';
import { INSTANCE_TYPE_TABS, type InstanceTypeTab } from '../shared/tabs';

/**
 * Types d'instance (porting README #49) : le catalogue des gabarits de ressources qu'un job, un
 * espace de travail ou un endpoint demande. Lecture seule au contrat (`GET /instance-types`) ; ce
 * qu'une infrastructure ACCEPTE se règle sur l'infrastructure (`allowed_instance_types`).
 */
export function InstanceTypesPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const locale = i18n.language;
  const types = useQuery(instanceTypesFullQuery(tenantId));
  const infrastructures = useQuery(infrastructuresFullQuery(tenantId));
  const acceptedBy = (id: string | undefined) =>
    (infrastructures.data ?? []).filter((item) => id && item.allowed_instance_types?.includes(id)).length;

  const columns: ListColumn<ContractInstanceTypeFull>[] = [
    {
      id: 'id',
      header: t('admin.instanceTypes.columns.id'),
      sortValue: (type) => type.id ?? '',
      cell: (type) => (
        <span className="inline-flex items-center gap-2">
          <CpuIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="font-mono text-xs text-foreground">{type.id}</span>
        </span>
      ),
    },
    {
      id: 'family',
      header: t('admin.instanceTypes.columns.family'),
      sortValue: (type) => type.family ?? '',
      cell: (type) => <span className="text-muted-foreground">{type.family ?? '—'}</span>,
    },
    {
      id: 'cpus',
      header: t('admin.instanceTypes.columns.cpus'),
      align: 'end',
      sortValue: (type) => type.cpus ?? 0,
      cell: (type) => (
        <span className="tabular-nums">{type.cpus === undefined ? '—' : formatCpus(type.cpus, locale)}</span>
      ),
    },
    {
      id: 'memory',
      header: t('admin.instanceTypes.columns.memory'),
      align: 'end',
      // Le serveur rend des octets (« 17179869184B ») : triés par taille réelle, affichés « 16 Go ».
      sortValue: (type) => parseDataSize(type.memory) ?? 0,
      cell: (type) => <span className="tabular-nums">{formatDataSize(type.memory, locale)}</span>,
    },
    {
      id: 'storage',
      header: t('admin.instanceTypes.columns.storage'),
      align: 'end',
      sortValue: (type) => parseDataSize(type.storage) ?? 0,
      cell: (type) => <span className="tabular-nums">{formatDataSize(type.storage, locale)}</span>,
    },
    {
      id: 'gpus',
      header: t('admin.instanceTypes.columns.gpus'),
      align: 'end',
      sortValue: (type) => type.gpus ?? 0,
      cell: (type) => <span className="tabular-nums">{formatGpus(type, locale) ?? '—'}</span>,
    },
    {
      id: 'accepted',
      header: t('admin.instanceTypes.columns.accepted'),
      align: 'end',
      sortValue: (type) => acceptedBy(type.id),
      cell: (type) => <span className="text-muted-foreground tabular-nums">{acceptedBy(type.id)}</span>,
    },
  ];

  return (
    <ResourceListPage<ContractInstanceTypeFull>
      title={t('admin.instanceTypes.title')}
      description={t('admin.instanceTypes.subtitle')}
      state={{ isPending: types.isPending, error: types.error, data: asPage(types.data) }}
      columns={columns}
      rowKey={(type) => type.id ?? ''}
      rowHref={(type) => (type.id ? adminHref.instanceType(tenantId, type.id) : undefined)}
      search={{
        placeholder: t('admin.instanceTypes.searchPlaceholder'),
        text: (type) => `${type.id ?? ''} ${type.family ?? ''}`,
      }}
      filters={[
        {
          id: 'family',
          label: t('admin.instanceTypes.columns.family'),
          options: [
            ...new Set(
              (types.data ?? [])
                .map((type) => type.family)
                .filter((family): family is string => Boolean(family)),
            ),
          ].map((family) => ({ value: family, label: family })),
          match: (type, value) => type.family === value,
        },
      ]}
      defaultSort={{ columnId: 'cpus', direction: 'asc' }}
      pagination={{ mode: 'client', size: 20 }}
      testId="instance-types-list"
    />
  );
}

export function InstanceTypeDetailPage({
  tenantId,
  instanceTypeId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  instanceTypeId: string;
  tab: InstanceTypeTab;
  onTabChange: (tab: InstanceTypeTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const locale = i18n.language;
  const type = useQuery(instanceTypeQuery(tenantId, instanceTypeId));
  const infrastructures = useQuery(infrastructuresFullQuery(tenantId));
  const accepting = (infrastructures.data ?? []).filter((item) =>
    item.allowed_instance_types?.includes(instanceTypeId),
  );

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('admin.instanceTypes.detail.tabs.summary'),
      content: () =>
        type.data ? (
          <DefinitionList testId="instance-type-summary">
            <DefinitionRow label={t('admin.instanceTypes.columns.family')}>
              {type.data.family ?? '—'}
            </DefinitionRow>
            <DefinitionRow label={t('admin.instanceTypes.fields.generation')}>
              {type.data.generation ?? '—'}
            </DefinitionRow>
            <DefinitionRow label={t('admin.instanceTypes.columns.cpus')}>
              {type.data.cpus === undefined ? '—' : formatCpus(type.data.cpus, locale)}
            </DefinitionRow>
            <DefinitionRow label={t('admin.instanceTypes.columns.memory')}>
              {formatDataSize(type.data.memory, locale)}
            </DefinitionRow>
            <DefinitionRow label={t('admin.instanceTypes.columns.storage')}>
              {formatDataSize(type.data.storage, locale)}
            </DefinitionRow>
            <DefinitionRow label={t('admin.instanceTypes.columns.gpus')}>
              {formatGpus(type.data, locale) ?? '—'}
            </DefinitionRow>
          </DefinitionList>
        ) : null,
    },
    {
      id: 'infrastructures',
      label: t('admin.instanceTypes.detail.tabs.infrastructures'),
      content: () => (
        <ul className="max-w-3xl divide-y rounded-lg border" data-testid="instance-type-infrastructures">
          {accepting.map((item) => (
            <li key={item.id} className="flex items-center justify-between gap-4 px-3 py-2 text-control">
              <Link
                to={adminHref.infrastructure(tenantId, item.id ?? '')}
                className="font-mono text-xs text-primary-text hover:underline"
              >
                {item.name ?? item.id}
              </Link>
              <span className="text-muted-foreground">{item.description ?? ''}</span>
            </li>
          ))}
          {accepting.length === 0 && (
            <li className="px-3 py-2 text-muted-foreground">
              {t('admin.instanceTypes.detail.noInfrastructure')}
            </li>
          )}
        </ul>
      ),
    },
  ];

  return (
    <ResourceDetailPage
      title={<span className="font-mono">{instanceTypeId}</span>}
      description={instanceTypeSummary(type.data, locale)}
      backTo={adminHref.instanceTypes(tenantId)}
      backLabel={t('admin.instanceTypes.title')}
      state={{
        isPending: type.isPending,
        error: type.error,
        found: !type.isSuccess || Boolean(type.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(INSTANCE_TYPE_TABS.parse(next))}
      testId="instance-type-detail"
    />
  );
}
