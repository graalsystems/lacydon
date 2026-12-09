// SPDX-License-Identifier: Apache-2.0
import { RotateCwIcon, SquareIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { AgentBadge } from '@/components/patterns/agent-badge';
import { LogViewer, type LogLine } from '@/components/patterns/log-viewer/log-viewer';
import { PageHeader } from '@/components/patterns/page-header';
import { StatusBadge } from '@/components/patterns/status-badge';
import { Button } from '@/components/ui/button';
import { Tabs, TabsList, TabsTrigger } from '@/components/ui/tabs';
import type { Run } from '@/features/jobs/types';
import { formatDuration, formatRelative } from '@/lib/format';
import { CopyAsMenu } from './copy-as-menu';

function Field({ label, value, mono }: { label: string; value: string; mono?: boolean }) {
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

/**
 * Maquette du détail de run, **pour le design lab seulement** (`/design-lab`, hors bundle de
 * production) : données figées, onglets décoratifs. L'écran réel est `run-page.tsx`, bâti sur
 * `ResourceDetailPage` avec ses cinq onglets branchés sur le contrat. Le menu « Copier en tant
 * que… » est le même composant que l'écran réel : curl et MCP justes, plus de CLI.
 */
export function RunDetail({
  run,
  logs,
  now,
  tenantId,
  jobId,
}: {
  run: Run;
  logs: LogLine[];
  now: Date;
  tenantId: string;
  jobId: string;
}) {
  const { t, i18n } = useTranslation();
  const locale = i18n.language;

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="space-y-4 px-6 pt-5 pb-4">
        <PageHeader
          title={t('run.title', { number: run.number })}
          description={t('run.started', { time: formatRelative(new Date(run.startedAt), now, locale) })}
          meta={
            <>
              <StatusBadge status={run.status} />
              {run.triggeredBy.kind === 'agent' && <AgentBadge client={run.triggeredBy.client} />}
            </>
          }
          actions={
            <>
              <CopyAsMenu tenantId={tenantId} jobId={jobId} runId={run.id} />
              <Button variant="outline" size="sm">
                <SquareIcon className="size-3.5" />
                {t('run.cancelRun')}
              </Button>
              <Button size="sm">
                <RotateCwIcon className="size-3.5" />
                {t('run.rerun')}
              </Button>
            </>
          }
        />

        <dl className="grid grid-cols-2 gap-x-6 gap-y-3 rounded-lg border bg-surface-1 px-4 py-3 md:grid-cols-4 xl:grid-cols-7">
          <Field label={t('run.runId')} value={run.id} mono />
          <Field label={t('run.job')} value={run.jobName} />
          <Field label={t('run.elapsed')} value={formatDuration(run.elapsedSec, locale)} />
          <Field label={t('run.triggeredBy')} value={run.triggeredBy.name} />
          <Field label={t('run.image')} value={run.image} mono />
          <Field label={t('run.resources')} value={run.resources} />
          <Field label={t('run.attempt')} value={run.attempt} />
        </dl>
      </div>

      <div className="flex min-h-0 flex-1 flex-col gap-3 px-6 pb-6">
        <Tabs defaultValue="logs">
          <TabsList variant="line">
            <TabsTrigger value="logs">{t('run.tabs.logs')}</TabsTrigger>
            <TabsTrigger value="events">{t('run.tabs.events')}</TabsTrigger>
            <TabsTrigger value="metrics">{t('run.tabs.metrics')}</TabsTrigger>
            <TabsTrigger value="files">{t('run.tabs.files')}</TabsTrigger>
            <TabsTrigger value="parameters">{t('run.tabs.parameters')}</TabsTrigger>
          </TabsList>
        </Tabs>
        <LogViewer lines={logs} live className="min-h-0 flex-1" />
      </div>
    </div>
  );
}
