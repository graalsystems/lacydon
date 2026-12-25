// SPDX-License-Identifier: Apache-2.0
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import type { JsonPatchOperation } from '@graal/api';
import { PlayIcon } from 'lucide-react';
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import {
  asRunStatus,
  createRun,
  cronOf,
  patchJob,
  scheduleFromValues,
  type ContractJob,
  type ContractRun,
} from '@/api/contract';
import {
  infrastructuresQuery,
  jobQuery,
  jobRunsQuery,
  jobStatsQuery,
  projectQuery,
  queryKeys,
} from '@/api/queries';
import {
  asPage,
  Can,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  StatusBadge,
  validateCron,
  type DetailTab,
  type FieldSpec,
  type FormValues,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { BackfillsTab } from '@/features/orchestration/backfills-tab';
import {
  cronNeedsInfrastructure,
  cronScheduleFields,
  scheduleValues,
} from '@/features/orchestration/orchestration-forms';
import { usableInfrastructures } from '@/features/runs/infrastructure-choice';
import { useRunLauncher } from '@/features/runs/run-launcher';
import { runLabel, runSortValue } from '@/features/runs/run-label';
import { formatDuration, formatNumber, formatRelative } from '@/lib/format';
import { jobMeasureSeriesQuery } from '@/features/runs/run-measures-api';
import { useUnitLabel } from '@/features/runs/run-measures-tab';
import { JobMeasureCurve, MeasureSelect } from './job-measures';
import { ResourceCosts } from '@/features/admin/usage/resource-costs';
import { FollowButton } from '@/features/social/follow-button';
import { JobCodeAssistant } from '@/features/ai/assist/job-code-assistant';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { EntityRef } from '@/features/references/entity-ref';
import { JobAlertsTab } from './job-alerts';
import { JobPreviewTab } from './job-preview-tab';
import { isJobTab, type JobTab } from './job-tabs';
import {
  beamIssues,
  bindingIssues,
  bindingServerErrors,
  connectionBindingsField,
  listedFieldErrors,
  sqoopIssues,
  useAssessConnections,
  useBindableConnections,
  useJobCatalogs,
  useProjectConnections,
  useSqoopConnections,
} from './job-type-options';
import { JobTypeSummary } from './job-type-summary';
import { JOB_TYPE_REGISTRY, jobBasicsFields } from './job-types';
import { isJobType, type JobType } from './types';

/**
 * Reference screen no. 2 — **a tabbed detail**. Brief: `docs/porting/wave-1/job-detail.md`
 * (2,491 lines of HTML in the legacy, 6 tabs).
 *
 * What this screen demonstrates, and which holds for the 9 other tabbed screens of the scope:
 *   - the 6 tabs are declared, the content is only built for the active tab;
 *   - the **Costs** tab calls `GET /costs`, which answers 501 `feature_disabled`: it displays
 *     "feature unavailable" and has not disappeared from the bar;
 *   - the **Definition** tab edits in **RFC 6902 JSON Patch**; without a change, no request;
 *   - the **Permissions** tab keeps the `/job/grant` action with `Can` in `disable` mode, like the legacy
 *     directive `*hasPermission="'/job/grant'; id job.id; type 'job'"`.
 */
/**
 * Summary and Definition tabs (2026-11-04, Vincent's feedback on prod: "the jobs' specific definitions
 * are not visible"): the options SPECIFIC to the type (`options`, discriminant `type`)
 * are read and edited with the fields of the `JOB_TYPE_REGISTRY` registry — those of the wizard's
 * Options step —, via `descriptor.editor(options)`. No screen per type.
 */
const definitionSchema = z
  .object({
    name: z.custom<string>(
      (value) => typeof value === 'string' && /^[a-z0-9][a-z0-9-]{1,62}$/u.test(value),
      'invalidName',
    ),
    timeoutSeconds: z.custom<number>((value) => typeof value === 'number' && value > 0, 'positive'),
    maxRetries: z.custom<number>((value) => typeof value === 'number' && value >= 0, 'positive'),
    cronExpression: z.unknown().optional(),
    scheduleType: z.unknown().optional(),
    infrastructureId: z.unknown().optional(),
  })
  .refine(
    (values) =>
      values.scheduleType !== 'cron' ||
      (typeof values.cronExpression === 'string' && validateCron(values.cronExpression) === null),
    { path: ['cronExpression'], message: 'invalidCron' },
  )
  // A scheduled job creates its runs on its own: without infrastructure, every due date ends in a 400.
  .refine(cronNeedsInfrastructure, { path: ['infrastructureId'], message: 'required' });

export function JobDetailPage({
  tenantId,
  projectId,
  jobId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  jobId: string;
  tab: JobTab;
  onTabChange: (tab: JobTab) => void;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const job = useQuery(jobQuery(tenantId, jobId));
  const project = useQuery(projectQuery(tenantId, projectId));
  const resource = { type: 'job', id: jobId };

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

  const type = (job.data?.options?.type ?? 'python') as JobType;
  const typeIcon = JOB_TYPE_REGISTRY[type]?.icon ?? JOB_TYPE_REGISTRY.python.icon;

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('jobs.detail.tabs.summary'),
      content: () => <SummaryTab tenantId={tenantId} projectId={projectId} jobId={jobId} job={job.data} />,
    },
    {
      id: 'definition',
      label: t('jobs.detail.tabs.definition'),
      content: () => <DefinitionTab tenantId={tenantId} projectId={projectId} jobId={jobId} job={job.data} />,
    },
    {
      id: 'runs',
      label: t('jobs.detail.tabs.runs'),
      content: () => <RunsTab tenantId={tenantId} projectId={projectId} jobId={jobId} />,
    },
    {
      id: 'backfills',
      label: t('orchestration.backfills.tab'),
      content: () => (
        <BackfillsTab tenantId={tenantId} kind="job" targetId={jobId} schedule={job.data?.schedule} />
      ),
    },
    {
      id: 'costs',
      label: t('jobs.detail.tabs.costs'),
      content: () => <CostsTab tenantId={tenantId} jobId={jobId} />,
    },
    {
      id: 'notifications',
      label: t('jobs.detail.tabs.notifications'),
      content: () => <JobAlertsTab tenantId={tenantId} jobId={jobId} job={job.data} />,
    },
    {
      id: 'permissions',
      label: t('jobs.detail.tabs.permissions'),
      content: () => <PermissionsTab jobId={jobId} />,
    },
    // Lot L07 (F2.4): the preview of a DAG step, on an ephemeral run — low-code only.
    ...(type === 'lowcode'
      ? [
          {
            id: 'preview',
            label: t('jobs.detail.tabs.preview'),
            content: () => <JobPreviewTab tenantId={tenantId} jobId={jobId} options={job.data?.options} />,
          },
        ]
      : []),
  ];

  return (
    <ResourceDetailPage
      title={
        <span className="inline-flex items-center gap-2">
          <WorkloadIcon kind="job" type={type} fallback={typeIcon} className="size-4 text-muted-foreground" />
          {job.data?.name ?? jobId}
        </span>
      }
      description={t('jobs.detail.subtitle', {
        type: t(`jobTypes.${type}`),
        project: project.data?.name ?? projectId,
      })}
      backTo={`/${tenantId}/projects/${projectId}/jobs`}
      backLabel={t('jobs.title')}
      state={{ isPending: job.isPending, error: job.error, found: !job.isSuccess || Boolean(job.data?.id) }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(isJobTab(next) ? next : 'summary')}
      actions={
        <>
          <FollowButton tenantId={tenantId} type="job" id={jobId} name={job.data?.name ?? jobId} />
          {/* Lot L08: explain, generate, complete the job's script (the project's LLM gateway). */}
          <JobCodeAssistant
            projectId={projectId}
            options={job.data?.options as Record<string, unknown> | undefined}
          />
          <Can permission="/run/create" resource={resource} mode="disable">
            <Button
              onClick={() =>
                void launcher.start((infrastructureId) =>
                  createRun(jobId, { infrastructure_id: infrastructureId }),
                )
              }
              disabled={launcher.pending}
              data-testid="job-run-now"
            >
              <PlayIcon />
              {t('jobs.runNow')}
            </Button>
          </Can>
          <Can permission="/run/create" resource={resource} mode="disable">
            <Button
              variant="outline"
              onClick={() =>
                void launcher.start(
                  (infrastructureId, instanceType) =>
                    createRun(jobId, {
                      infrastructure_id: infrastructureId,
                      ...(instanceType ? { instance_type: instanceType } : {}),
                    }),
                  undefined,
                  { askInstanceType: true },
                )
              }
              disabled={launcher.pending}
              data-testid="job-run-with-instance-type"
            >
              {t('jobs.runWithInstanceType')}
            </Button>
          </Can>
          {launcher.dialog}
        </>
      }
      testId="job-detail"
    />
  );
}

