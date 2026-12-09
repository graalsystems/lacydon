// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { MoreHorizontalIcon, SquareIcon, Trash2Icon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  asRunStatus,
  deleteWorkflowRun,
  patchWorkflowRun,
  type ContractEvent,
  type ContractWorkflow,
  type ContractWorkflowRun,
} from '@/api/contract';
import {
  isTerminal,
  LIVE_POLL_MS,
  queryKeys,
  workflowQuery,
  workflowRunEventsQuery,
  workflowRunQuery,
  workflowRunStepsQuery,
} from '@/api/queries';
import {
  asPage,
  Can,
  ResourceDetailPage,
  ResourceListPage,
  StatusBadge,
  type DetailTab,
  type ListColumn,
  type ListFilter,
  type RunStatus,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Timeline, TimelineItem, TimelineMarker } from '@/components/ui/timeline';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { attemptStatus } from '@/features/orchestration/orchestration-forms';
import { WorkflowRunAttempts } from '@/features/orchestration/workflow-run-attempts';
import { eventTone } from '@/features/runs/event-tone';
import { formatDuration, formatRelative, formatTime } from '@/lib/format';
import { WorkflowRunGraph } from './graph/run-graph';
import { latestAttempts, stepLink } from './graph/step-links';
import { taskKindLabel } from './workflow-tasks';

/**
 * Détail d'un run de workflow — brief `docs/porting/vague-1/workflow-run-detail.md`
 * (legacy `project/workflow/run/details/workflow-run-details.component.ts/.html`, **acte 4**).
 *
 * **Deux onglets seulement**, et c'est voulu : contrairement au run d'un job, un run de
 * workflow n'a ni journal brut ni fichiers. Chaque étape est elle-même un job, dont le run
 * porte ses propres logs — on y renvoie plutôt que de dupliquer un `LogViewer`.
 *
 * Ce que la lecture complète du legacy a appris, et que le brief demandait de vérifier :
 *   - les événements ont **cinq** types (`prestart`, `started`, `prestop`, `complete`,
 *     `failed`) et `metadata.step` distingue l'événement d'une étape de celui du run ;
 *   - il y a bien un suivi live : `timer(0, 5000)` + `switchMap`. On garde la cadence, mais
 *     **seulement tant que le run n'est pas terminé** — le legacy interrogeait pour toujours ;
 *   - `kill()` est un JSON Patch `replace /status` → `killed`, pas un verbe dédié.
 */
