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

/** Lignes déjà converties, par langue : une entrée garde sa ligne, le LogViewer n'analyse que les nouvelles. */
const LOG_LINES = new Map<string, WeakMap<ContractLogEntry, LogLine>>();

/** `LogEntry` du contrat → ligne du LogViewer (horodatage court, texte ANSI conservé, source et niveau). */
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
 * Détail d'un run de job — acte 4 de la démo. `ResourceDetailPage`, cinq onglets, **tous
 * branchés sur le contrat** (la revue du 27/09 les avait trouvés décoratifs, CW-10) :
 *   - Logs : poussés par `GET …/logs/stream` (SSE), relus par curseur (`X-Cursor`) en repli ;
 *   - Rapport : `GET …/report`, les étapes déclarées par le run (lot L4) ;
 *   - Événements : `GET …/events` ;
 *   - Métriques : `GET …/metrics?metric=…` par série (501 aujourd'hui, dit comme tel) ;
 *   - Fichiers : `GET …/files`, téléchargement par `GET …/files/{filename}` ;
 *   - Paramètres : `JobRun.parameters` et l'infrastructure d'exécution.
 * Annuler (`PATCH` `replace /status killed`) et Relancer (`POST …/runs`, même infrastructure, mêmes
 * paramètres) ne sont plus inertes. « Copier en tant que… » : curl et MCP justes, plus de CLI.
 * Run sur un device en mode agent : frise de livraison en tête de l'onglet Logs (`delivery`).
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
  // Poussé par le serveur (SSE), relu par curseur si le flux n'est pas disponible.
  const logs = useRunLogs(jobId, runId, live);
  const logLines = useMemo(() => toLogLines(logs.entries, i18n.language), [logs.entries, i18n.language]);
  // Le journal complet vient du serveur (archive du run, sinon pods) : l'écran est borné.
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
    onError: () => toast.error(t('run.cancelFailed')),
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
      // Run sur un device en mode agent (ADR 0085) : la frise de livraison d'abord — un run expiré
      // ou refusé n'a aucun log, c'est elle qui dit pourquoi.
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
    // Lot L4 : le rapport d'exécution DÉCLARÉ par le run (`GET …/report`), quel que soit son outil.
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
    // ADR 0111 : les mesures déclarées par le run (ligne GRAAL_RUN_METRICS) et celles de la plateforme (run.*).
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
      // « Fichiers produits » (sorties publiées déclarées par le run, job sas) avant les fichiers du run.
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
    // Lot L07 : `GET …/quality` (404 = pas de rapport, dit comme tel) et `GET …/lineage`.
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
      // Numéro, sinon nom, sinon identifiant court : jamais « Run #0 » pour un run que l'API ne numérote pas.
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
          {/* `/run/cancel` sur le job : la chaîne du legacy (`run-details.component.html`). */}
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
          <Can permission="/job/run" resource={resource} mode="disable">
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
