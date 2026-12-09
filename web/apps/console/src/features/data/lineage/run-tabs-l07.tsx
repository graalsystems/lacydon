// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  classifyError,
  errorDetail,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { formatDate } from '../format';
import { runLineageQuery, runQualityQuery, type OpenLineageDataset, type QualityCheck } from './lineage-api';
import { LineageGraphLink } from './lineage-pages';
import { QualityBadge } from './quality-badge';

const show = (value: unknown): string =>
  value === undefined || value === null ? '—' : typeof value === 'string' ? value : JSON.stringify(value);

/** Contrôles en échec d'abord, puis par gravité (bloquant avant avertissement), puis dans l'ordre du rapport. */
export function orderChecks(checks: QualityCheck[]): QualityCheck[] {
  const severity = (check: QualityCheck) =>
    check.severity === 'error' ? 0 : check.severity === 'warning' ? 1 : 2;
  return checks
    .map((check, index) => ({ check, index }))
    .sort(
      (a, b) =>
        Number(a.check.status !== 'failed') - Number(b.check.status !== 'failed') ||
        severity(a.check) - severity(b.check) ||
        a.index - b.index,
    )
    .map(({ check }) => check);
}

/**
 * Onglet « Qualité » d'un run (lot L07, F2.5) : `GET …/quality`, le rapport que la tâche
 * « Contrôles qualité » a imprimé. Statut du run, contrôles EN ÉCHEC EN TÊTE. Un run sans rapport
 * (404 du backend) : l'état vide, pas une erreur.
 */
export function RunQualityTab({
  tenantId,
  jobId,
  runId,
}: {
  tenantId: string;
  jobId: string;
  runId: string;
}) {
  const { t, i18n } = useTranslation();
  const quality = useQuery(runQualityQuery(tenantId, jobId, runId));
  const checks = orderChecks(quality.data?.report?.checks ?? []);
  const failed = checks.filter((check) => check.status === 'failed').length;

  const columns: ListColumn<QualityCheck>[] = [
    {
      id: 'status',
      header: t('quality.run.columns.status'),
      cell: (check) => (
        <QualityBadge
          status={check.status === 'failed' ? (check.severity === 'error' ? 'failed' : 'warning') : 'passed'}
        />
      ),
    },
    {
      id: 'check',
      header: t('quality.run.columns.check'),
      cell: (check) => <span className="font-mono text-xs">{check.check ?? '—'}</span>,
    },
    {
      id: 'column',
      header: t('quality.run.columns.column'),
      cell: (check) => (
        <span className="font-mono text-xs text-muted-foreground">
          {check.column ?? (check.columns?.length ? check.columns.join(', ') : '—')}
        </span>
      ),
    },
    {
      id: 'severity',
      header: t('quality.run.columns.severity'),
      cell: (check) => (
        <span className="text-muted-foreground">
          {check.severity === 'error' || check.severity === 'warning' || check.severity === 'info'
            ? t(`quality.severities.${check.severity}`)
            : show(check.severity)}
        </span>
      ),
    },
    {
      id: 'observed',
      header: t('quality.run.columns.observed'),
      cell: (check) => <span className="font-mono text-xs">{show(check.observed)}</span>,
    },
    {
      id: 'expected',
      header: t('quality.run.columns.expected'),
      cell: (check) => (
        <span className="font-mono text-xs text-muted-foreground">{show(check.expected)}</span>
      ),
    },
    {
      id: 'message',
      header: t('quality.run.columns.message'),
      cell: (check) => <span className="text-muted-foreground">{check.message ?? '—'}</span>,
    },
    {
      id: 'task',
      header: t('quality.run.columns.task'),
      cell: (check) => (
        <span className="font-mono text-2xs text-muted-foreground">{check.task_id ?? '—'}</span>
      ),
    },
  ];

  if (quality.isPending) return <ResourceState kind="loading" rows={4} />;
  if (quality.error)
    return (
      <ResourceState
        kind={classifyError(quality.error)}
        detail={errorDetail(quality.error)}
        error={quality.error}
      />
    );
  if (!quality.data)
    return (
      <ResourceState
        kind="empty"
        title={t('quality.run.empty.title')}
        description={t('quality.run.empty.description')}
      />
    );
  return (
    <div data-testid="run-quality">
      <ResourceListPage<QualityCheck>
        title={t('quality.run.title')}
        description={t('quality.run.created', { date: formatDate(quality.data.created, i18n.language) })}
        meta={
          <span
            className="inline-flex items-center gap-2 text-2xs text-muted-foreground"
            data-testid="run-quality-summary"
          >
            <QualityBadge status={quality.data.status} />
            {t('quality.run.summary', { count: failed, total: checks.length })}
          </span>
        }
        state={{ isPending: false, data: asPage(checks) }}
        columns={columns}
        rowKey={(check) =>
          `${check.task_id ?? ''}|${check.check ?? ''}|${check.column ?? check.columns?.join(',') ?? ''}`
        }
        pagination={{ mode: 'client', size: 50 }}
        empty={{ title: t('quality.run.empty.title'), description: t('quality.run.empty.description') }}
        testId="run-quality-checks"
      />
    </div>
  );
}