export function WorkflowRunPage({
  tenantId,
  projectId,
  workflowId,
  runId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  workflowId: string;
  runId: string;
  tab: 'summary' | 'events';
  onTabChange: (tab: 'summary' | 'events') => void;
}) {
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const workflow = useQuery(workflowQuery(tenantId, workflowId));
  const workflowHref: string = `/${tenantId}/projects/${projectId}/workflows/${workflowId}`;

  const runOptions = workflowRunQuery(tenantId, workflowId, runId);
  const run = useQuery({
    ...runOptions,
    refetchInterval: (query) => (isTerminal(query.state.data?.status) ? false : LIVE_POLL_MS),
  });
  const live = !isTerminal(run.data?.status);

  const kill = useMutation({
    mutationFn: () =>
      patchWorkflowRun(workflowId, runId, [{ op: 'replace', path: '/status', value: 'killed' }]),
    onSuccess: async () => {
      toast.success(t('workflows.run.killed'));
      await queryClient.invalidateQueries({ queryKey: queryKeys.workflowRun(tenantId, workflowId, runId) });
    },
    onError: () => toast.error(t('workflows.run.killFailed')),
  });

  const remove = useMutation({
    mutationFn: () => deleteWorkflowRun(workflowId, runId),
    onSuccess: async () => {
      toast.success(t('workflows.run.deleted'));
      await queryClient.invalidateQueries({ queryKey: queryKeys.workflowRuns(tenantId, workflowId) });
      await navigate({ to: workflowHref });
    },
    onError: () => toast.error(t('workflows.run.deleteFailed')),
  });

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('workflows.run.tabs.summary'),
      content: () => (
        <SummaryTab
          tenantId={tenantId}
          projectId={projectId}
          workflowId={workflowId}
          runId={runId}
          run={run.data}
          workflow={workflow.data}
          live={live}
        />
      ),
    },
    {
      id: 'events',
      label: t('workflows.run.tabs.events'),
      content: () => (
        <EventsTab
          tenantId={tenantId}
          projectId={projectId}
          workflowId={workflowId}
          runId={runId}
          live={live}
        />
      ),
    },
  ];

  const duration = run.data?.metadata?.['duration_seconds'];

  return (
    <ResourceDetailPage
      title={t('workflows.run.title', { name: run.data?.name ?? runId })}
      description={
        workflow.data?.name
          ? t('workflows.run.subtitle', { workflow: workflow.data.name })
          : t('workflows.run.subtitle', { context: 'unnamed' })
      }
      status={run.data ? <StatusBadge status={asRunStatus(run.data.status)} /> : undefined}
      meta={
        <span className="text-2xs text-muted-foreground">
          {typeof duration === 'number' ? formatDuration(duration, i18n.language) : '—'}
        </span>
      }
      backTo={workflowHref}
      backLabel={workflow.data?.name ?? t('workflows.title')}
      state={{
        isPending: run.isPending,
        error: run.error,
        found: !run.isSuccess || Boolean(run.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(next === 'events' ? 'events' : 'summary')}
      actions={
        <>
          <Can permission="/workflow/delete" resource={{ type: 'workflow', id: workflowId }}>
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button variant="outline" size="icon" aria-label={t('common.moreActions')}>
                  <MoreHorizontalIcon />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end">
                <DropdownMenuItem
                  variant="destructive"
                  data-testid="workflow-run-delete"
                  onSelect={() => remove.mutate()}
                >
                  <Trash2Icon />
                  {t('workflows.run.delete')}
                </DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>
          </Can>
          {/* `/run/cancel` est la chaîne du legacy. Elle n'est pas accordée dans les mocks :
              le bouton reste visible et non cliquable, avec son infobulle. */}
          <Can permission="/run/cancel" resource={{ type: 'workflow', id: workflowId }} mode="disable">
            <Button
              variant="outline"
              disabled={!live || kill.isPending}
              onClick={() => kill.mutate()}
              data-testid="workflow-run-kill"
            >
              <SquareIcon />
              {t('workflows.run.kill')}
            </Button>
          </Can>
        </>
      }
      testId="workflow-run-detail"
    />
  );
}

/** Statut d'une étape déduit de ses événements — le contrat n'en expose aucun directement. */
const STEP_STATUS: { type: string; status: RunStatus }[] = [
  { type: 'failed', status: 'failed' },
  { type: 'complete', status: 'succeeded' },
  { type: 'prestop', status: 'running' },
  { type: 'started', status: 'running' },
  { type: 'prestart', status: 'pending' },
];

const stepOf = (event: ContractEvent): string =>
  typeof event.metadata?.['step'] === 'string' ? event.metadata['step'] : '';

function statusOfStep(events: ContractEvent[]): RunStatus {
  for (const candidate of STEP_STATUS) {
    if (events.some((event) => event.type === candidate.type)) return candidate.status;
  }
  return 'queued';
}

type StepRow = { name: string; type: string; status: RunStatus; at: string | undefined };

function SummaryTab({
  tenantId,
  projectId,
  workflowId,
  runId,
  run,
  workflow,
  live,
}: {
  tenantId: string;
  projectId: string;
  workflowId: string;
  runId: string;
  run: ContractWorkflowRun | undefined;
  workflow: ContractWorkflow | undefined;
  live: boolean;
}) {
  const { t, i18n } = useTranslation();
  const events = useQuery({
    ...workflowRunEventsQuery(tenantId, workflowId, runId),
    refetchInterval: live ? LIVE_POLL_MS : false,
  });
  // L'état d'exécution des étapes (2026-10-10) fait foi quand il existe : il connaît aussi les étapes
  // SAUTÉES (condition fausse, 2026-10-19) et celles terminées sans run (condition, erreur, attente),
  // qui n'émettent aucun événement. Même requête que les tentatives ci-dessous : un seul appel.
  const attempts = useQuery({
    ...workflowRunStepsQuery(tenantId, workflowId, runId),
    refetchInterval: live ? LIVE_POLL_MS : false,
  });
  const latestAttempt = latestAttempts(attempts.data ?? []);
  const now = new Date();

  const byStep = new Map<string, ContractEvent[]>();
  for (const event of events.data ?? []) {
    const step = stepOf(event);
    if (!step) continue;
    byStep.set(step, [...(byStep.get(step) ?? []), event]);
  }

  const steps: StepRow[] = (workflow?.tasks ?? [])
    .filter((task) => task.type !== 'start' && task.type !== 'end')
    .map((task) => {
      const own = byStep.get(task.name ?? '') ?? [];
      const attempt = latestAttempt.get(task.name ?? '');
      // Les événements d'abord (le legacy et le mock les nomment par type) ; à défaut, la tentative
      // (le moteur émet des événements `step`, et rien pour une étape sautée ou terminée sans run).
      const fromEvents = own.length > 0 ? statusOfStep(own) : 'queued';
      return {
        name: task.name ?? '',
        type: task.type ?? '',
        status: fromEvents === 'queued' && attempt ? attemptStatus(attempt.status) : fromEvents,
        at: own[0]?.at ?? attempt?.created,
      };
    });

  const columns: ListColumn<StepRow>[] = [
    {
      id: 'step',
      header: t('workflows.run.columns.step'),
      sortValue: (row) => row.name,
      cell: (row) => <span className="font-mono text-xs">{row.name}</span>,
    },
    {
      id: 'type',
      header: t('workflows.columns.taskType'),
      sortValue: (row) => row.type,
      cell: (row) => <span className="text-muted-foreground">{taskKindLabel(t, row.type)}</span>,
    },
    {
      id: 'status',
      header: t('overview.columns.status'),
      sortValue: (row) => row.status,
      cell: (row) => <StatusBadge status={row.status} />,
    },
    {
      id: 'at',
      header: t('overview.columns.started'),
      align: 'end',
      sortValue: (row) => row.at ?? '',
      cell: (row) => (
        <span className="text-muted-foreground">
          {row.at ? formatRelative(new Date(row.at), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  const duration = run?.metadata?.['duration_seconds'];

  return (
    <div className="space-y-6">
      <dl className="grid grid-cols-2 gap-x-6 gap-y-3 rounded-lg border bg-surface-1 px-4 py-3 md:grid-cols-4">
        <Field label={t('workflows.run.runId')} value={run?.id ?? '—'} mono />
        <Field label={t('workflows.run.workflow')} value={workflow?.name ?? workflowId} />
        <Field
          label={t('overview.columns.started')}
          value={run?.created ? formatRelative(new Date(run.created), now, i18n.language) : '—'}
        />
        <Field
          label={t('overview.columns.duration')}
          value={typeof duration === 'number' ? formatDuration(duration, i18n.language) : '—'}
        />
        <Field
          label={t('overview.columns.triggeredBy')}
          value={String(run?.metadata?.['triggered_by'] ?? run?.owner ?? '—')}
        />
        <Field
          label={t('workflows.run.liveLabel')}
          value={live ? t('workflows.run.liveOn') : t('workflows.run.liveOff')}
        />
      </dl>

      {/* ADR 0102 : graphe coloré par statut, sorties et progression par tentative, approbations. */}
      <WorkflowRunGraph
        tenantId={tenantId}
        projectId={projectId}
        workflowId={workflowId}
        runId={runId}
        workflow={workflow}
        live={live}
      />

      <ResourceListPage<StepRow>
        title={t('workflows.run.steps')}
        description={t('workflows.run.stepsHint')}
        state={{ isPending: events.isPending, error: events.error, data: asPage(steps) }}
        columns={columns}
        rowKey={(row) => row.name}
        // Une étape mène au run qu'elle a lancé (dernière tentative), sinon à son job ou son workflow.
        rowHref={(row) => {
          const task = (workflow?.tasks ?? []).find((candidate) => candidate.name === row.name);
          return task ? stepLink(tenantId, projectId, task, latestAttempt.get(row.name))?.href : undefined;
        }}
        pagination={{ mode: 'client', size: 10 }}
        empty={{ title: t('workflows.run.noSteps') }}
        testId="workflow-run-steps"
      />

      {/* Tentatives d'étape (2026-10-10) : une étape reprise en compte plusieurs, chacune avec son run de job. */}
      <WorkflowRunAttempts
        tenantId={tenantId}
        projectId={projectId}
        workflowId={workflowId}
        runId={runId}
        live={live}
        subWorkflowSteps={(workflow?.tasks ?? [])
          .filter((task) => task.type === 'workflow')
          .map((task) => task.name ?? '')}
      />

      <RunTimeline events={events.data ?? []} />
    </div>
  );
}

/**
 * Chronologie verticale du run (historique d'événements), dans l'ordre où ils sont arrivés : le
 * résumé la montre d'un coup d'œil, l'onglet Événements garde le tableau filtrable.
 */
function RunTimeline({ events }: { events: ContractEvent[] }) {
  const { t, i18n } = useTranslation();
  if (events.length === 0) return null;
  const ordered = [...events].sort((a, b) => (a.at ?? '').localeCompare(b.at ?? ''));
  return (
    <section className="space-y-3" data-testid="workflow-run-timeline">
      <h2 className="text-caption text-muted-foreground uppercase">{t('workflows.run.timeline')}</h2>
      <Timeline aria-label={t('workflows.run.timelineLabel')} className="rounded-lg border bg-surface-1 p-4">
        {ordered.map((event, index) => (
          <TimelineItem
            key={event.id ?? `${event.type ?? ''}-${index}`}
            tone={eventTone(event.type)}
            time={event.at ? formatTime(new Date(event.at), i18n.language) : '—'}
            title={event.type ? t(`workflows.run.types.${event.type}`, { defaultValue: event.type }) : '—'}
            meta={<span className="font-mono">{stepOf(event) || t('workflows.run.wholeRun')}</span>}
          >
            {event.message && <p className="font-mono text-2xs text-muted-foreground">{event.message}</p>}
          </TimelineItem>
        ))}
      </Timeline>
    </section>
  );
}

function EventsTab({
  tenantId,
  projectId,
  workflowId,
  runId,
  live,
}: {
  tenantId: string;
  projectId: string;
  workflowId: string;
  runId: string;
  live: boolean;
}) {
  const { t, i18n } = useTranslation();
  const events = useQuery({
    ...workflowRunEventsQuery(tenantId, workflowId, runId),
    refetchInterval: live ? LIVE_POLL_MS : false,
  });

  const steps = [...new Set((events.data ?? []).map(stepOf).filter(Boolean))];

  const columns: ListColumn<ContractEvent>[] = [
    {
      id: 'at',
      header: t('workflows.run.columns.at'),
      sortValue: (event) => event.at ?? '',
      // Historique d'événements : rail et point teinté par type (voir `TimelineMarker`).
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
      header: t('workflows.run.columns.type'),
      sortValue: (event) => event.type ?? '',
      cell: (event) => (
        <span className="font-medium text-foreground">
          {event.type ? t(`workflows.run.types.${event.type}`, { defaultValue: event.type }) : '—'}
        </span>
      ),
    },
    {
      id: 'step',
      header: t('workflows.run.columns.step'),
      sortValue: stepOf,
      cell: (event) => (
        <span className="font-mono text-xs text-muted-foreground">
          {stepOf(event) || t('workflows.run.wholeRun')}
        </span>
      ),
    },
    {
      id: 'link',
      header: t('workflows.run.columns.childRun'),
      cell: (event) => <ChildRunLink tenantId={tenantId} projectId={projectId} event={event} />,
    },
  ];

  const filters: ListFilter<ContractEvent>[] = [
    {
      id: 'step',
      label: t('workflows.run.columns.step'),
      options: steps.map((step) => ({ value: step, label: step })),
      match: (event, value) => stepOf(event) === value,
    },
  ];

  return (
    <ResourceListPage<ContractEvent>
      title={t('workflows.run.tabs.events')}
      state={{ isPending: events.isPending, error: events.error, data: asPage(events.data) }}
      columns={columns}
      rowKey={(event) => event.id ?? ''}
      search={{
        placeholder: t('workflows.run.searchPlaceholder'),
        text: (event) => `${event.type ?? ''} ${stepOf(event)} ${event.message ?? ''}`,
      }}
      filters={filters}
      defaultSort={{ columnId: 'at', direction: 'asc' }}
      pagination={{ mode: 'client', size: 25 }}
      empty={{ title: t('workflows.run.noEvents'), description: t('workflows.run.noEventsHelp') }}
      testId="workflow-run-events"
    />
  );
}

/**
 * Lien vers le run du job enfant. **Ni le contrat ni le legacy ne portent ce lien** : le schéma
 * `Event` n'a que `metadata` en forme libre, et le composant Angular ne le construisait pas.
 * On le rend donc seulement si le backend renseigne `metadata.job_id` / `metadata.run_id` —
 * on n'invente pas la donnée. Le manque est remonté dans le rapport de portage.
 */
function ChildRunLink({
  tenantId,
  projectId,
  event,
}: {
  tenantId: string;
  projectId: string;
  event: ContractEvent;
}) {
  const { t } = useTranslation();
  const jobId = event.metadata?.['job_id'];
  const childRunId = event.metadata?.['run_id'];
  if (typeof jobId !== 'string' || typeof childRunId !== 'string')
    return <span className="text-muted-foreground">—</span>;
  const href: string = `/${tenantId}/projects/${projectId}/jobs/${jobId}/runs/${childRunId}`;
  return (
    <Link to={href} className="text-primary-text hover:underline">
      {t('workflows.run.openChildRun')}
    </Link>
  );
}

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