function SummaryTab({
  tenantId,
  projectId,
  jobId,
  job,
}: {
  tenantId: string;
  projectId: string;
  jobId: string;
  job: ContractJob | undefined;
}) {
  const { t, i18n } = useTranslation();
  const stats = useQuery(jobStatsQuery(tenantId, jobId));
  const runs = useQuery(jobRunsQuery(tenantId, jobId));
  const last = runs.data?.[0];
  const now = new Date();

  return (
    <div className="space-y-6">
      <div className="grid gap-3 sm:grid-cols-4">
        <StatCard label={t('jobs.detail.totalRuns')} value={stats.data?.total} locale={i18n.language} />
        <StatCard label={t('jobs.detail.succeeded')} value={stats.data?.completed} locale={i18n.language} />
        <StatCard label={t('jobs.detail.failed')} value={stats.data?.failed} locale={i18n.language} />
        <StatCard label={t('jobs.detail.running')} value={stats.data?.running} locale={i18n.language} />
      </div>
      <div className="grid gap-3 sm:grid-cols-3" data-testid="job-duration-stats">
        <StatCard
          label={t('jobs.detail.durationP50')}
          text={
            typeof stats.data?.duration_p50_seconds === 'number'
              ? formatDuration(stats.data.duration_p50_seconds, i18n.language)
              : undefined
          }
          locale={i18n.language}
        />
        <StatCard
          label={t('jobs.detail.durationP95')}
          text={
            typeof stats.data?.duration_p95_seconds === 'number'
              ? formatDuration(stats.data.duration_p95_seconds, i18n.language)
              : undefined
          }
          locale={i18n.language}
        />
        <StatCard
          label={t('jobs.detail.failureRate', { days: stats.data?.window_days ?? 30 })}
          text={
            typeof stats.data?.failure_rate === 'number'
              ? new Intl.NumberFormat(i18n.language, { style: 'percent', maximumFractionDigits: 1 }).format(
                  stats.data.failure_rate,
                )
              : undefined
          }
          locale={i18n.language}
        />
      </div>
      <JobMeasureCurve tenantId={tenantId} jobId={jobId} />
      <dl className="grid gap-x-8 gap-y-3 text-control sm:grid-cols-2">
        <Row label={t('jobs.detail.lastRun')}>
          {last ? (
            <span className="inline-flex items-center gap-2">
              <StatusBadge status={asRunStatus(last.status)} />
              <span className="text-muted-foreground">
                {last.created ? formatRelative(new Date(last.created), now, i18n.language) : '—'}
              </span>
            </span>
          ) : (
            <span className="text-muted-foreground">{t('jobs.detail.noRuns')}</span>
          )}
        </Row>
        <Row label={t('jobs.columns.schedule')}>
          <span className="font-mono text-xs text-muted-foreground">
            {cronOf(job?.schedule)?.cron_expression ?? t('common.manual')}
          </span>
        </Row>
        <Row label={t('jobs.detail.created')}>
          <span className="text-muted-foreground">{formatDate(job?.updated, i18n.language)}</span>
        </Row>
        {/* `identity_id`, not `owner` (the user who created the job): the account that runs it. */}
        <Row label={t('jobs.detail.identity')}>
          <EntityRef tenantId={tenantId} kind="identity" id={job?.identity_id} />
        </Row>
      </dl>
      {job?.options && (
        <JobTypeSummary
          tenantId={tenantId}
          projectId={projectId}
          options={job.options as Record<string, unknown>}
          parameters={(job as { parameters?: string[] }).parameters}
        />
      )}
    </div>
  );
}