type DatasetRow = OpenLineageDataset & { key: string };

/** Les jeux lus (`inputs`) et écrits (`outputs`) de tous les événements d'un run, dédoublonnés. */
export function runDatasets(events: { inputs?: OpenLineageDataset[]; outputs?: OpenLineageDataset[] }[]) {
  const collect = (pick: 'inputs' | 'outputs') => {
    const seen = new Map<string, DatasetRow>();
    for (const event of events)
      for (const dataset of event[pick] ?? []) {
        const key = `${dataset.namespace ?? ''}|${dataset.name ?? ''}`;
        const previous = seen.get(key);
        // Le dernier événement porte le schéma le plus complet : il l'emporte.
        seen.set(key, { ...previous, ...dataset, key });
      }
    return [...seen.values()];
  };
  return { inputs: collect('inputs'), outputs: collect('outputs') };
}

/**
 * Onglet « Lignage » d'un run (lot L07) : `GET …/lineage`, les RunEvents OpenLineage tels que le run
 * les a imprimés ; jeux lus et écrits, chacun ouvrant son graphe.
 */
export function RunLineageTab({
  tenantId,
  jobId,
  runId,
}: {
  tenantId: string;
  jobId: string;
  runId: string;
}) {
  const { t } = useTranslation();
  const events = useQuery(runLineageQuery(tenantId, jobId, runId));
  if (events.isPending) return <ResourceState kind="loading" rows={4} />;
  if (events.error)
    return (
      <ResourceState
        kind={classifyError(events.error)}
        detail={errorDetail(events.error)}
        error={events.error}
      />
    );
  const list = events.data ?? [];
  if (list.length === 0)
    return (
      <ResourceState
        kind="empty"
        title={t('lineage.run.empty.title')}
        description={t('lineage.run.empty.description')}
      />
    );
  const { inputs, outputs } = runDatasets(list);
  const columns: ListColumn<DatasetRow>[] = [
    {
      id: 'dataset',
      header: t('lineage.run.columns.dataset'),
      cell: (dataset) => <span className="font-mono text-xs">{dataset.name}</span>,
    },
    {
      id: 'namespace',
      header: t('lineage.run.columns.namespace'),
      cell: (dataset) => (
        <span className="font-mono text-2xs text-muted-foreground">{dataset.namespace}</span>
      ),
    },
    {
      id: 'fields',
      header: t('lineage.run.columns.fields'),
      cell: (dataset) => (
        <span className="text-muted-foreground">
          {t('lineage.fieldsCount', { count: dataset.facets?.schema?.fields?.length ?? 0 })}
        </span>
      ),
    },
    {
      id: 'graph',
      header: '',
      align: 'end',
      cell: (dataset) =>
        dataset.namespace && dataset.name ? (
          <LineageGraphLink
            tenantId={tenantId}
            namespace={dataset.namespace}
            name={dataset.name}
            className="text-xs"
            testId="run-lineage-graph-link"
          >
            {t('lineage.run.viewGraph')}
          </LineageGraphLink>
        ) : null,
    },
  ];
  return (
    <div className="space-y-4" data-testid="run-lineage">
      <p className="text-2xs text-muted-foreground">
        <Badge variant="secondary">{t('lineage.run.events', { count: list.length })}</Badge>
      </p>
      <ResourceListPage<DatasetRow>
        title={t('lineage.run.inputs')}
        state={{ isPending: false, data: asPage(inputs) }}
        columns={columns}
        rowKey={(dataset) => dataset.key}
        pagination={{ mode: 'client', size: 25 }}
        empty={{ title: t('lineage.run.noInputs.title') }}
        testId="run-lineage-inputs"
      />
      <ResourceListPage<DatasetRow>
        title={t('lineage.run.outputs')}
        state={{ isPending: false, data: asPage(outputs) }}
        columns={columns}
        rowKey={(dataset) => dataset.key}
        pagination={{ mode: 'client', size: 25 }}
        empty={{ title: t('lineage.run.noOutputs.title') }}
        testId="run-lineage-outputs"
      />
    </div>
  );
}
