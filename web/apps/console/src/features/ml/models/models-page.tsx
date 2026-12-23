// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { PlusIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ResourceListPage, type ListColumn } from '@/components/patterns';
import { LabelChips } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import { MODELS_PAGE_SIZE, modelHref, modelsHref, modelsQuery, type ContractModel } from './model-api';

/**
 * Model registry — list (README porting #83: **net-new**, the legacy never had a screen over
 * the 11 operations of the `model` tag). At tenant level, as in the contract (`/models` is not carried
 * by a project — review DM-08). `GET /models` is paginated (`ModelPage`): server-side pagination.
 */
export function ModelsPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(0);
  const models = useQuery(modelsQuery(tenantId, page));
  const now = new Date();

  const columns: ListColumn<ContractModel>[] = [
    {
      id: 'name',
      header: t('ml.models.columns.name'),
      sortValue: (model) => model.name ?? '',
      cell: (model) => <span className="font-mono text-xs">{model.name ?? model.id}</span>,
    },
    {
      id: 'description',
      header: t('ml.models.columns.description'),
      cell: (model) => (
        <span className="block max-w-96 truncate text-muted-foreground">{model.description ?? '—'}</span>
      ),
    },
    {
      id: 'labels',
      header: t('ml.models.columns.labels'),
      cell: (model) => <LabelChips labels={model.labels} />,
    },
    {
      id: 'updated',
      header: t('ml.models.columns.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (model) => model.updated ?? '',
      cell: (model) => (
        <span className="text-muted-foreground">
          {model.updated ? formatRelative(new Date(model.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractModel>
      title={t('ml.models.title')}
      description={t('ml.models.subtitle', { tenant: tenantId })}
      state={{ isPending: models.isPending, error: models.error, data: models.data }}
      columns={columns}
      rowKey={(model) => model.id ?? model.name ?? ''}
      rowHref={(model) => (model.id ? modelHref(tenantId, model.id) : undefined)}
      search={{
        placeholder: t('ml.models.searchPlaceholder'),
        text: (model) => `${model.name ?? ''} ${model.description ?? ''}`,
      }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'server', page, size: MODELS_PAGE_SIZE, onPageChange: setPage }}
      primaryAction={{
        label: t('ml.models.new'),
        icon: PlusIcon,
        to: `${modelsHref(tenantId)}/new`,
        // A model belongs to a PROJECT (ADR 0042 §1): the permission is that of the experiments.
        permission: '/experiment/edit',
        resource: { type: 'tenant', id: tenantId },
      }}
      empty={{ title: t('ml.models.empty.title'), description: t('ml.models.empty.description') }}
      testId="models-list"
    />
  );
}
