// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { PlusIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { formatRelative } from '@/lib/format';
import { bucketsQuery, type ContractBucket } from './bucket-api';
import { bucketCreateGuard } from './bucket-forms';
import { BUCKET_TYPES, bucketType } from './bucket-types';

/**
 * Buckets — liste (porting README #67). `GET /buckets` rend un tableau nu : pagination en mémoire.
 *
 * « Nouveau bucket » (2026-10-23) : `POST /buckets` range les clés dans le coffre chiffré du
 * locataire (le 501 `tenant-secret-store` du Vault legacy est levé depuis le 2026-09-26), et les
 * patterns ont un champ `secret` masqué depuis le lot L4 (`bucket-create-page.tsx`).
 */
export function BucketsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const buckets = useQuery(bucketsQuery(tenantId));
  const now = new Date();

  const columns: ListColumn<ContractBucket>[] = [
    {
      id: 'name',
      header: t('data.buckets.columns.name'),
      sortValue: (bucket) => bucket.name ?? '',
      cell: (bucket) => bucket.name ?? bucket.id,
    },
    {
      id: 'type',
      header: t('data.buckets.columns.type'),
      sortValue: (bucket) => bucketType(bucket.uri),
      cell: (bucket) => (
        <span className="inline-flex items-center gap-2">
          <WorkloadIcon kind="bucket" type={bucket.uri?.type} className="size-3.5 text-muted-foreground" />
          <Badge variant="secondary">{t(`data.buckets.types.${bucketType(bucket.uri)}`)}</Badge>
        </span>
      ),
    },
    {
      id: 'location',
      header: t('data.buckets.columns.location'),
      sortValue: (bucket) => bucket.uri?.path ?? '',
      cell: (bucket) => (
        <span className="font-mono text-xs text-muted-foreground">{bucket.uri?.path ?? '—'}</span>
      ),
    },
    {
      id: 'description',
      header: t('data.buckets.columns.description'),
      cell: (bucket) => (
        <span className="block max-w-96 truncate text-muted-foreground">{bucket.description ?? '—'}</span>
      ),
    },
    {
      id: 'updated',
      header: t('data.buckets.columns.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (bucket) => bucket.updated ?? '',
      cell: (bucket) => (
        <span className="text-muted-foreground">
          {bucket.updated ? formatRelative(new Date(bucket.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractBucket>
      title={t('data.buckets.title')}
      description={t('data.buckets.subtitle', { tenant: tenantId })}
      state={{ isPending: buckets.isPending, error: buckets.error, data: asPage(buckets.data) }}
      columns={columns}
      rowKey={(bucket) => bucket.id ?? bucket.name ?? ''}
      rowHref={(bucket) => (bucket.id ? `/${tenantId}/buckets/${encodeURIComponent(bucket.id)}` : undefined)}
      search={{
        placeholder: t('data.buckets.searchPlaceholder'),
        text: (bucket) => `${bucket.name ?? ''} ${bucket.description ?? ''} ${bucket.uri?.path ?? ''}`,
      }}
      filters={[
        {
          id: 'type',
          label: t('data.buckets.filters.type'),
          options: BUCKET_TYPES.map((type) => ({ value: type, label: t(`data.buckets.types.${type}`) })),
          match: (bucket, value) => bucketType(bucket.uri) === value,
        },
      ]}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 25 }}
      primaryAction={{
        label: t('bucketManage.new'),
        icon: PlusIcon,
        to: `/${tenantId}/buckets/new`,
        ...bucketCreateGuard(tenantId),
      }}
      empty={{ title: t('data.buckets.empty.title'), description: t('data.buckets.empty.description') }}
      testId="buckets-list"
    />
  );
}
