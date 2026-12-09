// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { PlusIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { projectQuery } from '@/api/queries';
import { ResourceListPage, type ListColumn } from '@/components/patterns';
import { LabelChips } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import {
  EXPERIMENTS_PAGE_SIZE,
  experimentHref,
  experimentsHref,
  experimentsQuery,
  type ContractExperiment,
} from './experiment-api';
import { EntityRef } from '@/features/references/entity-ref';

/**
 * Expériences — liste du projet (porting README #79, brief `docs/porting/vague-2/experiences.md`).
 * `GET /projects/{id}/experiments` est paginé au contrat (`ExperimentPage`) : pagination serveur ;
 * recherche et tri restent en mémoire (le contrat n'a ni `q` ni `sort`, seulement `name`).
 */
export function ExperimentsPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(0);
  const project = useQuery(projectQuery(tenantId, projectId));
  const experiments = useQuery(experimentsQuery(tenantId, projectId, page));
  const now = new Date();

  const columns: ListColumn<ContractExperiment>[] = [
    {
      id: 'name',
      header: t('ml.experiments.columns.name'),
      sortValue: (experiment) => experiment.name ?? '',
      cell: (experiment) => experiment.name ?? experiment.id,
    },
    {
      id: 'description',
      header: t('ml.experiments.columns.description'),
      cell: (experiment) => (
        <span className="block max-w-96 truncate text-muted-foreground">{experiment.description ?? '—'}</span>
      ),
    },
    {
      id: 'labels',
      header: t('ml.experiments.columns.labels'),
      cell: (experiment) => <LabelChips labels={experiment.labels} />,
    },
    {
      id: 'owner',
      header: t('ml.experiments.columns.owner'),
      sortValue: (experiment) => experiment.owner ?? '',
      cell: (experiment) => <EntityRef tenantId={tenantId} kind="principal" id={experiment.owner} />,
    },
    {
      id: 'updated',
      header: t('ml.experiments.columns.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (experiment) => experiment.updated ?? '',
      cell: (experiment) => (
        <span className="text-muted-foreground">
          {experiment.updated ? formatRelative(new Date(experiment.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractExperiment>
      title={t('ml.experiments.title')}
      description={
        project.data?.name
          ? t('ml.experiments.subtitle', { project: project.data.name })
          : t('ml.experiments.subtitle', { context: 'unnamed' })
      }
      state={{ isPending: experiments.isPending, error: experiments.error, data: experiments.data }}
      columns={columns}
      rowKey={(experiment) => experiment.id ?? experiment.name ?? ''}
      rowHref={(experiment) =>
        experiment.id ? experimentHref(tenantId, projectId, experiment.id) : undefined
      }
      search={{
        placeholder: t('ml.experiments.searchPlaceholder'),
        text: (experiment) => `${experiment.name ?? ''} ${experiment.description ?? ''}`,
      }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'server', page, size: EXPERIMENTS_PAGE_SIZE, onPageChange: setPage }}
      primaryAction={{
        label: t('ml.experiments.new'),
        icon: PlusIcon,
        to: `${experimentsHref(tenantId, projectId)}/new`,
        permission: '/experiment/create',
        resource: { type: 'project', id: projectId },
      }}
      empty={{ title: t('ml.experiments.empty.title'), description: t('ml.experiments.empty.description') }}
      testId="experiments-list"
    />
  );
}