function DefinitionTab({
  tenantId,
  projectId,
  jobId,
  job,
}: {
  tenantId: string;
  projectId: string;
  jobId: string;
  job: ContractJob | undefined;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const options = useMemo(() => (job?.options ?? {}) as Record<string, unknown>, [job?.options]);
  const type: JobType = isJobType(options['type']) ? options['type'] : 'python';
  // The type-specific options: same fields as the wizard's Options step (registry).
  const editor = useMemo(() => JOB_TYPE_REGISTRY[type].editor(options), [type, options]);
  const { catalogs } = useJobCatalogs(tenantId, {
    archive: editor.values['sasArchive'],
    graphs: false,
    libraries: type === 'sas',
  });
  const connections = useSqoopConnections(tenantId, projectId, type);
  const assess = useAssessConnections(tenantId, projectId, type);
  // "Network connections" (`options.connections`): all the project's connections, by their name.
  const projectConnections = useProjectConnections(tenantId, projectId);
  // ADR 0109: the project's bindable connections, chosen by their name.
  const bindable = useBindableConnections(tenantId, projectId);
  if (!job || infrastructures.isPending) return <ResourceState kind="loading" rows={3} />;
  const continuous = (job as { continuous?: boolean }).continuous === true;

  // A single usable infrastructure: implicit for a scheduled job, as in the wizard.
  const usable = usableInfrastructures(infrastructures.data);
  const schedule = scheduleValues(job.schedule, usable.length === 1 ? usable[0]!.id : undefined);
  const basics = jobBasicsFields(t);
  const basic = (...names: string[]) => basics.filter((field) => names.includes(field.name));
  const fields: FieldSpec[] = [
    ...basic('name', 'description', 'labels'),
    ...editor.fields(t, { ...catalogs, connections, ...assess, projectConnections }),
    ...basic('env'),
    connectionBindingsField(t, bindable.options, { continuous }),
    ...basic('parameters'),
    {
      name: 'scheduleType',
      kind: 'select',
      label: t('jobs.fields.scheduleType'),
      required: true,
      options: [
        { value: 'once', label: t('jobs.fields.scheduleOnce') },
        { value: 'cron', label: t('jobs.fields.scheduleCron') },
      ],
    },
    {
      name: 'cronExpression',
      kind: 'cron',
      label: t('jobs.fields.cronExpression'),
      required: true,
      visibleWhen: (values) => values['scheduleType'] === 'cron',
    },
    ...cronScheduleFields(
      t,
      usable.map((item) => ({
        value: item.id,
        label: item.detail ? `${item.name} · ${item.detail}` : item.name,
      })),
      { timezone: true },
    ),
    {
      name: 'timeoutSeconds',
      kind: 'number',
      label: t('jobs.fields.timeoutSeconds'),
      required: true,
      min: 1,
    },
    { name: 'maxRetries', kind: 'number', label: t('jobs.fields.maxRetries'), required: true, min: 0 },
  ];

  // Common fields, then type options (only the MODIFIED fields are validated there), then Sqoop.
  const schema = z.custom<FormValues>().superRefine((values, context) => {
    for (const result of [definitionSchema.safeParse(values), editor.schema.safeParse(values)]) {
      if (result.success) continue;
      for (const issue of result.error.issues)
        context.addIssue({ code: 'custom', path: issue.path, message: issue.message });
    }
    if (type === 'apachesqoop' && editor.changed(values)) {
      for (const { path, message } of sqoopIssues(t, values))
        context.addIssue({ code: 'custom', path: [path], message });
    }
    // Beam: switching from Java to Python (or the reverse) requires the other language's entry point.
    if (type === 'beam' && editor.changed(values)) {
      for (const { path, message } of beamIssues(t, values))
        context.addIssue({ code: 'custom', path: [path], message });
    }
    // Bound connections: judged if they or `env` have changed (an accepted binding is not re-validated).
    const envChanged = JSON.stringify(values['env'] ?? {}) !== JSON.stringify(editor.values['env'] ?? {});
    if (editor.bindingsChanged(values) || envChanged) {
      for (const { path, message } of bindingIssues(t, values, bindable.connections))
        context.addIssue({ code: 'custom', path: [path], message });
    }
  });
  const source = job as ContractJob & { description?: string; parameters?: string[] };

  return (
    <div className="max-w-3xl">
      <ResourceForm
        mode="edit"
        original={job}
        schema={schema}
        fields={fields}
        initialValues={
          {
            name: job.name ?? '',
            description: source.description ?? '',
            labels: job.labels ?? {},
            parameters: source.parameters ?? [],
            ...editor.values,
            ...schedule,
            timeoutSeconds: (job as { timeout_seconds?: number }).timeout_seconds ?? 3600,
            maxRetries: (job as { max_retries?: number }).max_retries ?? 0,
          } satisfies FormValues
        }
        /**
         * Complete object: `toJsonPatch` must not see the unedited keys disappear. A key
         * absent from the job and left empty is not added (no `add /description ""`).
         */
        toPayload={(values) =>
          withoutUndefined({
            ...job,
            name: String(values['name'] ?? ''),
            description: unlessNew(source, 'description', String(values['description'] ?? '').trim()),
            labels: unlessNew(job, 'labels', values['labels'] as Record<string, string>),
            parameters: unlessNew(source, 'parameters', nonBlank(values['parameters'])),
            timeout_seconds: values['timeoutSeconds'],
            max_retries: values['maxRetries'],
            // Fixed on 2026-10-10: the schedule was rebuilt as `{type, cron_expression}`, which
            // erased `infrastructure_id` and `timezone` — a cron without infrastructure fails at each
            // due date. `scheduleFromValues` starts from the existing schedule.
            // A job without a schedule (created through the API) stays without one: no `add /schedule {once}`.
            schedule:
              !job.schedule && values['scheduleType'] !== 'cron'
                ? undefined
                : scheduleFromValues(values, job.schedule),
            // Discriminant, unedited keys (`init_steps`, `connections`…) and sealed secrets kept.
            options: editor.toOptions(values),
          })
        }
        onPatch={async (operations: JsonPatchOperation[]) => {
          await patchJob(jobId, operations);
          toast.success(t('jobs.detail.saved'));
          await queryClient.invalidateQueries({ queryKey: queryKeys.job(tenantId, jobId) });
        }}
        mapServerError={(error) => {
          const bindings = bindingServerErrors(error);
          return { fields: Object.keys(bindings).length > 0 ? bindings : listedFieldErrors(error) };
        }}
        permission={{ permission: '/job/edit', resource: { type: 'job', id: jobId } }}
        testId="job-definition-form"
      >
        {editor.unedited.length > 0 && (
          <p className="text-2xs text-muted-foreground" data-testid="job-definition-unedited">
            {t('jobs.summary.uneditedHint', { keys: editor.unedited.join(', ') })}
          </p>
        )}
      </ResourceForm>
    </div>
  );
}

const nonBlank = (value: unknown): string[] =>
  Array.isArray(value) ? value.map(String).filter((item) => item.trim() !== '') : [];

const isEmpty = (value: unknown): boolean =>
  value === undefined ||
  value === '' ||
  (Array.isArray(value) && value.length === 0) ||
  (typeof value === 'object' && value !== null && Object.keys(value).length === 0);

/** An empty value for a key the job did not have: nothing to write. */
const unlessNew = <T,>(source: object, key: string, value: T): T | undefined =>
  isEmpty(value) && !(key in source) ? undefined : value;

/** `toJsonPatch` would emit an `add` of `undefined`: undefined keys leave the body. */
const withoutUndefined = (source: Record<string, unknown>): Record<string, unknown> =>
  Object.fromEntries(Object.entries(source).filter(([, value]) => value !== undefined));

function RunsTab({ tenantId, projectId, jobId }: { tenantId: string; projectId: string; jobId: string }) {
  const { t, i18n } = useTranslation();
  const runs = useQuery(jobRunsQuery(tenantId, jobId));
  const now = new Date();
  // ADR 0111: a column that can be pinned on a declared measure (one point per run, `GET …/measures/{name}`).
  const [pinned, setPinned] = useState<string | undefined>(undefined);
  const unitLabel = useUnitLabel();
  const pinnedSeries = useQuery(jobMeasureSeriesQuery(tenantId, jobId, pinned));
  const pinnedValues = new Map(
    (pinnedSeries.data?.points ?? []).flatMap((point) =>
      point.run_id && typeof point.value === 'number' ? [[point.run_id, point.value] as const] : [],
    ),
  );

  const columns: ListColumn<ContractRun>[] = [
    {
      id: 'number',
      header: t('jobs.detail.runNumber'),
      // Number, otherwise name, otherwise short id (runs without `metadata.number`, dlt in prod); the
      // first cell is the link to the run (`rowHref`).
      sortValue: runSortValue,
      cell: (item) => {
        const label = runLabel(item);
        return (
          <span
            className={label.kind === 'name' ? 'text-xs break-all' : 'font-mono text-xs'}
            data-run-label={label.kind}
            {...(label.kind === 'id' && item.id ? { title: item.id } : {})}
          >
            {label.text}
          </span>
        );
      },
    },
    {
      id: 'status',
      header: t('jobs.columns.status'),
      sortValue: (item) => item.status ?? '',
      cell: (item) => <StatusBadge status={asRunStatus(item.status)} />,
    },
    {
      id: 'started',
      header: t('run.started', { time: '' }),
      sortValue: (item) => item.created ?? '',
      cell: (item) => (
        <span className="text-muted-foreground">
          {item.created ? formatRelative(new Date(item.created), now, i18n.language) : '—'}
        </span>
      ),
    },
    {
      id: 'duration',
      header: t('jobs.columns.duration'),
      align: 'end',
      sortValue: (item) => Number(item.metadata?.['duration_seconds'] ?? 0),
      cell: (item) => {
        const seconds = item.metadata?.['duration_seconds'];
        return (
          <span className="font-mono text-xs text-muted-foreground tabular-nums">
            {typeof seconds === 'number' ? formatDuration(seconds, i18n.language) : '—'}
          </span>
        );
      },
    },
    ...(pinned
      ? [
          {
            id: 'measure',
            header: `${pinned} (${unitLabel(pinnedSeries.data?.unit)})`,
            align: 'end' as const,
            sortValue: (item: ContractRun) => pinnedValues.get(item.id ?? '') ?? Number.NEGATIVE_INFINITY,
            cell: (item: ContractRun) => {
              const value = pinnedValues.get(item.id ?? '');
              return (
                <span className="font-mono text-xs text-muted-foreground tabular-nums">
                  {value === undefined ? '—' : formatNumber(value, i18n.language)}
                </span>
              );
            },
          },
        ]
      : []),
  ];

  return (
    <ResourceListPage<ContractRun>
      title={t('jobs.detail.tabs.runs')}
      state={{ isPending: runs.isPending, error: runs.error, data: asPage(runs.data) }}
      columns={columns}
      rowKey={(item) => item.id ?? ''}
      rowHref={(item) =>
        item.id ? `/${tenantId}/projects/${projectId}/jobs/${jobId}/runs/${item.id}` : undefined
      }
      serverFilters={
        <MeasureSelect
          tenantId={tenantId}
          jobId={jobId}
          value={pinned}
          onChange={setPinned}
          none={t('jobs.measures.noPin')}
          label={t('jobs.measures.pin')}
          testId="job-runs-pin"
        />
      }
      defaultSort={{ columnId: 'number', direction: 'desc' }}
      pagination={{ mode: 'client', size: 10 }}
      empty={{ title: t('jobs.detail.noRuns') }}
      testId="job-runs"
    />
  );
}

function CostsTab({ tenantId, jobId }: { tenantId: string; jobId: string }) {
  return <ResourceCosts tenantId={tenantId} dimension={{ kind: 'job', jobId }} testId="job-costs" />;
}

function PermissionsTab({ jobId }: { jobId: string }) {
  const { t } = useTranslation();
  return (
    <div className="space-y-4">
      <p className="max-w-2xl text-control text-muted-foreground">{t('jobs.detail.permissionsHint')}</p>
      <Can permission="/job/grant" resource={{ type: 'job', id: jobId }} mode="disable">
        <Button variant="outline" data-testid="job-grant-roles">
          {t('jobs.detail.grantRoles')}
        </Button>
      </Can>
    </div>
  );
}

function StatCard({
  label,
  value,
  text,
  locale,
}: {
  label: string;
  value?: number | undefined;
  text?: string | undefined;
  locale: string;
}) {
  return (
    <div className="rounded-xl border bg-surface-1 px-4 py-3">
      <p className="text-2xs text-muted-foreground">{label}</p>
      <p className="font-mono text-lg text-foreground tabular-nums">
        {text ?? (value === undefined ? '—' : formatNumber(value, locale))}
      </p>
    </div>
  );
}

function Row({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="flex items-baseline justify-between gap-4 border-b pb-2">
      <dt className="text-muted-foreground">{label}</dt>
      <dd className="text-right text-foreground">{children}</dd>
    </div>
  );
}

const formatDate = (value: string | undefined, locale: string): string =>
  value ? new Intl.DateTimeFormat(locale, { dateStyle: 'medium' }).format(new Date(value)) : '—';
