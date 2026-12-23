// SPDX-License-Identifier: Apache-2.0
import { useQueries, useQuery } from '@tanstack/react-query';
import { DownloadIcon } from 'lucide-react';
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { getRunFile, type ContractEvent, type ContractRun } from '@/api/contract';
import { LIVE_POLL_MS, runEventsQuery, runFilesQuery, runMetricQuery } from '@/api/queries';
import {
  asPage,
  classifyError,
  errorDetail,
  isFeatureDisabled,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { TimelineMarker } from '@/components/ui/timeline';
import { formatTime } from '@/lib/format';
import { eventTone } from './event-tone';
import { MetricChart, type MetricPoint } from './metric-chart';
import { RUN_METRIC_LABEL_KEYS, RUN_METRICS } from './run-tabs';
import { EntityRef } from '@/features/references/entity-ref';

type RunRef = { tenantId: string; jobId: string; runId: string };

/**
 * Events tab — `GET /jobs/{jobId}/runs/{runId}/events`. Same read as the legacy
 * (`findEventsByJobIdAndRunId`, refreshed every 5 s) but only while the run is alive.
 */
export function RunEventsTab({ tenantId, jobId, runId, live }: RunRef & { live: boolean }) {
  const { t, i18n } = useTranslation();
  const events = useQuery({
    ...runEventsQuery(tenantId, jobId, runId),
    refetchInterval: live ? LIVE_POLL_MS : false,
  });

  const columns: ListColumn<ContractEvent>[] = [
    {
      id: 'at',
      header: t('run.events.columns.at'),
      sortValue: (event) => event.at ?? '',
      // Event history: a vertical rail and a dot tinted by type, in the cell
      // (the line stays a `row` of the table — the e2e tests count the rows).
      className: 'relative pl-10',
      headClassName: 'pl-10',
      cell: (event) => (
        <>
          <TimelineMarker tone={eventTone(event.type)} />
          <span className="font-mono text-xs text-muted-foreground tabular-nums">
            {event.at ? formatTime(new Date(event.at), i18n.language) : '—'}
          </span>
        </>
      ),
    },
    {
      id: 'type',
      header: t('run.events.columns.type'),
      sortValue: (event) => event.type ?? '',
      cell: (event) => (
        <span className="font-medium text-foreground">
          {event.type ? t(`workflows.run.types.${event.type}`, { defaultValue: event.type }) : '—'}
        </span>
      ),
    },
    {
      id: 'message',
      header: t('run.events.columns.message'),
      cell: (event) => <span className="text-muted-foreground">{event.message ?? '—'}</span>,
    },
  ];

  return (
    <ResourceListPage<ContractEvent>
      title={t('run.tabs.events')}
      state={{ isPending: events.isPending, error: events.error, data: asPage(events.data) }}
      columns={columns}
      rowKey={(event) => event.id ?? `${event.type ?? ''}-${event.at ?? ''}`}
      search={{
        placeholder: t('run.events.search'),
        text: (event) => `${event.type ?? ''} ${event.message ?? ''}`,
      }}
      defaultSort={{ columnId: 'at', direction: 'asc' }}
      pagination={{ mode: 'client', size: 25 }}
      empty={{ title: t('run.events.empty'), description: t('run.events.emptyHelp') }}
      testId="run-events"
    />
  );
}

/**
 * Metrics tab — one `getMetricsForRun` request per series, over the run window
 * (`created` → `updated`, or now if it is running). Today the backend disables metrics
 * (`DisabledAdapters`, 501 `feature_disabled`): the tab says so in a neutral tone, it does not disappear.
 */
export function RunMetricsTab({
  tenantId,
  jobId,
  runId,
  run,
  live,
}: RunRef & { run: ContractRun; live: boolean }) {
  const { t, i18n } = useTranslation();
  const range = { from: run.created, to: live ? undefined : run.updated };
  const series = useQueries({
    queries: RUN_METRICS.map((metric) => ({
      ...runMetricQuery(tenantId, jobId, runId, metric, range),
      refetchInterval: live ? LIVE_POLL_MS : (false as const),
    })),
  });

  if (series.every((query) => query.isPending)) return <ResourceState kind="loading" rows={3} />;
  const failed = series.find((query) => query.error)?.error;
  // A disabled feature is disabled for all series: a single state, not six banners.
  if (failed && (isFeatureDisabled(failed) || series.every((query) => query.error))) {
    return <ResourceState kind={classifyError(failed)} detail={errorDetail(failed)} error={failed} />;
  }

  return (
    <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-3" data-testid="run-metrics">
      {RUN_METRICS.map((metric, index) => {
        const points: MetricPoint[] = (series[index]?.data ?? [])
          .filter(
            (point): point is { at: string; value: number } =>
              typeof point.at === 'string' && typeof point.value === 'number',
          )
          .sort((a, b) => a.at.localeCompare(b.at));
        return (
          <MetricChart
            key={metric}
            label={t(`run.metrics.names.${RUN_METRIC_LABEL_KEYS[metric]}`)}
            points={points}
            locale={i18n.language}
          />
        );
      })}
    </div>
  );
}

/**
 * Files tab — `GET /jobs/{jobId}/runs/{runId}/files`, then `…/files/{filename}` on click.
 * The console shows what the contract returns; what the backend puts there (the run's storage
 * prefix) is its business — see the dependency table of the PR.
 */
export function RunFilesTab({ tenantId, jobId, runId }: RunRef) {
  const { t } = useTranslation();
  const files = useQuery(runFilesQuery(tenantId, jobId, runId));

  const download = async (filename: string) => {
    try {
      const blob = await getRunFile(jobId, runId, filename);
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = filename.split('/').pop() ?? filename;
      anchor.click();
      URL.revokeObjectURL(url);
    } catch (error) {
      toast.error(t('run.files.downloadFailed'), { description: errorDetail(error) });
    }
  };

  const columns: ListColumn<string>[] = [
    {
      id: 'name',
      header: t('run.files.columns.name'),
      sortValue: (name) => name,
      cell: (name) => <span className="font-mono text-xs break-all">{name}</span>,
    },
  ];

  return (
    <ResourceListPage<string>
      title={t('run.tabs.files')}
      description={t('run.files.description')}
      state={{ isPending: files.isPending, error: files.error, data: asPage(files.data) }}
      columns={columns}
      rowKey={(name) => name}
      rowActions={(name) => (
        <Button
          variant="ghost"
          size="sm"
          onClick={() => void download(name)}
          aria-label={t('run.files.download', { name })}
        >
          <DownloadIcon />
        </Button>
      )}
      search={{ placeholder: t('run.files.search'), text: (name) => name }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 25 }}
      empty={{ title: t('run.files.empty'), description: t('run.files.emptyHelp') }}
      testId="run-files"
    />
  );
}

