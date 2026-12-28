// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useMemo } from 'react';
import { RotateCwIcon, SquareIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  createRun,
  downloadRunLogs,
  patchRun,
  toUiRun,
  type ContractLogEntry,
  type ContractRun,
} from '@/api/contract';
import { isTerminal, jobQuery, LIVE_POLL_MS, queryKeys, runQuery } from '@/api/queries';
import {
  AgentBadge,
  Can,
  errorDetail,
  LogViewer,
  ResourceDetailPage,
  StatusBadge,
  type DetailTab,
  type LogLine,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { formatDuration, formatRelative } from '@/lib/format';
import { RunLineageTab, RunQualityTab } from '@/features/data/lineage/run-tabs-l07';
import { CopyAsMenu } from './copy-as-menu';
import { RunReportTab } from './run-report-tab';
import { RunDeliveryTimeline } from './run-delivery-timeline';
import { RunEventsTab, RunFilesTab, RunMetricsTab, RunParametersTab } from './run-tab-panels';
import { RunMeasuresTab } from './run-measures-tab';
import { RunOutputsSection } from './run-outputs';
import { useRunLauncher } from './run-launcher';
import { useRunLogs } from './use-run-logs';
import { runLabel } from './run-label';
import { isRunTab, type RunTab } from './run-tabs';
import { EntityRef } from '@/features/references/entity-ref';

/** Lines already converted, per language: an entry keeps its line, the LogViewer parses only the new ones. */
const LOG_LINES = new Map<string, WeakMap<ContractLogEntry, LogLine>>();

/** Contract `LogEntry` → LogViewer line (short timestamp, ANSI text kept, source and level). */
function toLogLines(entries: readonly ContractLogEntry[], locale: string): LogLine[] {
  const time = new Intl.DateTimeFormat(locale, {
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false,
  });
  let cache = LOG_LINES.get(locale);
  if (!cache) {
    cache = new WeakMap();
    LOG_LINES.set(locale, cache);
  }
  return entries.map((entry) => {
    let line = cache.get(entry);
    if (!line) {
      line = {
        ts: entry.at ? time.format(new Date(entry.at)) : '',
        text: entry.message ?? '',
        ...(entry.source ? { source: entry.source } : {}),
        ...(entry.level ? { level: entry.level } : {}),
      };
      cache.set(entry, line);
    }
    return line;
  });
}

/**
 * Detail of a job run — act 4 of the demo. `ResourceDetailPage`, five tabs, **all
 * wired to the contract** (the 27/09 review had found them decorative, CW-10):
 *   - Logs: pushed by `GET …/logs/stream` (SSE), re-read by cursor (`X-Cursor`) as fallback;
 *   - Report: `GET …/report`, the steps declared by the run (lot L4);
 *   - Events: `GET …/events`;
 *   - Metrics: `GET …/metrics?metric=…` per series (501 today, said as such);
 *   - Files: `GET …/files`, download through `GET …/files/{filename}`;
 *   - Parameters: `JobRun.parameters` and the execution infrastructure.
 * Cancel (`PATCH` `replace /status killed`) and Rerun (`POST …/runs`, same infrastructure, same
 * parameters) are no longer inert. "Copy as…": correct curl and MCP, no more CLI.
 * Run on a device in agent mode: delivery timeline at the top of the Logs tab (`delivery`).
 */
export function RunPage({
  tenantId,
  projectId,
  jobId,
  runId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  jobId: string;
  runId: string;
  tab: RunTab;
  onTabChange: (tab: RunTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const job = useQuery(jobQuery(tenantId, jobId));
  const run = useQuery({
    ...runQuery(tenantId, jobId, runId),
    refetchInterval: (query) => (isTerminal(query.state.data?.status) ? false : LIVE_POLL_MS),
  });
  const live = !isTerminal(run.data?.status);
  // Pushed by the server (SSE), re-read by cursor if the stream is not available.
  const logs = useRunLogs(jobId, runId, live);
  const logLines = useMemo(() => toLogLines(logs.entries, i18n.language), [logs.entries, i18n.language]);
  // The full log comes from the server (run archive, otherwise pods): the screen is bounded.
  const downloadLogs = async () => {
    try {
      const blob = await downloadRunLogs(jobId, runId);
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = `${runId}.log`;
      anchor.click();
      URL.revokeObjectURL(url);
    } catch (error) {
      toast.error(t('logs.downloadFailed', { detail: errorDetail(error) ?? '' }));
    }
  };

  const jobName = job.data?.name ?? jobId;
  const jobHref: string = `/${tenantId}/projects/${projectId}/jobs/${jobId}`;
  const resource = { type: 'job', id: jobId };

  const cancel = useMutation({
    mutationFn: () => patchRun(jobId, runId, [{ op: 'replace', path: '/status', value: 'killed' }]),
    onSuccess: async () => {
      toast.success(t('run.cancelled'));
      await queryClient.invalidateQueries({ queryKey: queryKeys.run(tenantId, jobId, runId) });
    },
    onError: (error) => toast.error(t('run.cancelFailed'), { description: errorDetail(error) }),
  });

  const launcher = useRunLauncher<ContractRun>({
    tenantId,
    failureMessage: t('jobs.runFailed'),
    onLaunched: async (created) => {
      toast.success(t('jobs.runStarted', { name: created.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: queryKeys.jobRuns(tenantId, jobId) });
      if (created.id)
        await navigate({ to: `/${tenantId}/projects/${projectId}/jobs/${jobId}/runs/${created.id}` });
    },
  });
  const rerun = () =>
    void launcher.start(
      (infrastructureId) =>
        createRun(jobId, {
          infrastructure_id: infrastructureId,
          ...(run.data?.parameters?.length ? { parameters: run.data.parameters } : {}),
        }),
      run.data?.infrastructure_id,
    );

  const ui = run.data ? toUiRun(run.data, jobName, projectId) : undefined;
  const now = new Date();

  const tabs: DetailTab[] = [
    {
      id: 'logs',
      label: t('run.tabs.logs'),
      // Run on a device in agent mode (ADR 0085): the delivery timeline first — an expired
      // or refused run has no logs at all, the timeline says why.
      content: () => (
        <div className="space-y-4">
          <RunDeliveryTimeline delivery={run.data?.delivery} runStatus={ui?.status} />
          <LogViewer
            lines={logLines}
            live={live && logs.mode !== 'ended'}
            notice={
              logs.dropped > 0
                ? t('logs.dropped', { count: logs.dropped })
                : logs.mode === 'polling'
                  ? t('logs.mode.polling')
                  : undefined
            }
            onDownload={() => void downloadLogs()}
            className="h-[calc(100vh-17rem)] min-h-[420px]"
          />
        </div>
      ),
    },
    // Lot L4: the execution report DECLARED by the run (`GET …/report`), whatever its tool.
    {
      id: 'report',
      label: t('run.tabs.report'),
      content: () => (
        <RunReportTab
          tenantId={tenantId}
          jobId={jobId}
          runId={runId}
          failed={ui?.status === 'failed'}
          onShowLogs={() => onTabChange('logs')}
        />
      ),
    },
    {
      id: 'events',
      label: t('run.tabs.events'),
      content: () => <RunEventsTab tenantId={tenantId} jobId={jobId} runId={runId} live={live} />,
    },
    // ADR 0111: the measures declared by the run (GRAAL_RUN_METRICS line) and those of the platform (run.*).
    {
      id: 'measures',
      label: t('run.tabs.measures'),
      content: () => <RunMeasuresTab tenantId={tenantId} jobId={jobId} runId={runId} />,
    },
    {
      id: 'metrics',
      label: t('run.tabs.metrics'),
      content: () =>
        run.data ? (
          <RunMetricsTab tenantId={tenantId} jobId={jobId} runId={runId} run={run.data} live={live} />
        ) : null,
    },
    {
      id: 'files',
      label: t('run.tabs.files'),
      // "Produced files" (published outputs declared by the run, sas job) before the run files.
      content: () => (
        <div className="space-y-6">
          <RunOutputsSection tenantId={tenantId} run={run.data} />
          <RunFilesTab tenantId={tenantId} jobId={jobId} runId={runId} />
        </div>
      ),
    },
    {
      id: 'parameters',
      label: t('run.tabs.parameters'),
      content: () =>
        run.data ? <RunParametersTab tenantId={tenantId} run={run.data} jobName={jobName} /> : null,
    },
    // Lot L07: `GET …/quality` (404 = no report, said as such) and `GET …/lineage`.
    {
      id: 'quality',
      label: t('run.tabs.quality'),
      content: () => <RunQualityTab tenantId={tenantId} jobId={jobId} runId={runId} />,
    },
    {
      id: 'lineage',
      label: t('run.tabs.lineage'),
      content: () => <RunLineageTab tenantId={tenantId} jobId={jobId} runId={runId} />,
    },
  ];

  return (
    <ResourceDetailPage
      // Number, otherwise name, otherwise short id: never "Run #0" for a run the API does not number.
      title={t('run.titleOf', { label: run.data ? runLabel(run.data).text : '' })}
      description={
        ui?.startedAt
          ? t('run.started', { time: formatRelative(new Date(ui.startedAt), now, i18n.language) })
          : undefined
      }
      status={ui ? <StatusBadge status={ui.status} /> : undefined}
      meta={
        ui ? (
          <span className="inline-flex items-center gap-2 text-2xs text-muted-foreground">
            {ui.triggeredBy.kind === 'agent' && <AgentBadge client={ui.triggeredBy.client} />}
            {ui.triggeredBy.kind === 'agent' ? (
              <span>{ui.triggeredBy.name}</span>
            ) : (
              <EntityRef tenantId={tenantId} kind="principal" id={ui.triggeredBy.name} />
            )}
            <span aria-hidden>·</span>
            <span className="tabular-nums">{formatDuration(ui.elapsedSec, i18n.language)}</span>
          </span>
        ) : undefined
      }
      backTo={jobHref}
      backLabel={jobName}
      state={{ isPending: run.isPending, error: run.error, found: !run.isSuccess || Boolean(run.data?.id) }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(isRunTab(next) ? next : 'logs')}
      actions={
        <>
          <CopyAsMenu tenantId={tenantId} jobId={jobId} runId={runId} />
          {/* `/run/cancel` on the job: the legacy chain (`run-details.component.html`). */}
          <Can permission="/run/cancel" resource={resource} mode="disable">
            <Button
              variant="outline"
              size="sm"
              disabled={!live || cancel.isPending}
              onClick={() => cancel.mutate()}
              data-testid="run-cancel"
            >
              <SquareIcon className="size-3.5" />
              {t('run.cancelRun')}
            </Button>
          </Can>
          <Can permission="/run/create" resource={resource} mode="disable">
            <Button size="sm" disabled={launcher.pending} onClick={rerun} data-testid="run-rerun">
              <RotateCwIcon className="size-3.5" />
              {t('run.rerun')}
            </Button>
          </Can>
          {launcher.dialog}
        </>
      }
      testId="run-detail"
    />
  );
}
