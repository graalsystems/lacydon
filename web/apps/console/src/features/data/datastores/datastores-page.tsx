// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { PlusIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ResourceListPage, type ListColumn } from '@/components/patterns';
import { EntityRef } from '@/features/references/entity-ref';
import { formatRelative } from '@/lib/format';
import {
  DATASTORE_FAMILIES,
  DATASTORE_STATUSES,
  DATASTORES_PAGE_SIZE,
  datastoresQuery,
  type ContractDataStore,
} from './datastore-api';
import { datastoreFamily, datastoreStatus } from './datastore-model';
import { DataStoreStatusBadge, EngineLabel } from './datastore-ui';

/**
 * Magasins gérés (ADR 0120) — liste : `GET /datastores` (`DataStorePage`, pagination serveur), chaque magasin
 * avec son état lu de son cluster. « Nouveau magasin » est gardé par `/datastore/create` sur le locataire.
 */
export function DataStoresPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(0);
  const stores = useQuery(datastoresQuery(tenantId, page));
  const now = new Date();

  const columns: ListColumn<ContractDataStore>[] = [
    {
      id: 'name',
      header: t('datastores.columns.name'),
      sortValue: (store) => store.name ?? '',
      cell: (store) => store.name ?? store.id,
    },
    {
      id: 'engine',
      header: t('datastores.columns.engine'),
      sortValue: (store) => store.engine ?? '',
      cell: (store) => (
        <span className="text-muted-foreground">
          <EngineLabel engine={store.engine} />
        </span>
      ),
    },
    {
      id: 'family',
      header: t('datastores.columns.family'),
      sortValue: (store) => datastoreFamily(store),
      cell: (store) => (
        <span className="text-muted-foreground">{t(`datastores.families.${datastoreFamily(store)}`)}</span>
      ),
    },
    {
      id: 'status',
      header: t('datastores.columns.status'),
      sortValue: (store) => store.status ?? '',
      cell: (store) => <DataStoreStatusBadge status={store.status} />,
    },
    {
      id: 'replication',
      header: t('datastores.columns.replication'),
      align: 'end',
      sortValue: (store) => store.replication?.replicas ?? 0,
      cell: (store) => (
        <span className="text-muted-foreground tabular-nums">
          {t('datastores.replicationShort', {
            replicas: store.replication?.replicas ?? 1,
            copies: store.replication?.copies ?? 1,
          })}
        </span>
      ),
    },
    {
      id: 'instanceType',
      header: t('datastores.columns.instanceType'),
      cell: (store) => (
        <span className="font-mono text-xs text-muted-foreground">{store.instance_type ?? '—'}</span>
      ),
    },
    {
      id: 'project',
      header: t('datastores.columns.project'),
      cell: (store) => <EntityRef tenantId={tenantId} kind="project" id={store.project_id} />,
    },
    {
      id: 'updated',
      header: t('datastores.columns.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (store) => store.updated ?? '',
      cell: (store) => (
        <span className="text-muted-foreground">
          {store.updated ? formatRelative(new Date(store.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractDataStore>
      title={t('datastores.title')}
      description={t('datastores.subtitle')}
      state={{ isPending: stores.isPending, error: stores.error, data: stores.data }}
      columns={columns}
      rowKey={(store) => store.id ?? store.name ?? ''}
      rowHref={(store) => (store.id ? `/${tenantId}/datastores/${encodeURIComponent(store.id)}` : undefined)}
      search={{
        placeholder: t('datastores.searchPlaceholder'),
        text: (store) => `${store.name ?? ''} ${store.description ?? ''} ${store.engine ?? ''}`,
      }}
      filters={[
        {
          id: 'family',
          label: t('datastores.columns.family'),
          options: DATASTORE_FAMILIES.map((family) => ({
            value: family,
            label: t(`datastores.families.${family}`),
          })),
          match: (store, value) => datastoreFamily(store) === value,
        },
        {
          id: 'status',
          label: t('datastores.columns.status'),
          options: DATASTORE_STATUSES.map((status) => ({
            value: status,
            label: t(`datastores.statuses.${status}`),
          })),
          match: (store, value) => datastoreStatus(store.status) === value,
        },
      ]}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'server', page, size: DATASTORES_PAGE_SIZE, onPageChange: setPage }}
      primaryAction={{
        label: t('datastores.new'),
        icon: PlusIcon,
        to: `/${tenantId}/datastores/new`,
        permission: '/datastore/create',
        resource: { type: 'tenant', id: tenantId },
      }}
      empty={{ title: t('datastores.empty.title'), description: t('datastores.empty.description') }}
      testId="datastores-list"
    />
  );
}