/** Parameters tab — what the run received (`JobRun.parameters`) and where it executes. */
export function RunParametersTab({
  tenantId,
  run,
  jobName,
}: {
  tenantId: string;
  run: ContractRun;
  jobName: string;
}) {
  const { t } = useTranslation();
  const metadata = run.metadata ?? {};
  const text = (value: unknown) => (typeof value === 'string' && value !== '' ? value : '—');
  const parameters = (run.parameters ?? []).map((value, index) => ({ index, value }));

  const columns: ListColumn<{ index: number; value: string }>[] = [
    {
      id: 'index',
      header: t('run.parameters.columns.index'),
      sortValue: (row) => row.index,
      cell: (row) => <span className="font-mono text-xs text-muted-foreground">{`$${row.index + 1}`}</span>,
    },
    {
      id: 'value',
      header: t('run.parameters.columns.value'),
      cell: (row) => <span className="font-mono text-xs">{row.value}</span>,
    },
  ];

  return (
    <div className="space-y-6" data-testid="run-parameters">
      <dl className="grid grid-cols-2 gap-x-6 gap-y-3 rounded-lg border bg-surface-1 px-4 py-3 md:grid-cols-4">
        <Field label={t('run.runId')} value={text(run.id)} mono />
        <Field label={t('run.job')} value={jobName} />
        <Field
          label={t('run.infrastructure')}
          value={<EntityRef tenantId={tenantId} kind="infrastructure" id={run.infrastructure_id} />}
        />
        <Field label={t('run.instanceType')} value={text(metadata['instance_type'])} />
        <Field label={t('run.image')} value={text(metadata['image'])} mono />
        <Field label={t('run.resources')} value={text(metadata['resources'])} />
        <Field label={t('run.attempt')} value={text(metadata['attempt'])} />
        <Field
          label={t('run.initiator')}
          value={<EntityRef tenantId={tenantId} kind="principal" id={run.initiator ?? run.owner} />}
        />
      </dl>
      <CodeBlock
        label={t('run.parameters.input')}
        code={JSON.stringify(run.parameters ?? [], null, 2)}
        maxHeight="max-h-64"
        data-testid="run-parameters-input"
      />
      <ResourceListPage<{ index: number; value: string }>
        title={t('run.parameters.title')}
        description={t('run.parameters.description')}
        state={{ isPending: false, data: asPage(parameters) }}
        columns={columns}
        rowKey={(row) => String(row.index)}
        pagination={{ mode: 'client', size: 25 }}
        empty={{ title: t('run.parameters.empty') }}
        testId="run-parameter-list"
      />
    </div>
  );
}

function Field({ label, value, mono }: { label: string; value: ReactNode; mono?: boolean }) {
  return (
    <div className="min-w-0 space-y-0.5">
      <dt className="text-caption text-muted-foreground uppercase">{label}</dt>
      <dd
        className={
          mono ? 'truncate font-mono text-xs text-foreground' : 'truncate text-control text-foreground'
        }
      >
        {value}
      </dd>
    </div>
  );
}
